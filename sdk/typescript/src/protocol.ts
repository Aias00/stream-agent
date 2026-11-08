export type ErrorCode = 'INVALID_CONFIGURATION' | 'INVALID_IDENTITY' | 'INVALID_REQUEST'
  | 'INVALID_CONVERSATION' | 'INVALID_CONVERSATION_TURN' | 'INVALID_TASK' | 'INVALID_RESULT' | 'INVALID_EVENT' | 'INVALID_CURSOR'
  | 'INVALID_RESPONSE' | 'HTTP_ERROR' | 'TRANSPORT_INTERRUPTED' | 'RESPONSE_TOO_LARGE' | 'INVALID_JSON'
  | 'HISTORY_UNAVAILABLE' | 'STREAM_INTERRUPTED' | 'STREAM_LIMIT' | 'FRAME_TOO_LARGE'
  | 'INVALID_UTF8' | 'OBSERVATION_CANCELLED' | 'TIMEOUT' | 'INVALID_STATE' | 'INVALID_COMMIT';
/** No response body, request URL, credential, cause or upstream message is attached. */
export class StreamAgentError extends Error {
  constructor(readonly code: ErrorCode, readonly retryable = false, readonly status?: number, readonly retryAfterMs?: number, readonly reason?: string) {
    super(`Stream Agent: ${code}${status === undefined ? '' : ` (HTTP ${status})`}`);
    this.name = 'StreamAgentError';
  }
}
export type BusinessIdentity = { tenant: string; subject: string } | null;
export type TaskStatus = 'QUEUED' | 'RUNNING' | 'COMPLETED' | 'FAILED' | 'CANCELLED' | 'EXPIRED';
export type JsonObject = { [key: string]: unknown };
export interface TaskBinding {
  capabilityId: string;
  capabilityVersion: string;
  taskId?: string | null;
  /** Trusted local publication artifact, never learned from a result. */
  schemaHash: string;
  businessReference?: JsonObject;
}
export interface CreateTaskRequest {
  capability_id: string;
  capability_version: string;
  input: JsonObject;
  business_reference?: JsonObject;
  context_refs?: readonly JsonObject[];
}
export interface TaskReceipt extends JsonObject {
  id: string;
  status: TaskStatus;
  capability_id: string;
  capability_version: string;
  business_reference?: JsonObject;
  error?: string | null;
  result_status?: 'PENDING' | 'VALIDATED' | 'INVALID';
}
export interface ResultReceipt<T = JsonObject> {
  task_id: string;
  capability_version: string;
  schema_hash: string;
  validation: 'VALIDATED';
  data: T;
}
export const taskStatuses: readonly TaskStatus[] = ['QUEUED', 'RUNNING', 'COMPLETED', 'FAILED', 'CANCELLED', 'EXPIRED'];
export const isTerminal = (status: string) => ['COMPLETED', 'FAILED', 'CANCELLED', 'EXPIRED'].includes(status);
export function object(value: unknown): value is JsonObject {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}
export function taskIdentifier(value: unknown): value is string {
  return typeof value === 'string' && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(value);
}
export function identityHeaders(identity: BusinessIdentity): Record<string, string> {
  if (identity === null) return {}; // Explicit legacy application scope; never an error fallback.
  if (!object(identity) || typeof identity.tenant !== 'string' || typeof identity.subject !== 'string' || !/^[A-Za-z0-9][A-Za-z0-9._:@/-]{0,127}$/.test(identity.tenant)
    || !/^[A-Za-z0-9][A-Za-z0-9._:@/-]{0,127}$/.test(identity.subject)) {
    throw new StreamAgentError('INVALID_IDENTITY');
  }
  return { 'X-Agent-Tenant': identity.tenant, 'X-Agent-Subject': identity.subject };
}
function canonical(value: unknown): string {
  if (Array.isArray(value)) return '[' + value.map(canonical).join(',') + ']';
  if (object(value)) return '{' + Object.keys(value).sort().map(key => JSON.stringify(key) + ':' + canonical(value[key])).join(',') + '}';
  const encoded = JSON.stringify(value);
  if (encoded === undefined) throw new StreamAgentError('INVALID_REQUEST');
  return encoded;
}
export function validateBinding(binding: TaskBinding): void {
  if (!object(binding) || typeof binding.capabilityId !== 'string' || typeof binding.capabilityVersion !== 'string'
    || typeof binding.schemaHash !== 'string' || !/^[A-Za-z0-9_.-]{1,100}$/.test(binding.capabilityId)
    || !/^[A-Za-z0-9_.-]{1,32}$/.test(binding.capabilityVersion)
    || !/^[a-f0-9]{64}$/.test(binding.schemaHash)
    || (binding.taskId != null && !taskIdentifier(binding.taskId))
    || (binding.businessReference !== undefined && !object(binding.businessReference))) {
    throw new StreamAgentError('INVALID_STATE');
  }
}
export function validateTask(raw: unknown, binding: TaskBinding): TaskReceipt {
  validateBinding(binding);
  if (!object(raw) || !taskIdentifier(raw.id) || !taskStatuses.includes(raw.status as TaskStatus)
    || raw.capability_id !== binding.capabilityId || raw.capability_version !== binding.capabilityVersion
    || (binding.taskId != null && raw.id !== binding.taskId)
    || (raw.error != null && typeof raw.error !== 'string')
    || (raw.result_status !== undefined && !['PENDING', 'VALIDATED', 'INVALID'].includes(raw.result_status as string))
    || (binding.businessReference !== undefined && (!object(raw.business_reference)
      || canonical(raw.business_reference) !== canonical(binding.businessReference)))) {
    throw new StreamAgentError('INVALID_TASK');
  }
  return raw as TaskReceipt;
}
export function validateResult<T = JsonObject>(raw: unknown, binding: TaskBinding,
  decode?: (data: JsonObject) => T): ResultReceipt<T> {
  validateBinding(binding);
  if (!binding.taskId || !object(raw) || raw.task_id !== binding.taskId
    || raw.capability_version !== binding.capabilityVersion || raw.validation !== 'VALIDATED'
    || raw.schema_hash !== binding.schemaHash || !object(raw.data)) {
    throw new StreamAgentError('INVALID_RESULT');
  }
  return { task_id: binding.taskId, capability_version: binding.capabilityVersion,
    schema_hash: binding.schemaHash, validation: 'VALIDATED', data: decode ? decode(raw.data) : raw.data as T };
}
export interface SseFrame { event: string; id?: string; data: string }
export interface ReceivedFrame { frame: SseFrame; receivedAt: Date }
export function cursorSequence(taskId: string, cursor: string | null | undefined): bigint {
  if (cursor == null) return 0n;
  if (typeof cursor !== 'string') throw new StreamAgentError('INVALID_CURSOR');
  if (!taskIdentifier(taskId) || !cursor.startsWith(taskId + ':')) throw new StreamAgentError('INVALID_CURSOR');
  const suffix = cursor.slice(taskId.length + 1);
  if (!/^[1-9][0-9]{0,18}$/.test(suffix)) throw new StreamAgentError('INVALID_CURSOR');
  const value = BigInt(suffix);
  if (value > 9223372036854775807n) throw new StreamAgentError('INVALID_CURSOR');
  return value;
}
export function parseJson(text: string): unknown {
  try { return JSON.parse(text); } catch { throw new StreamAgentError('INVALID_JSON'); }
}
/** Validate protocol envelopes; application DTO/business validation still belongs to the commit adapter. */
export function validateEvent(frame: SseFrame, binding: TaskBinding): { data: JsonObject; sequence: bigint } {
  if (!binding.taskId) throw new StreamAgentError('INVALID_STATE');
  const data = parseJson(frame.data);
  if (!object(data)) throw new StreamAgentError('INVALID_EVENT');
  if (frame.event === 'stream.error') {
    if (frame.id !== undefined) throw new StreamAgentError('INVALID_EVENT');
    if (data.code === 'EVENT_HISTORY_EXPIRED' || data.code === 'EVENT_FRAME_TOO_LARGE') throw new StreamAgentError('HISTORY_UNAVAILABLE', true, 410);
    throw new StreamAgentError('STREAM_INTERRUPTED', data.retryable !== false, data.retryable === false ? 403 : undefined);
  }
  if (frame.event === 'task.snapshot') {
    if (frame.id !== undefined) throw new StreamAgentError('INVALID_EVENT');
    validateTask(data.task, binding);
    if (data.task_id !== undefined && data.task_id !== binding.taskId) throw new StreamAgentError('INVALID_EVENT');
    if ((data.task as TaskReceipt).status === 'COMPLETED') validateResult(data.result, binding);
    return { data, sequence: 0n };
  }
  const sequence = cursorSequence(binding.taskId, frame.id);
  if (!sequence || data.task_id !== binding.taskId) throw new StreamAgentError('INVALID_EVENT');
  if (frame.event === 'task.preview') {
    if (data.validation !== 'UNVALIDATED' || typeof data.delta !== 'string' || data.delta.length > 65536) throw new StreamAgentError('INVALID_EVENT');
  } else {
    const status: Record<string, TaskStatus> = { 'task.accepted': 'QUEUED', 'task.queued': 'QUEUED',
      'task.running': 'RUNNING', 'task.completed': 'COMPLETED', 'task.failed': 'FAILED',
      'task.cancelled': 'CANCELLED', 'task.expired': 'EXPIRED' };
    if (!status[frame.event] || data.status !== status[frame.event]) throw new StreamAgentError('INVALID_EVENT');
  }
  if (frame.event === 'task.completed') validateResult(data.result, binding);
  return { data, sequence };
}
export type RecoveryAction = 'SUBMIT_SAME_KEY' | 'RESUME_TASK' | 'READ_RESULT' | 'RETURN_RESULT'
  | 'REJECT_TERMINAL' | 'REJECT_VALIDATION' | 'REJECT_STATE';
