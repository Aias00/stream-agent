import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { StreamAgentClient, DurableOperations, SseDecoder, validateTask, validateResult, validateEvent, recoveryAction } from '../dist/index.js';
const fixture = JSON.parse(readFileSync(new URL('../../conformance/v1.json', import.meta.url)));
const binding = { capabilityId: fixture.binding.capability_id, capabilityVersion: fixture.binding.capability_version, schemaHash: fixture.binding.schema_hash };
const origin = 'http://127.0.0.1';
const identity = { tenant: 'synthetic-space', subject: 'synthetic-user' };
function local(input) { return { taskId: input.task_id, status: input.status === 'UNKNOWN' && input.task_id == null ? 'PENDING' : input.status, resultValidation: input.result_validation, hasResult: input.has_result, idempotencyKey: input.idempotency_key }; }
function record(input, cursor = null) { return { ...local(input), state: {}, origin, identity, binding: { ...binding, taskId: input.task_id }, request: input.request ?? { capability_id: binding.capabilityId, capability_version: binding.capabilityVersion, input: {} }, inputFingerprint: 'synthetic-original-hash', cursor }; }
function memory(initial, hooks = {}) {
 let current = initial; const delivered = [];
 return { get current() { return current; }, delivered, async load() { return current; },
  async commitTask(task) { current = { ...current, taskId: task.id, binding: { ...binding, taskId: task.id }, status: task.status, resultValidation: task.result_status }; return current; },
  async commitEvents(events) {
   delivered.push(...events.map(e => e.frame)); await hooks.before?.(events, delivered.length);
   for (const { frame } of events) { const { data } = validateEvent(frame, current.binding); const status = frame.event === 'task.snapshot' ? data.task.status : frame.event === 'task.preview' ? current.status : data.status;
    current = { ...current, cursor: frame.id ?? current.cursor, status };
    if (status === 'COMPLETED') current = { ...current, resultValidation: 'VALIDATED', hasResult: true, state: validateResult(data.result, current.binding).data };
   }
   hooks.after?.(events, delivered.length); return current;
  } };
}
function client(fetch) { return new StreamAgentClient({ origin, apiKey: 'synthetic-fixture-key', allowInsecureLoopback: true, fetch }); }
function stream(chunks) { return new Response(new ReadableStream({ start(c) { for (const chunk of chunks) c.enqueue(Buffer.from(chunk, 'hex')); c.close(); } }), { headers: { 'Content-Type': 'text/event-stream' } }); }
function errorClass(error) { return ({ FRAME_TOO_LARGE: 'READ_BUDGET', STREAM_LIMIT: 'READ_BUDGET', HTTP_ERROR: error.status === 403 ? 'AUTHORIZATION' : 'HTTP_ERROR' })[error.code] ?? error.code; }
for (const c of fixture.cases) test('conformance: ' + c.id, async () => {
 const { input, expect } = c;
 if (c.kind === 'task_receipt' || c.kind === 'result_receipt') {
  const run = () => (c.kind === 'task_receipt' ? validateTask : validateResult)(input.body, { ...binding, taskId: input.expected_task_id });
  if (expect.accepted) run(); else assert.throws(run); return;
 }
 if (c.kind === 'recovery') { assert.equal(recoveryAction(local(input)), expect.action); return; }
 if (c.kind === 'sse') {
  if (!input.delivery) {
   const decoder = new SseDecoder({ maxFrameBytes: input.max_frame_bytes }); const frames = []; let error;
   try { for (const chunk of input.chunks_hex) frames.push(...decoder.push(Buffer.from(chunk, 'hex'))); frames.push(...decoder.finish()); } catch (e) { error = e; }
   assert.deepEqual(frames, expect.frames); assert.equal(!error, expect.accepted); if (error) assert.equal(errorClass(error), expect.error); return;
  }
  const abort = new AbortController(); let commit = 0; let called = 0;
  const store = memory(record({ task_id: input.expected_task_id, status: 'RUNNING', result_validation: 'PENDING', idempotency_key: 'synthetic-key' }, input.initial_cursor), {
   before: () => { if (input.commit_outcomes?.[commit++] === false) throw Object.assign(new Error('synthetic rollback'), { code: 'COMMIT_FAILED' }); },
   after: (_, count) => { if (count === input.cancel_after_frames) abort.abort(); }
  }); let error;
  try { await new DurableOperations(client(async () => { called++; return stream(input.chunks_hex); })).observe(store, { batchSize: 1, maxFrameBytes: input.max_frame_bytes, signal: abort.signal }); } catch (e) { error = e; }
  // A finite fixture closes an otherwise healthy running stream; it is resumable, not a failed frame.
  if (expect.accepted) assert(['STREAM_INTERRUPTED', 'OBSERVATION_CANCELLED'].includes(error?.code)); else assert.equal(errorClass(error), expect.error);
  assert.equal(store.current.cursor, expect.committed_cursor); assert.equal(store.delivered.length, expect.delivered_count);
  if (expect.error === 'INVALID_CURSOR') assert.equal(called, 0);
  if (input.cancel_after_frames) assert.deepEqual(store.delivered, expect.frames);
  return;
 }
 if (c.kind === 'transport') {
  const calls = []; const abort = new AbortController();
  const store = memory(record(input.operation, input.wire[0].headers?.['Last-Event-ID'] ?? null), { after: (_, count) => { if (input.wire.some(w => w.response.local_abort_after_frames === count)) abort.abort(); } });
  const api = client(async (url, init) => {
   const wire = input.wire[calls.length]; assert(wire, 'unexpected network request');
   const call = { method: init.method ?? 'GET', path: new URL(url).pathname + new URL(url).search, body: init.body, headers: init.headers }; calls.push(call);
   assert.equal(call.method, wire.method); assert.equal(call.path, wire.path);
   for (const [key, value] of Object.entries(wire.headers ?? {})) assert.equal(init.headers[key], value);
   if (wire.body) assert.deepEqual(JSON.parse(init.body), wire.body);
   if (wire.response.network_error) throw new TypeError('synthetic network failure');
   if (wire.response.chunks_hex) return stream(wire.response.chunks_hex);
   return Response.json(wire.response.body, { status: wire.response.status });
  }); let error;
  try {
   if (input.command === 'cancel') { const task = await api.cancelTask(store.current.binding, identity); await store.commitTask(task); }
   else if (!input.operation.task_id) await new DurableOperations(api).ensureTask(store);
   else if (input.wire[0].path.endsWith('/events?preview=true')) await new DurableOperations(api).observe(store, { batchSize: 1, signal: abort.signal });
   else { await api.getTask(store.current.binding, identity); if (input.wire.length > 1) await new DurableOperations(api).observe(store, { batchSize: 1 }); }
  } catch (e) { error = e; }
  if (expect.accepted) assert(!error || ['STREAM_INTERRUPTED', 'OBSERVATION_CANCELLED'].includes(error.code), String(error));
  else assert.equal(errorClass(error), expect.error);
  assert.equal(calls.length, input.wire.length); assert.equal(calls.filter(x => x.method === 'POST').length, expect.post_count);
  if ('remote_cancel_count' in expect) assert.equal(calls.filter(x => x.path.endsWith('/cancel')).length, expect.remote_cancel_count);
  if (expect.task_id) assert.equal(store.current.taskId, expect.task_id);
  if (expect.data) assert.deepEqual(store.current.state, expect.data);
  if (expect.distinct_idempotency_keys) assert.equal(new Set(calls.map(x => x.headers['Idempotency-Key'])).size, expect.distinct_idempotency_keys);
  if (expect.distinct_request_bodies) assert.equal(new Set(calls.map(x => x.body)).size, expect.distinct_request_bodies);
  if (expect.action !== 'PAUSED' && expect.accepted) assert.equal(recoveryAction(store.current), expect.action);
  return;
 }
 assert.fail('Unimplemented fixture kind: ' + c.kind);
});
