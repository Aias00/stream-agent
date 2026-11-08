import test from 'node:test';
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { StreamAgentClient, DurableOperations, SseDecoder, validateTask, validateResult, validateEvent,
  recoveryAction, cursorSequence, StreamAgentError } from '../dist/index.js';
const hash = 'a'.repeat(64);
const binding = { capabilityId: 'example.answer', capabilityVersion: '1', schemaHash: hash, taskId: '11111111-1111-4111-8111-111111111111' };
const request = { capability_id: binding.capabilityId, capability_version: '1', input: { text: '合成' } };
const task = (status = 'RUNNING') => ({ id: '11111111-1111-4111-8111-111111111111', capability_id: binding.capabilityId, capability_version: '1', status });
const result = () => ({ task_id: '11111111-1111-4111-8111-111111111111', capability_version: '1', validation: 'VALIDATED', schema_hash: hash, data: { text: '合成' } });
const frame = (n, event = 'task.running', data = { status: 'RUNNING' }) => `id: 11111111-1111-4111-8111-111111111111:${n}\nevent: ${event}\ndata: ${JSON.stringify({ task_id: '11111111-1111-4111-8111-111111111111', ...data })}\n\n`;
function record(overrides = {}) {
  return { state: {}, origin: 'http://127.0.0.1', identity: { tenant: 'workspace:a', subject: 'user:a' },
    binding: { ...binding }, request: structuredClone(request), inputFingerprint: 'original-business-hash',
    taskId: '11111111-1111-4111-8111-111111111111', status: 'RUNNING', resultValidation: 'PENDING', hasResult: false,
    idempotencyKey: 'original-operation-key', cursor: null, ...overrides };
}
function client(fetch, options = {}) { return new StreamAgentClient({ origin: 'http://127.0.0.1', apiKey: 'synthetic-key', allowInsecureLoopback: true, fetch, ...options }); }
function store(initial, hooks = {}) {
  let current = initial;
  return { get current() { return current; }, async load() { return current; },
    async commitTask(receipt) { current = { ...current, taskId: receipt.id, binding: { ...current.binding, taskId: receipt.id }, status: receipt.status }; return current; },
    async commitEvents(events) {
      await hooks.beforeCommit?.(events);
      for (const { frame: event } of events) {
        const { data } = validateEvent(event, current.binding);
        current = { ...current, cursor: event.id ?? current.cursor,
          status: event.event === 'task.preview' ? current.status : event.event === 'task.snapshot' ? data.task.status : data.status };
        if (current.status === 'COMPLETED') {
          validateResult(data.result, current.binding);
          current = { ...current, hasResult: true, resultValidation: 'VALIDATED' };
        }
      }
      return current;
    } };
}
test('binding, trusted schema, optional exact business reference and terminal recovery', () => {
  assert.equal(validateTask(task(), binding).id, '11111111-1111-4111-8111-111111111111');
  assert.throws(() => validateTask({ ...task(), id: '22222222-2222-4222-8222-222222222222' }, binding), { code: 'INVALID_TASK' });
  assert.throws(() => validateTask({ ...task(), business_reference: { actor: 'b' } }, { ...binding, businessReference: { actor: 'a' } }), { code: 'INVALID_TASK' });
  assert.throws(() => validateResult({ ...result(), schema_hash: 'b'.repeat(64) }, binding), { code: 'INVALID_RESULT' });
  assert.equal(validateResult(result(), binding, data => data.text).data, '合成');
  for (const status of ['FAILED', 'CANCELLED', 'EXPIRED']) assert.equal(recoveryAction(record({ status })), 'REJECT_TERMINAL');
  assert.equal(recoveryAction(record({ status: 'FUTURE' })), 'REJECT_STATE');
  assert.equal(recoveryAction(record({ status: 'RUNNING', hasResult: true, resultValidation: 'VALIDATED' })), 'REJECT_STATE');
  assert.throws(() => cursorSequence('11111111-1111-4111-8111-111111111111', '11111111-1111-4111-8111-111111111111:9223372036854775808'), { code: 'INVALID_CURSOR' });
});
test('SSE splits UTF-8, CRLF and BOM; incomplete frame discarded, incomplete UTF-8 rejected', () => {
  const bytes = Buffer.from('\uFEFFid: 11111111-1111-4111-8111-111111111111:1\r\nevent: task.preview\r\ndata: 合成\r\n\r\n');
  const decoder = new SseDecoder(); let events = [];
  for (const byte of bytes) events.push(...decoder.push(Uint8Array.of(byte)));
  events.push(...decoder.finish());
  assert.deepEqual(events, [{ event: 'task.preview', id: '11111111-1111-4111-8111-111111111111:1', data: '合成' }]);
  const incomplete = new SseDecoder(); assert.deepEqual(incomplete.push(Buffer.from('data: unfinished')), []); assert.deepEqual(incomplete.finish(), []);
  const utf = new SseDecoder(); utf.push(Uint8Array.of(0xe4)); assert.throws(() => utf.finish(), { code: 'INVALID_UTF8' });
  assert.throws(() => new SseDecoder({ maxFrameBytes: 12 }).push(Buffer.from('data: 中文中文\n\n')), { code: 'FRAME_TOO_LARGE' });
  assert.throws(() => new SseDecoder({ maxStreamBytes: 5 }).push(Buffer.from(':test\n\n')), { code: 'STREAM_LIMIT' });
});
test('unknown submission reuses captured bytes/key; known and terminal tasks never POST', async () => {
  const seen = [];
  const c = client(async (url, init) => {
    seen.push({ url, key: init.headers['Idempotency-Key'], body: init.body });
    if (seen.length === 1) throw new TypeError('secret synthetic-key must not escape');
    return Response.json(task('QUEUED'));
  });
  const saved = store(record({ taskId: null, binding: { ...binding, taskId: null }, status: 'PENDING' }));
  await new DurableOperations(c).ensureTask(saved);
  assert.equal(saved.current.taskId, '11111111-1111-4111-8111-111111111111'); assert.equal(seen.length, 2); assert.deepEqual(seen[0], seen[1]);
  await new DurableOperations(c).ensureTask(saved);
  await new DurableOperations(c).ensureTask(store(record({ status: 'FAILED' })));
  assert.equal(seen.length, 2);
});
test('a rotated API key does not change the operation identity, scope or original key', async () => {
  const saved = store(record({ taskId: null, binding: { ...binding, taskId: null }, status: 'PENDING' }));
  const seen = [];
  const run = apiKey => new DurableOperations(client(async (_, init) => {
    seen.push(init.headers); return Response.json(task());
  }, { apiKey }));
  await run('rotated-key').ensureTask(saved);
  assert.equal(seen[0]['X-API-Key'], 'rotated-key'); assert.equal(seen[0]['X-Agent-Tenant'], 'workspace:a');
  assert.equal(seen[0]['Idempotency-Key'], 'original-operation-key');
});
test('event cursor is unchanged during/after failed commit and resumed from durable cursor', async () => {
  let release;
  const gate = new Promise(resolve => { release = resolve; });
  let entered;
  const started = new Promise(resolve => { entered = resolve; });
  const saved = store(record(), { beforeCommit: async () => { entered(); await gate; throw new Error('business rollback'); } });
  const c = client(async () => new Response(frame(1), { headers: { 'Content-Type': 'text/event-stream' } }));
  const observing = new DurableOperations(c).observe(saved);
  await started; assert.equal(saved.current.cursor, null); release();
  await assert.rejects(observing, /business rollback/); assert.equal(saved.current.cursor, null);
  const success = store(record({ cursor: '11111111-1111-4111-8111-111111111111:1' }));
  const c2 = client(async (_, init) => {
    assert.equal(init.headers['Last-Event-ID'], '11111111-1111-4111-8111-111111111111:1');
    return new Response(frame(2, 'task.completed', { status: 'COMPLETED', result: result() }), { headers: { 'Content-Type': 'text/event-stream' } });
  });
  await new DurableOperations(c2).observe(success); assert.equal(success.current.cursor, '11111111-1111-4111-8111-111111111111:2');
});
test('410 fetches same task/result and commits snapshot without another submission', async () => {
  const paths = []; const saved = store(record({ cursor: '11111111-1111-4111-8111-111111111111:2' }));
  const c = client(async (url, init) => {
    paths.push(url); assert.equal(init.method ?? 'GET', 'GET');
    if (url.includes('/events')) return new Response('', { status: 410 });
    return Response.json(url.endsWith('/result') ? result() : task('COMPLETED'));
  });
  await new DurableOperations(c).observe(saved); assert.equal(saved.current.status, 'COMPLETED');
  assert.equal(saved.current.cursor, '11111111-1111-4111-8111-111111111111:2'); assert.equal(paths.length, 3);
});
test('redirect refuses credential forwarding and errors do not expose key, payload or server body', async () => {
  let leaked = 0;
  const target = createServer((_, res) => { leaked++; res.end('leaked'); });
  await new Promise(resolve => target.listen(0, '127.0.0.1', resolve));
  const source = createServer((_, res) => { res.writeHead(302, { Location: `http://127.0.0.1:${target.address().port}/leak` }); res.end('private body'); });
  await new Promise(resolve => source.listen(0, '127.0.0.1', resolve));
  try {
    const c = new StreamAgentClient({ origin: `http://127.0.0.1:${source.address().port}`, apiKey: 'synthetic-secret', allowInsecureLoopback: true, maxAttempts: 1 });
    await assert.rejects(c.requestJson('/api/v1/tasks/11111111-1111-4111-8111-111111111111', null), error => {
      assert(error instanceof StreamAgentError); assert(!String(error).includes('synthetic-secret')); assert(!String(error).includes('private body')); return true;
    }); assert.equal(leaked, 0);
  } finally { source.closeAllConnections(); target.closeAllConnections(); await Promise.all([new Promise(r => source.close(r)), new Promise(r => target.close(r))]); }
});
test('bounded HTTP body, auth failure no fallback, explicit identity and observation abort', async () => {
  let calls = 0;
  const c = client(async () => { calls++; return new Response('private', { status: 403 }); });
  await assert.rejects(c.requestJson('/api/v1/tasks/11111111-1111-4111-8111-111111111111', { tenant: 'a', subject: 'b' }), { status: 403 }); assert.equal(calls, 1);
  await assert.rejects(c.requestJson('/api/v1/tasks/11111111-1111-4111-8111-111111111111', undefined), { code: 'INVALID_IDENTITY' }); assert.equal(calls, 1);
  await assert.rejects(client(async () => Response.json({ huge: 'a'.repeat(200) }), { maxResponseBytes: 30 }).requestJson('/api/v1/tasks/11111111-1111-4111-8111-111111111111', null), { code: 'RESPONSE_TOO_LARGE' });
  const abort = new AbortController(); abort.abort();
  await assert.rejects(new DurableOperations(c).observe(store(record()), { signal: abort.signal }), { code: 'OBSERVATION_CANCELLED' }); assert.equal(calls, 1);
});
test('runtime identities, binding, paths, origins, media types and cursors fail before network', async () => {
  let calls = 0;
  const c = client(async () => { calls++; return Response.json(task()); });
  for (const identity of [{}, { tenant: 'a' }, { tenant: undefined, subject: 'b' }, { tenant: 1, subject: 'b' }, []]) {
    await assert.rejects(c.getTask(binding, identity), { code: 'INVALID_IDENTITY' });
  }
  for (const path of ['/api/v1/tasks/../clients', '/api/v1/tasks/%2e%2e/result', '/api/v1/tasks/abc%2fresult', '/api/v1/tasks/synthetic-task', '/api/v1/tasks/11111111-1111-4111-8111-111111111111/cancel', '//host.test']) await assert.rejects(c.requestJson(path, null), { code: 'INVALID_REQUEST' });
  await assert.rejects(c.openEvents(binding.taskId, null, '22222222-2222-4222-8222-222222222222:1', new AbortController().signal), { code: 'INVALID_CURSOR' });
  for (const changed of [{ capabilityId: undefined }, { capabilityVersion: 1 }, { schemaHash: undefined }]) assert.throws(() => validateTask(task(), { ...binding, ...changed }), { code: 'INVALID_STATE' });
  for (const origin of ['https://user:secret@example.test', 'https://example.test/path', 'https://example.test?key=1', 'http://192.0.2.1']) assert.throws(() => client(async () => Response.json({}), { origin }), { code: 'INVALID_CONFIGURATION' });
  for (const apiKey of ['x\ny', 'key secret', '中文']) assert.throws(() => client(async () => Response.json({}), { apiKey }), { code: 'INVALID_CONFIGURATION' });
  assert.equal(calls, 0);
  await assert.rejects(client(async () => new Response('{}', { headers: { 'content-type': 'application/jsonfoobar' } })).getTask(binding, null), { code: 'INVALID_JSON' });
  await assert.rejects(client(async () => new Response('', { headers: { 'content-type': 'text/event-stream-evil' } })).openEvents(binding.taskId, null, null, new AbortController().signal), { code: 'INVALID_EVENT' });
});
test('invalid result envelope never reaches commit, and changing store identity/status fails closed', async () => {
  let delivered = 0;
  const invalid = client(async () => new Response(frame(1, 'task.completed', { status: 'COMPLETED', result: { ...result(), schema_hash: 'f'.repeat(64) } }), { headers: { 'Content-Type': 'text/event-stream' } }));
  await assert.rejects(new DurableOperations(invalid).observe(store(record(), { beforeCommit: () => { delivered++; } })), { code: 'INVALID_RESULT' }); assert.equal(delivered, 0);
  for (const patch of [{ identity: null }, { status: 'FUTURE_STATE' }, { cursor: binding.taskId + ':2' }]) {
    const original = record(); const bad = { load: async () => original, commitTask: async () => original, commitEvents: async () => ({ ...original, cursor: binding.taskId + ':1', ...patch }) };
    await assert.rejects(new DurableOperations(client(async () => new Response(frame(1), { headers: { 'Content-Type': 'text/event-stream' } }))).observe(bad), e => ['INVALID_COMMIT', 'INVALID_STATE'].includes(e.code));
  }
});
test('same-batch duplicate frames do not deliver twice; EOF resumes from committed cursor', async () => {
  let delivered = 0; const saved = store(record(), { beforeCommit: events => { delivered += events.length; } });
  await assert.rejects(new DurableOperations(client(async () => new Response(frame(1) + frame(1) + frame(2), { headers: { 'Content-Type': 'text/event-stream' } }))).observe(saved), { code: 'STREAM_INTERRUPTED' });
  assert.equal(delivered, 2); assert.equal(saved.current.cursor, binding.taskId + ':2');
});
test('typed creation validates frozen request before network; event handshake has a finite timeout', async () => {
  let calls = 0; const c = client(async () => { calls++; return Response.json(task()); });
  for (const requestBody of [null, { ...request, input: null }, { ...request, business_reference: { operation: 'different' } }]) {
    await assert.rejects(c.createTask(requestBody, { ...binding, businessReference: { operation: 'original' } }, null, 'original-key'), { code: 'INVALID_REQUEST' });
  }
  assert.equal(calls, 0);
  const slow = client(async (_, init) => new Promise((_, reject) => { init.signal.addEventListener('abort', () => reject(new Error('synthetic')), { once: true }); }), { requestTimeoutMs: 10 });
  // Keep Node alive while the SDK's intentionally unref'ed timeout is exercised.
  const keeper = setInterval(() => {}, 100);
  try { await assert.rejects(slow.openEvents(binding.taskId, null, null, new AbortController().signal), { code: 'TIMEOUT' }); }
  finally { clearInterval(keeper); }
});
test('historical legal origin trailing slash resumes without rewriting frozen origin; paths and foreign origins fail closed', async () => {
  let calls = 0;
  const api = client(async () => { calls++; return Response.json(task()); });
  const saved = store(record({ origin: 'http://127.0.0.1/' }));
  const resumed = await new DurableOperations(api).ensureTask(saved);
  assert.equal(resumed.origin, 'http://127.0.0.1/'); assert.equal(calls, 0);
  const submitting = store(record({ origin: 'http://127.0.0.1/', taskId: null, binding: { ...binding, taskId: null }, status: 'PENDING', cursor: null }));
  assert.equal((await new DurableOperations(api).ensureTask(submitting)).origin, 'http://127.0.0.1/'); assert.equal(calls, 1);
  for (const origin of ['http://localhost', 'http://127.0.0.1/path', 'http://127.0.0.1/a/..', 'http://127.0.0.1/?x=y', 'http://user:secret@127.0.0.1/']) {
    await assert.rejects(new DurableOperations(api).ensureTask(store(record({ origin }))), { code: 'INVALID_STATE' });
  }
  for (const origin of ['http://127.0.0.1/a/..', 'http://127.0.0.1\\', ' http://127.0.0.1/ ']) assert.throws(() => client(async () => Response.json(task()), { origin }), { code: 'INVALID_CONFIGURATION' });
  assert.equal(calls, 1);
});