export interface RecoveryState { taskId?: string | null; status: string; resultValidation?: string | null; hasResult?: boolean; idempotencyKey: string }
export function recoveryAction(state: RecoveryState): RecoveryAction {
  if (typeof state.idempotencyKey !== 'string' || !/^[A-Za-z0-9_.:-]{1,128}$/.test(state.idempotencyKey)
    || (state.taskId != null && !taskIdentifier(state.taskId))
    || !['PENDING', ...taskStatuses].includes(state.status)
    || (state.resultValidation != null && !['PENDING', 'VALIDATED', 'FAILED', 'INVALID'].includes(state.resultValidation))) return 'REJECT_STATE';
  if (state.resultValidation === 'FAILED' || state.resultValidation === 'INVALID') return 'REJECT_VALIDATION';
  if (['FAILED', 'CANCELLED', 'EXPIRED'].includes(state.status)) return 'REJECT_TERMINAL';
  if (state.hasResult) return state.status === 'COMPLETED' && state.resultValidation === 'VALIDATED' && !!state.taskId ? 'RETURN_RESULT' : 'REJECT_STATE';
  if (state.status === 'COMPLETED') return state.taskId ? 'READ_RESULT' : 'REJECT_STATE';
  return state.taskId ? 'RESUME_TASK' : state.status === 'PENDING' ? 'SUBMIT_SAME_KEY' : 'REJECT_STATE';
}

export function sameJson(first: unknown, second: unknown): boolean { return canonical(first) === canonical(second); }
