import assert from 'node:assert/strict';
import test from 'node:test';
import { once } from 'node:events';
import { PassThrough } from 'node:stream';
import { bridgeEnvelopeStreams } from './acp-worker.mjs';
import { AcpFrames, FRAME_LIMIT } from './protocol.mjs';
import { attachBridgeConnection } from '../engines/acpx-container-bridge.mjs';
const wire = value => JSON.stringify({ jsonrpc: '2.0', method: 'streamagent/acp-bridge', params: value }) + '\n';

test('fragmented JSON-RPC data preserves standard bridge frames, per-run values and no control receipts', async () => {
  const { decoder, encoder } = bridgeEnvelopeStreams();
  const input = new AcpFrames(); input.pipe(decoder);
  const commands = [], events = [];
  decoder.on('data', b => commands.push(JSON.parse(b.toString())));
  encoder.on('data', b => events.push(JSON.parse(b.toString())));
  const command = { type: 'start', requestId: 'lease-a', prompt: '你好', agentEnv: { OPENAI_API_KEY: 'synthetic-a' } };
  const bytes = Buffer.from(wire(command));
  for (let n = 0; n < bytes.length; n += 3) input.write(bytes.subarray(n, n + 3));
  input.end(); await once(decoder, 'end');
  const event = JSON.stringify({ type: 'delta', text: 'answer' }) + '\n';
  encoder.write(Buffer.from(event.slice(0, 7))); encoder.end(Buffer.from(event.slice(7)));
  await once(encoder, 'end');
  assert.deepEqual(commands, [command]);
  assert.deepEqual(events, [{ jsonrpc: '2.0', method: 'streamagent/acp-bridge', params: { type: 'delta', text: 'answer' } }]);
  assert.equal(events[0].clean, undefined);
});

test('malformed envelope, frame overflow and partial final output fail closed', async () => {
  for (const bad of [ { jsonrpc: '2.0', method: 'control', params: {} },
    { jsonrpc: '2.0', method: 'streamagent/acp-bridge', params: {}, op: 'stop' },
    { jsonrpc: '2.0', method: 'streamagent/acp-bridge', params: [] } ]) {
    const { decoder } = bridgeEnvelopeStreams(); const failed = once(decoder, 'error');
    decoder.end(JSON.stringify(bad)); assert.match((await failed)[0].message, /ACP_ENVELOPE/);
  }
  for (const bad of [Buffer.from('partial'), Buffer.alloc(FRAME_LIMIT + 1, 97)]) {
    const { encoder } = bridgeEnvelopeStreams(); const failed = once(encoder, 'error');
    encoder.resume(); encoder.end(bad); assert.match((await failed)[0].message, /ACP_(TRUNCATED|FRAME_LIMIT)/);
  }
});

test('trusted outer-group option reaches acpx without allowing a task command to change it', async () => {
  async function run(options, commandOption) {
    let supplied;
    const input = new PassThrough(), output = new PassThrough(); output.resume();
    const ended = new Promise(resolve => output.on('data', b => { if (b.toString().includes('"type":"settled"')) resolve(); }));
    const acpxModule = { createMemorySessionStore: () => ({}), createAgentRegistry: () => ({}),
      createAcpRuntime: value => { supplied = value; return { ensureSession: async () => { throw new Error('fixture-before-dispatch'); }, close: async () => {} }; } };
    const bridge = attachBridgeConnection(input, output, { ...options, acpxModule });
    input.write(JSON.stringify({ type: 'start', requestId: 'owned', agent: 'pi', cwd: '/synthetic', prompt: 'synthetic', allowedTools: [], processGroupCleanup: commandOption }) + '\n');
    await ended;
    input.end(); output.end(); bridge.close?.();
    return supplied;
  }
  assert.equal((await run({}, false)).processGroupCleanup, true);
  assert.equal((await run({ processGroupCleanup: false }, true)).processGroupCleanup, false);
});
