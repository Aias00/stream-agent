import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import * as sdk from '../dist/index.js';

const shared = JSON.parse(readFileSync(new URL('../../conformance/v2-platform.json', import.meta.url), 'utf8'));
for (const c of shared.cases) test('platform conformance: ' + c.id, async () => {
  let count = 0;
  const http = new sdk.StreamAgentClient({origin: 'https://synthetic.invalid', apiKey: shared.api_key, maxAttempts: 1,
    fetch: async (url, init = {}) => {
      count++;
      assert.ok(c.request, 'local rejection must occur before transport');
      assert.equal(url, 'https://synthetic.invalid' + c.request.path);
      assert.equal(init.method ?? 'GET', c.request.method);
      assert.equal(init.redirect, 'error');
      const headers = new Headers(init.headers);
      for (const [name, value] of Object.entries(c.request.headers)) assert.equal(headers.get(name), value, name);
      for (const name of ['Idempotency-Key', 'Last-Event-ID', 'Content-Type'])
        if (!(name in c.request.headers)) assert.equal(headers.get(name), null, 'unexpected ' + name);
      assert.deepEqual(init.body === undefined ? null : JSON.parse(init.body), c.request.body);
      const r = c.response;
      const chunks = r.chunks_hex?.map(hex => Buffer.from(hex, 'hex'));
      const body = chunks ? new ReadableStream({start(controller) {for (const chunk of chunks) controller.enqueue(chunk); controller.close();}})
        : r.raw_body ?? JSON.stringify(r.body);
      return new Response(body, {status: r.status, headers: r.headers});
    }});
  const group = c.group === 'TaskDeliveryTools' ? new sdk[c.group](http, shared.identity, c.protocol ?? 2) : new sdk[c.group](http, shared.identity);
  let result, failure;
  try {
    if (c.operation === 'events') {
      const [id, cursor, preview, consumer] = c.args;
      const signal = AbortSignal.timeout(3000);
      const response = await group.events(id, cursor, signal, ...(c.group === 'V2Tasks' ? [preview, consumer ?? undefined] : []));
      const decoder = new sdk.SseDecoder();
      const frames = [];
      const reader = response.body.getReader();
      try {
        for (;;) {const next = await reader.read(); if (next.done) break; frames.push(...decoder.push(next.value));}
        frames.push(...decoder.finish());
      } finally {await reader.cancel();}
      result = frames;
    } else result = await group[c.operation](...c.args);
  } catch (e) {failure = e;}
  assert.equal(count, c.request ? 1 : 0, 'request count');
  const expectedError = c.expect.local_error ?? c.expect.error;
  if (expectedError) {
    assert.ok(failure instanceof sdk.StreamAgentError, String(failure));
    assert.equal(failure.code === 'HISTORY_UNAVAILABLE' ? 'HTTP_ERROR' : failure.code, expectedError);
    if (c.expect.status !== undefined) assert.equal(failure.status, c.expect.status);
    if (c.expect.reason !== undefined) assert.equal(failure.reason, c.expect.reason);
    if (c.expect.retryable !== undefined) assert.equal(failure.retryable, c.expect.retryable);
    if (c.expect.retry_after_seconds !== undefined) assert.equal(failure.retryAfterMs, c.expect.retry_after_seconds * 1000);
    assert.ok(!failure.message.includes(shared.api_key));
    assert.ok(!failure.message.includes('sensitive'));
  } else {
    assert.equal(failure, undefined, failure?.stack);
    assert.deepEqual(result, c.expect.frames ?? c.expect.body);
  }
});

test('platform transport keeps legacy allowlist and explicit conversation identity', async () => {
  let requests = 0;
  const client = new sdk.StreamAgentClient({origin:'https://synthetic.invalid',apiKey:shared.api_key,fetch:async()=>{requests++;throw Error('network');}});
  await assert.rejects(client.requestJson('/api/v2/tasks',shared.identity), {code:'INVALID_REQUEST'});
  await assert.rejects(client.platformRequest('POST','/api/v2/tasks/10000000-0000-4000-8000-000000000001/result',shared.identity,{body:{}}), {code:'INVALID_REQUEST'});
  assert.throws(()=>new sdk.ApplicationConversations(client,null),{code:'INVALID_IDENTITY'});
  assert.equal(requests,0);
});

test('non-keyed delivery command never replays an uncertain external effect', async () => {
  let requests=0;
  const client=new sdk.StreamAgentClient({origin:'https://synthetic.invalid',apiKey:shared.api_key,fetch:async()=>{requests++;throw Error('uncertain');}});
  await assert.rejects(new sdk.TaskDeliveryTools(client,shared.identity).start('10000000-0000-4000-8000-000000000001','20000000-0000-4000-8000-000000000002'),{code:'TRANSPORT_INTERRUPTED'});
  assert.equal(requests,1);
});
