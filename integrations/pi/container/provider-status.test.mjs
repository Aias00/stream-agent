import { test } from 'node:test';
import assert from 'node:assert/strict';
import { stream } from '../node_modules/@earendil-works/pi-ai/dist/api/openai-completions.js';
import { providerStatusProbe } from './provider-status.mjs';

const model = { id: 'fixture', name: 'fixture', api: 'openai-completions', provider: 'fixture',
  baseUrl: 'https://fixture.invalid/v1', reasoning: false, input: ['text'], contextWindow: 4096,
  maxTokens: 100, cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 } };
const context = { messages: [{ role: 'user', content: 'fixture', timestamp: 0 }] };
const chunk = (delta, finish_reason = null) => 'data: ' + JSON.stringify({ id: 'fixture',
  object: 'chat.completion.chunk', choices: [{ index: 0, delta, finish_reason }] }) + '\n\n';
const encoder = new TextEncoder();

for (const kind of ['success', 'rejected400', 'rejected429', 'stream_failure', 'connection_failure',
  'empty_stream', 'sse_error', 'content_filter']) {
  test(`real Pi provider status coverage: ${kind}`, async () => {
    const probe = providerStatusProbe();
    const callback = [];
    let requests = 0;
    const fetch = probe.wrapFetch(async () => {
      requests++;
      if (kind === 'connection_failure') throw new Error('synthetic 429 text must remain unknown');
      if (kind.startsWith('rejected')) return new Response('{"error":{"message":"fixture rejection"}}', {
        status: Number(kind.slice(8)), headers: { 'content-type': 'application/json' } });
      if (kind === 'empty_stream') return new Response('data: [DONE]\n\n',
        { status: 200, headers: { 'content-type': 'text/event-stream' } });
      if (kind === 'sse_error') return new Response('data: {"error":{"message":"fixture"}}\n\n',
        { status: 200, headers: { 'content-type': 'text/event-stream' } });
      if (kind === 'content_filter') return new Response(chunk({}, 'content_filter') + 'data: [DONE]\n\n',
        { status: 200, headers: { 'content-type': 'text/event-stream' } });
      if (kind === 'stream_failure') {
        let reads = 0;
        return new Response(new ReadableStream({ pull(controller) {
          if (reads++ === 0) controller.enqueue(encoder.encode(chunk({ role: 'assistant', content: 'partial' })));
          else controller.error(new Error('synthetic stream interruption'));
        } }), { status: 200, headers: { 'content-type': 'text/event-stream' } });
      }
      return new Response(chunk({ role: 'assistant', content: 'ok' }) + chunk({}, 'stop') + 'data: [DONE]\n\n',
        { status: 200, headers: { 'content-type': 'text/event-stream' } });
    });
    const events = stream(model, context, { apiKey: 'fixture-only', fetch, maxRetries: 0,
      onResponse(response) { callback.push(response.status); probe.onResponse(response); } });
    for await (const event of events) { /* drain without retaining payload or error text */ }
    const result = await events.result();
    assert.equal(requests, 1, 'fixture must never retry or call a real endpoint');
    assert.equal(result.stopReason, kind === 'success' ? 'stop' : 'error');
    const expected = kind === 'connection_failure' ? null : kind.startsWith('rejected') ? Number(kind.slice(8)) : 200;
    assert.equal(probe.snapshot().status, expected);
    // Pi only invokes onResponse after SDK withResponse succeeds: non-2xx rejection bypasses it.
    assert.deepEqual(callback, ['success', 'stream_failure', 'empty_stream', 'sse_error', 'content_filter'].includes(kind) ? [200] : []);
    if (kind === 'content_filter') assert.equal(result.rawStopReason, 'content_filter');
    assert.deepEqual(Object.keys(probe.snapshot()).sort(), ['source', 'status']);
  });
}

test('probe accepts only HTTP integers and does not inspect sensitive fields', async () => {
  const probe = providerStatusProbe();
  for (const status of ['429', NaN, 99, 600, 200.5, null]) probe.onResponse({ status });
  assert.deepEqual(probe.snapshot(), { status: null, source: 'unknown' });
  probe.onResponse({ status: 503, get headers() { throw new Error('must not read'); } });
  assert.deepEqual(probe.snapshot(), { status: 503, source: 'provider_callback' });
  const failure = new Error('fixture');
  await assert.rejects(probe.wrapFetch(async () => { throw failure; })(), e => e === failure);
  assert.deepEqual(probe.snapshot(), { status: null, source: 'unknown' });
});