test('timing reports survive callback failures without changing committed cursor or business result',async()=>{
 const observations=[],reports=[];
 const c=client(async(url,init)=>{
  if(url.endsWith('/observations')){reports.push(JSON.parse(init.body));return Response.json({accepted:true,observation_id:JSON.parse(init.body).observation_id});}
  return new Response(frame(1,'task.preview',{validation:'UNVALIDATED',delta:'text'})+frame(2,'task.completed',{status:'COMPLETED',result:result()}),{headers:{'content-type':'text/event-stream'}});
 });
 const saved=store(record());const before=performance.now();
 await new DurableOperations(c).observe(saved,{timing:{requestStartedAt:before,report:true,onObservation:value=>{observations.push(value);throw Error('private telemetry failure');}}});
 await new Promise(resolve=>setTimeout(resolve,0));
 assert.equal(saved.current.status,'COMPLETED');assert.equal(observations.length,1);assert.equal(reports.length,1);
 assert.equal(observations[0].basis,'request');assert.equal(observations[0].outcome,'completed');assert.ok(observations[0].first_content_ms<=observations[0].business_commit_ms);
 assert.equal(reports[0].observation_id,observations[0].observation_id);
});

test('execution report is scoped GET and rejects foreign task receipts and writes', async () => {
  let count=0;
  const http=client(async (url,options)=>{
    count++;assert.ok(url.endsWith('/'+binding.taskId+'/execution'));assert.equal(options.method,'GET');
    return new Response(JSON.stringify({task_id:binding.taskId,capability_id:binding.capabilityId,capability_version:binding.capabilityVersion,source:'durable_database',timing:{client_ttft_ms:null},usage:{complete:false,total_tokens:null}}),{headers:{'Content-Type':'application/json'}});
  });
  const value=await http.getExecution(binding,{tenant:'workspace:a',subject:'user:a'});
  assert.equal(value.timing.client_ttft_ms,null);assert.equal(value.usage.total_tokens,null);
  await assert.rejects(http.requestJson('/api/v1/tasks/'+binding.taskId+'/execution',null,{body:{},idempotencyKey:'write'}));
  assert.equal(count,1);
  const foreign=client(async()=>new Response(JSON.stringify({task_id:'foreign',source:'durable_database',timing:{},usage:{}}),{headers:{'Content-Type':'application/json'}}));
  await assert.rejects(foreign.getExecution(binding,null),error=>error.code==='INVALID_TASK');
});
