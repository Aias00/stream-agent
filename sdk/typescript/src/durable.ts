import { BusinessIdentity, CreateTaskRequest, cursorSequence, identityHeaders, isTerminal, ReceivedFrame,
  recoveryAction, RecoveryState, sameJson, StreamAgentError, TaskBinding, TaskReceipt, validateBinding,
  validateEvent } from './protocol.js';
import { bounded, normalizeOrigin, requireActive, StreamAgentClient } from './transport.js';
import { SseDecoder, StreamLimits } from './sse.js';
import { ClientTiming, ClientTimingOptions } from './telemetry.js';

export interface OperationRecord<State> extends RecoveryState {
  state: State;
  origin: string;
  identity: BusinessIdentity;
  binding: TaskBinding;
  request: CreateTaskRequest;
  /** Opaque existing business fingerprint. The SDK never substitutes its own algorithm. */
  inputFingerprint: string;
  cursor?: string | null;
}
/** Implementations commit business writes + task/cursor atomically and fence their own lease/ACL.
 * Resolved promises mean COMMITTED; rejected promises must not acknowledge a cursor. */
export interface OperationStore<State> {
  load(): Promise<OperationRecord<State>>;
  commitTask(task: TaskReceipt): Promise<OperationRecord<State>>;
  commitEvents(events: readonly ReceivedFrame[]): Promise<OperationRecord<State>>;
}
export interface ObserveOptions<State> extends StreamLimits {
  timing?: ClientTimingOptions;
  signal?: AbortSignal;
  idleTimeoutMs?: number;
  totalTimeoutMs?: number;
  batchSize?: number;
  batchDelayMs?: number;
  schedule?: (state: State, pending: readonly ReceivedFrame[], deadline: number, now: number) => { flush: boolean; deadline: number };
}
function capture<State>(record: OperationRecord<State>, client: StreamAgentClient): OperationRecord<State> {
  validateBinding(record.binding); identityHeaders(record.identity);
  if (recoveryAction(record) === 'REJECT_STATE') throw new StreamAgentError('INVALID_STATE');
  let origin: string;
  try { origin = normalizeOrigin(record.origin, true); } catch { throw new StreamAgentError('INVALID_STATE'); }
  // Equivalent legal origins may differ in trailing slash/default port. Keep the
  // original frozen bytes in the record and compatible() for commit fencing.
  if (origin !== client.origin || typeof record.inputFingerprint !== 'string' || !record.inputFingerprint
    || record.taskId !== record.binding.taskId
    || record.request.capability_id !== record.binding.capabilityId
    || record.request.capability_version !== record.binding.capabilityVersion
    || (record.binding.businessReference !== undefined && !sameJson(record.request.business_reference, record.binding.businessReference))) {
    throw new StreamAgentError('INVALID_STATE');
  }
  if (record.taskId) cursorSequence(record.taskId, record.cursor);
  else if (record.cursor != null) throw new StreamAgentError('INVALID_STATE');
  return { ...record, binding: structuredClone(record.binding), identity: structuredClone(record.identity), request: structuredClone(record.request) };
}
function compatible<State>(before: OperationRecord<State>, after: OperationRecord<State>): boolean {
  return before.origin === after.origin && before.idempotencyKey === after.idempotencyKey
    && before.inputFingerprint === after.inputFingerprint && sameJson(before.identity, after.identity)
    && sameJson(before.request, after.request)
    && sameJson({ ...before.binding, taskId: null }, { ...after.binding, taskId: null });
}
export class DurableOperations {
  constructor(readonly client: StreamAgentClient) {}
  async ensureTask<State>(store: OperationStore<State>, signal?: AbortSignal): Promise<OperationRecord<State>> {
    requireActive(signal);
    const record = capture(await store.load(), this.client);
    const action = recoveryAction(record);
    if (action === 'REJECT_STATE') throw new StreamAgentError('INVALID_STATE');
    // Existing terminal failures and locally committed results are never resubmitted.
    if (action !== 'SUBMIT_SAME_KEY') return record;
    const task = await this.client.createTask(record.request, record.binding, record.identity, record.idempotencyKey, signal);
    requireActive(signal);
    const saved = capture(await store.commitTask(task), this.client);
    if (!compatible(record, saved) || saved.taskId !== task.id) throw new StreamAgentError('INVALID_COMMIT');
    return saved;
  }
  async observe<State>(store: OperationStore<State>, options: ObserveOptions<State> = {}): Promise<OperationRecord<State>> {
    const observedStart = performance.now();
    requireActive(options.signal);
    let record = capture(await store.load(), this.client);
    const action = recoveryAction(record);
    if (action === 'REJECT_STATE' || action === 'SUBMIT_SAME_KEY') throw new StreamAgentError('INVALID_STATE');
    if (['RETURN_RESULT', 'REJECT_TERMINAL', 'REJECT_VALIDATION'].includes(action)) return record;
    if (!record.taskId) throw new StreamAgentError('INVALID_STATE');
    const taskId = record.taskId;
    const batchSize = bounded(options.batchSize, 16, 64);
    const batchDelay = bounded(options.batchDelayMs, 80, 1000);
    const idleMs = bounded(options.idleTimeoutMs, 45000, 300000);
    const totalMs = bounded(options.totalTimeoutMs, 180000, 600000);
    const local = new AbortController();
    const total = AbortSignal.timeout(totalMs);
    const signal = AbortSignal.any([local.signal, total, ...(options.signal ? [options.signal] : [])]);
    let idle: ReturnType<typeof setTimeout> | undefined;
    const resetIdle = () => { clearTimeout(idle); idle = setTimeout(() => local.abort(), idleMs); idle.unref(); };
    let pending: ReceivedFrame[] = [];
    let deadline = 0;
    let received = cursorSequence(taskId, record.cursor);
    const timing = options.timing ? new ClientTiming(options.timing, options.timing.mode ?? (record.cursor ? 'resumed' : action === 'READ_RESULT' ? 'replay' : 'initial'), () => performance.now(), observedStart) : undefined;
    async function commit(batch: readonly ReceivedFrame[]) {
      if (!batch.length) return;
      requireActive(options.signal);
      const prior = cursorSequence(taskId, record.cursor);
      let delivered = prior;
      for (const item of batch) {
        const { sequence } = validateEvent(item.frame, record.binding);
        if (sequence > delivered) delivered = sequence;
      }
      const saved = capture(await store.commitEvents(batch), client);
      const committed = cursorSequence(taskId, saved.cursor);
      if (!compatible(record, saved) || saved.taskId !== taskId || committed < prior || committed > delivered
        || (!isTerminal(saved.status) && committed !== delivered)) throw new StreamAgentError('INVALID_COMMIT');
      // The only cursor advancement is the adapter's committed receipt, not parsing/read.
      record = saved;
      timing?.committed(record.status);
    }
    const client = this.client;
    const flush = async () => { const batch = pending; pending = []; deadline = 0; await commit(batch); };
    const recover = async () => {
      const task = await client.getTask(record.binding, record.identity, signal);
      if (!isTerminal(task.status)) throw new StreamAgentError('STREAM_INTERRUPTED', true);
      // Protocol envelope is validated before delivery; the adapter still validates business constraints atomically.
      const result = task.status === 'COMPLETED'
        ? await client.requestJson('/api/v1/tasks/' + taskId + '/result', record.identity, { signal }) : undefined;
      timing?.received('task.snapshot', { task, result });
      await commit([{ frame: { event: 'task.snapshot', data: JSON.stringify({ task, result }) }, receivedAt: new Date() }]);
    };
    try {
      resetIdle();
      if (action === 'READ_RESULT') { await recover(); return record; }
      const response = await client.openEvents(taskId, record.identity, record.cursor, signal);
      const reader = response.body!.getReader();
      const decoder = new SseDecoder(options);
      const read = () => {
        const promise = reader.read();
        // A deadline can win the race while commit is in progress; retain the
        // rejection for the next await without an unhandled-rejection window.
        void promise.catch(() => {});
        return promise;
      };
      let reading = read();
      try {
        while (!isTerminal(record.status)) {
          requireActive(options.signal);
          if (pending.length && deadline <= Date.now()) { await flush(); continue; }
          let timer: ReturnType<typeof setTimeout> | undefined;
          const timeout = pending.length ? new Promise<null>(resolve => {
            timer = setTimeout(() => resolve(null), Math.max(0, deadline - Date.now()));
          }) : undefined;
          let item: ReadableStreamReadResult<Uint8Array> | null;
          try { item = await (timeout ? Promise.race([reading, timeout]) : reading); }
          catch { throw new StreamAgentError('TRANSPORT_INTERRUPTED', true); }
          finally { clearTimeout(timer); }
          if (item === null) { await flush(); continue; }
          const frames = item.done ? decoder.finish() : decoder.push(item.value);
          if (!item.done) resetIdle();
          const receivedAt = new Date();
          for (const frame of frames) {
            const { sequence, data } = validateEvent(frame, record.binding);
            if (sequence && sequence <= received) continue;
            if (sequence) received = sequence;
            timing?.received(frame.event, data);
            pending.push({ frame, receivedAt });
            if (!deadline) deadline = Date.now() + batchDelay;
            if (pending.length >= batchSize) {
              await flush();
              if (isTerminal(record.status)) return record;
            }
          }
          if (item.done) {
            await flush();
            if (!isTerminal(record.status)) throw new StreamAgentError('STREAM_INTERRUPTED', true);
            return record;
          }
          if (pending.length) {
            const schedule = options.schedule?.(record.state, pending, deadline, Date.now())
              ?? { flush: pending.some(item => item.frame.event !== 'task.preview'), deadline };
            if (schedule.flush) { await flush(); if (isTerminal(record.status)) return record; }
            else {
              if (!Number.isFinite(schedule.deadline)) throw new StreamAgentError('INVALID_CONFIGURATION');
              deadline = Math.min(deadline, schedule.deadline, Date.now() + batchDelay);
            }
          }
          // At most one outstanding network read; no new pull while commit is awaited.
          reading = read();
        }
      } finally { await reader.cancel().catch(() => {}); }
    } catch (error) {
      requireActive(options.signal);
      if (total.aborted || local.signal.aborted) throw new StreamAgentError('TIMEOUT', true);
      if (error instanceof StreamAgentError && error.code === 'HISTORY_UNAVAILABLE') {
        // Keep committed cursor and known task; no new POST on retention loss.
        await recover();
      } else throw error;
    } finally {
      clearTimeout(idle); local.abort();
      const observation = timing?.finish(record.status, !!options.signal?.aborted);
      if (observation) {
        try { void Promise.resolve(options.timing?.onObservation?.(observation)).catch(() => {}); } catch { /* Telemetry never changes task outcome. */ }
        if (options.timing?.report) void client.recordObservation(record.binding, record.identity, observation).catch(() => {});
      }
    }
    return record;
  }
}
