import { test } from 'node:test';
import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import { install, LIMITS } from './observability.mjs';
import { pinned, scenario } from './observability-fixture.mjs';

await pinned();
for (const kind of ['tool', 'failure', 'denied', 'cancel', 'plain', 'malicious_id']) test(`actual pinned 1.5.2 RPC noninterference: ${kind}`, { timeout: 40000 }, async () => {
  const before = await scenario({ kind, enabled: false });
  const after = await scenario({ kind });
  const project = ({ observations, ...rest }) => rest;
  assert.deepEqual(project(after), project(before));
  assert.ok(after.observations.length > 0);
  assert.ok(after.observations.some(x => x.kind === 'agent_start'));
  assert.ok(after.observations.some(x => x.kind === 'model_end'));
  assert.ok(after.observations.some(x => x.kind === 'agent_settled'));
  assert.ok(after.observations.some(x => x.kind === 'coverage'));
  assert.ok(!JSON.stringify(after.observations).includes('PRIVATE_'));
  if (['tool', 'failure', 'malicious_id'].includes(kind)) {
    assert.equal(after.tools, 1);
    assert.ok(after.observations.some(x => x.kind === 'tool_start' && x.tool === 'resource_read'));
    assert.ok(after.observations.some(x => x.kind === 'tool_end' && x.duration >= 0));
  }
  if (kind === 'malicious_id') assert.ok(after.observations.some(x => x.kind === 'tool_start' && x.call === null));
  if (kind === 'failure') assert.ok(after.observations.some(x => x.kind === 'tool_end' && x.status === 'error'));
  if (kind === 'denied') { assert.equal(after.tools, 0); assert.ok(after.observations.some(x => x.tool === 'denied_builtin' && x.status === 'error')); }
  if (kind === 'cancel') assert.equal(after.aborted, true);
});
for (const collect of [false, true]) test(`actual CLI collector outage/stall collect=${collect}`, { timeout: 40000 }, async () => {
  const expected = await scenario({ enabled: false });
  const actual = await scenario({ collect, stall: true });
  assert.equal(actual.answer, expected.answer); assert.equal(actual.tools, expected.tools); assert.equal(actual.settled, true);
});
test('concurrent actual Run channels remain isolated', { timeout: 30000 }, async () => {
  const [a,b] = await Promise.all([scenario({ kind: 'tool' }), scenario({ kind: 'failure' })]);
  assert.equal(a.tools, 1); assert.equal(b.tools, 1);
  assert.ok(a.observations.some(x => x.kind === 'tool_end'));
  assert.ok(b.observations.some(x => x.kind === 'tool_end'));
  assert.notEqual(a.observations, b.observations);
});
test('hooks synchronous undefined, privacy projection, bounded queue/calls/drop counters', async () => {
  const hooks = new Map(); const writes = [];
  const socket = new EventEmitter();
  Object.assign(socket, { writableLength: 0, unref() {}, setTimeout() {}, destroy() {}, end() {}, write(line) { writes.push(JSON.parse(line)); return true; } });
  const report = install({ on(n,f) { hooks.set(n,f); } }, '/tmp/fixture.sock', ['resource_read'], () => socket);
  const secret = 'PRIVATE_' + 'x'.repeat(100000);
  for (let i=0; i<1000; i++) assert.equal(hooks.get('tool_execution_start')({ toolCallId: secret, toolName: secret, args: { secret }, runId: 'forged', tags: [secret] }), undefined);
  assert.ok(report.stats().queued <= LIMITS.queue); assert.ok(report.stats().calls <= LIMITS.calls); assert.ok(report.stats().dropped > 0);
  await new Promise(resolve => setImmediate(resolve)); socket.emit('connect');
  await new Promise(resolve => setImmediate(resolve));
  assert.ok(writes.length > 0); assert.ok(writes.every(x => x.tool === 'unknown' && x.call === null));
  assert.ok(!JSON.stringify(writes).includes('PRIVATE_')); assert.ok(writes.every(x => x.dropped > 0));
  report.close();
});
test('malformed hook getters never escape and model metadata only', async () => {
  const hooks = new Map();
  const r=install({ on(n,f) { hooks.set(n,f); } }, undefined);
  assert.equal(hooks.get('message_end')({ get message() { throw Error('PRIVATE'); } }), undefined);
  assert.equal(r.stats().invalid, 1); r.close();
  await new Promise(resolve => setImmediate(resolve)); assert.equal(r.stats().closed, true);
});

test('deployment integrity: tampered fixed plugin refuses startup before any RPC child', async () => {
  const fs = await import('node:fs/promises'); const os = await import('node:os'); const path = await import('node:path');
  const { pathToFileURL } = await import('node:url');
  const directory = await fs.mkdtemp(path.join(os.tmpdir(), 'po-integrity-'));
  try {
    const source = new URL('./reporting/', import.meta.url);
    // On image tests the reviewed deployment entry lives at the fixed image path.
    const root = process.env.PI_TEST_CLI?.startsWith('/opt/pi/') ? new URL('file:///opt/pi/relay/') : source;
    for (const name of ['container-entry.mjs','observability.mjs','socket-relay.mjs','peer-status.mjs','diagnostic-output.mjs'])
      await fs.copyFile(new URL(name, root), path.join(directory, name));
    await fs.appendFile(path.join(directory, 'observability.mjs'), '\n// tampered\n');
    const { startContainerPi } = await import(pathToFileURL(path.join(directory, 'container-entry.mjs')).href);
    await assert.rejects(startContainerPi(directory), /integrity failure/);
  } finally { await fs.rm(directory, { recursive: true, force: true }); }
});
