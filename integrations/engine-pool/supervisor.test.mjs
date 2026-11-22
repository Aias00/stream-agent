import { test as nodeTest } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import net from 'node:net';
import path from 'node:path';
import { randomUUID, createHash } from 'node:crypto';
import { fileURLToPath } from 'node:url';
import { once } from 'node:events';
import { fork } from 'node:child_process';
import { createSupervisor } from './supervisor.mjs';
import { census, identity } from './census.mjs';
import { partitionFingerprint } from './partition.mjs';
import { AcpFrames, decodeControl, socketPath, CONTROL_LIMIT, FRAME_LIMIT } from './protocol.mjs';

const ENGINE = fileURLToPath(new URL('./fixtures/engine.mjs', import.meta.url));
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
const descriptor = { tenantId: 't', clientId: 'c', businessIdentity: 'review:synthetic', capability: 'read',
  definition: 'fixture', version: '1', grants: ['model:synthetic'], scopes: ['resource:fixture'],
  tools: ['resource_read'], modelRoute: 'synthetic', engine: 'fixture', image: 'sha256:fixture',
  resourceConfig: { memory: '1GiB', cpus: 1 }, engineConfig: { immutable: true } };
const PARTITION = partitionFingerprint(descriptor);
const test = (name, body) => nodeTest(name, { timeout: 30000 }, body);
async function until(predicate, timeout = 6000) {
  const deadline = Date.now() + timeout;
  do { const result = await predicate(); if (result) return result; await sleep(25); } while (Date.now() < deadline);
  assert.fail('Timed out waiting for observable process/transport state');
}
async function command(address, value) {
  const socket = net.createConnection(address);
  try {
    return await new Promise((resolve, reject) => {
      let content = '', ended = false;
      socket.setTimeout(10000, () => socket.destroy(new Error('control timeout')));
      socket.setEncoding('utf8');
      socket.on('error', reject);
      socket.on('data', bytes => { content += bytes; });
      socket.once('connect', () => socket.write(JSON.stringify(value) + '\n'));
      socket.once('end', () => {
        ended = true;
        try { resolve(JSON.parse(content)); } catch (error) { reject(error); }
      });
      socket.once('close', () => { if (!ended) reject(new Error('Control closed without response')); });
    });
  } finally { socket.destroy(); }
}
async function client(address) {
  const socket = net.createConnection(address);
  const frames = [], waiters = new Set();
  let pending = '';
  socket.on('error', () => {});
  socket.setEncoding('utf8');
  socket.on('data', bytes => {
    pending += bytes;
    while (pending.includes('\n')) {
      const at = pending.indexOf('\n'); frames.push(JSON.parse(pending.slice(0, at))); pending = pending.slice(at + 1);
      for (const wake of waiters) wake();
    }
  });
  await once(socket, 'connect');
  return { socket, frames,
    send: value => socket.write(JSON.stringify({ jsonrpc: '2.0', ...value }) + '\n'),
    read: predicate => until(() => frames.find(predicate)) };
}
async function fixture(t, options = {}) {
  // Short real path: Darwin /tmp and many test-runner temp paths are symlinks or too long for Unix sockets.
  const root = await fs.mkdtemp('/private/tmp/ep-').catch(async error => {
    if (error.code !== 'ENOENT') throw error;
    return fs.mkdtemp('/tmp/ep-');
  });
  await fs.chmod(root, 0o700);
  const hostId = randomUUID(), hostGeneration = '7';
  const host = await createSupervisor({ enabled: true, root, hostId, hostGeneration, partition: PARTITION,
    dedicatedNamespace: false, cleanupTimeoutMs: 4000, attachTimeoutMs: 4000,
    buildLaunch: () => ({ command: [process.execPath, ENGINE], env: {} }), ...options }).catch(async error => {
    await fs.rm(root, { recursive: true });
    throw error;
  });
  const leases = [];
  const msg = (op, lease = {}) => ({ v: 1, op, hostId, hostGeneration, ...lease });
  const control = (op, lease) => command(host.controlPath, msg(op, lease));
  t.after(async () => {
    for (const lease of leases) await control('stop', lease).catch(() => {});
    await host.close();
    // Preserve UNKNOWN artifacts on assertion failure; never report an escaped task as clean.
    if (!host.status().slots.some(slot => slot.active)) await fs.rm(root, { recursive: true });
  });
  async function prepare(slot, generation, identityValue = `slot${slot}`) {
    const lease = { slot, leaseGeneration: String(generation), runId: randomUUID(), partition: PARTITION };
    const task = path.join(root, 'tasks', String(slot), String(generation));
    for (const directory of [path.join(root, 'tasks'), path.join(root, 'tasks', String(slot)), task,
      path.join(task, 'channels'), path.join(task, 'workspace')]) {
      await fs.mkdir(directory, { mode: 0o700 }).catch(error => { if (error.code !== 'EEXIST') throw error; });
    }
    await fs.writeFile(path.join(task, 'channels', 'identity.json'), JSON.stringify({ identity: identityValue,
      modelGrant: `model-${identityValue}`, toolToken: `tool-${identityValue}` }), { mode: 0o600 });
    leases.push(lease);
    return lease;
  }
  async function launch(slot, generation = 1) {
    const lease = await prepare(slot, generation);
    const result = await control('start', lease);
    assert.equal(result.ok, true, JSON.stringify(result));
    const data = await client(result.dataPath);
    const ready = (await data.read(frame => frame.method === 'fixture/ready')).params;
    return { lease, result, data, ready };
  }
  return { root, host, hostId, hostGeneration, prepare, launch, control, msg };
}
async function assertGone(ids, timeout = 6000) {
  await until(async () => {
    const rows = await census();
    return ids.every(id => !rows.some(row => identity(row) === id));
  }, timeout);
}

// These tests spawn/kill actual Unix processes and inspect OS process tables. No mocked kill/census.
test('default-off and short socket boundaries fail before activation', async () => {
  await assert.rejects(createSupervisor(), /DISABLED/);
  assert.throws(() => socketPath('/' + '界'.repeat(35)), /SOCKET_PATH/);
  assert.equal(socketPath('/' + 'a'.repeat(102)).length, 103);
});

test('partition fingerprint includes every sharing boundary; incomplete identities fail closed', () => {
  for (const key of Object.keys(descriptor)) {
    const altered = { ...descriptor, [key]: 'different' };
    assert.notEqual(partitionFingerprint(altered), PARTITION, key);
    const missing = { ...descriptor }; delete missing[key];
    assert.throws(() => partitionFingerprint(missing), /PARTITION_FIELDS/, key);
  }
  assert.equal(partitionFingerprint(Object.fromEntries(Object.entries(descriptor).reverse())), PARTITION);
});

test('private control rejects paths/commands, unsafe generations, extra/trailing and invalid UTF8 bytes', () => {
  const base = { v: 1, op: 'start', hostId: randomUUID(), hostGeneration: '1', slot: 0,
    runId: randomUUID(), leaseGeneration: '1', partition: PARTITION };
  assert.deepEqual(decodeControl(Buffer.from(JSON.stringify(base)), 2), base);
  for (const altered of [{ ...base, command: ['/bin/sh'] }, { ...base, slot: 2 },
    { ...base, leaseGeneration: '9223372036854775808' }, { ...base, hostGeneration: 1 },
    { ...base, runId: '../escape' }, { ...base, partition: 'tenant' }])
    assert.throws(() => decodeControl(Buffer.from(JSON.stringify(altered)), 2), /PROTOCOL/);
  assert.throws(() => decodeControl(Buffer.alloc(CONTROL_LIMIT + 1), 2), /CONTROL_LIMIT/);
  assert.throws(() => decodeControl(Buffer.from([0xff]), 2), /PROTOCOL/);
});

test('two real process trees: independent SIGKILL, peer survival, physical cleanup and no stale release', async t => {
  const f = await fixture(t);
  const [a, b] = await Promise.all([f.launch(0), f.launch(1)]);
  assert.notEqual(a.result.guardPid, b.result.guardPid);
  for (const run of [a, b]) {
    run.data.send({ id: 'tree', method: 'fixture/tree' });
    run.tree = (await run.data.read(frame => frame.id === 'tree')).result;
  }
  const rows = await census();
  const aPids = [a.result.guardPid, a.ready.pid, a.tree.pid, a.tree.leafPid];
  const aRows = aPids.map(pid => rows.find(row => row.pid === pid));
  assert.ok(aRows.every(Boolean));
  assert.ok(aRows.every(row => row.group === a.result.guardPid));
  assert.ok(rows.filter(row => [b.ready.pid, b.tree.pid, b.tree.leafPid].includes(row.pid))
    .every(row => row.group === b.result.guardPid));
  const stopped = await f.control('stop', a.lease);
  assert.equal(stopped.clean, true, JSON.stringify(stopped));
  assert.equal(stopped.guardExit.signal, 'SIGKILL');
  assert.equal(stopped.physicalOnly, true);
  assert.equal(stopped.settlement, 'JAVA_AUTHORITY_REQUIRED');
  await assertGone(aRows.map(identity));
  await assert.rejects(fs.lstat(a.result.runtimePath), { code: 'ENOENT' });
  await assert.rejects(fs.lstat(a.result.dataPath), { code: 'ENOENT' });
  b.data.send({ id: 'survives', method: 'fixture/echo', params: 'after-peer-kill' });
  assert.deepEqual((await b.data.read(frame => frame.id === 'survives')).result,
    { value: 'after-peer-kill', pid: b.ready.pid });
  assert.equal((await f.control('stop', a.lease)).clean, true); // idempotent receipt
  const newer = await f.launch(0, 2);
  assert.equal((await f.control('stop', a.lease)).clean, true); // receipt, cannot target newer
  newer.data.send({ id: 'new', method: 'fixture/echo', params: 'new generation alive' });
  assert.equal((await newer.data.read(frame => frame.id === 'new')).result.pid, newer.ready.pid);
  assert.equal((await f.control('stop', { ...newer.lease, leaseGeneration: '1' })).code, 'FENCED');
  assert.equal((await f.control('stop', newer.lease)).clean, true);
  assert.equal((await f.control('start', a.lease)).code, 'FENCED');
});

test('cooperative ACP cancel is per run; no control receipts enter ACP and peer continues', async t => {
  const f = await fixture(t);
  const [a, b] = await Promise.all([f.launch(0), f.launch(1)]);
  for (const run of [a, b]) run.data.send({ id: 'work', method: 'session/prompt', params: {
    sessionId: run.lease.runId, prompt: [{ type: 'text', text: 'synthetic bounded stream' }],
    durationMs: run === a ? 5000 : 600,
  } });
  await Promise.all([a, b].map(run => run.data.read(frame => frame.method === 'session/update')));
  const ticks = run => run.data.frames.filter(frame => frame.method === 'session/update').length;
  const peerTicks = ticks(b);
  a.data.send({ method: 'session/cancel', params: { sessionId: a.lease.runId } });
  assert.equal((await a.data.read(frame => frame.method === 'fixture/cancelled')).params.pid, a.ready.pid);
  assert.equal((await a.data.read(frame => frame.id === 'work')).result.stopReason, 'cancelled');
  const cancelledTicks = ticks(a);
  assert.equal((await b.data.read(frame => frame.id === 'work')).result.stopReason, 'end_turn');
  assert.ok(ticks(b) > peerTicks); assert.equal(ticks(a), cancelledTicks);
  b.data.send({ id: 1, method: 'fixture/echo', params: 'unaffected' });
  assert.equal((await b.data.read(frame => frame.id === 1)).result.value, 'unaffected');
  assert.equal(f.host.status().slots[0].active.phase, 'ACTIVE'); // cancellation isn't authoritative settlement
  assert.ok([...a.data.frames, ...b.data.frames].every(frame => frame.jsonrpc === '2.0' && frame.clean === undefined));
  const before = (await census()).filter(row => [a.ready.pid, a.result.guardPid].includes(row.pid)).map(identity);
  assert.equal((await f.control('stop', a.lease)).clean, true);
  await assertGone(before);
});

test('per-run cwd/HOME/state/model grant/tool token/stderr are isolated with immutable parent environment', async t => {
  const parentCwd = process.cwd(), parentHome = process.env.HOME;
  assert.ok(process.env.PATH); // a real parent value which must not leak to the engine
  const f = await fixture(t);
  const [a, b] = await Promise.all([f.launch(0), f.launch(1)]);
  for (const field of ['cwd', 'home', 'tmp', 'state', 'modelGrant', 'toolToken', 'identity'])
    assert.notEqual(a.ready[field], b.ready[field], field);
  for (const run of [a, b]) {
    assert.equal(run.ready.inherited, null);
    run.data.send({ id: 1, method: 'fixture/stderr' });
    await run.data.read(frame => frame.id === 1);
    await until(async () => (await fs.stat(path.join(run.result.runtimePath, 'stderr.log'))).size === 65536);
    const bytes = await fs.readFile(path.join(run.result.runtimePath, 'stderr.log'), 'utf8');
    assert.ok(bytes.startsWith(run.ready.identity));
    assert.ok(!bytes.includes(run === a ? b.ready.identity : a.ready.identity));
  }
  const stopped = await f.control('stop', a.lease);
  assert.equal(stopped.stderrBytes, 65536); assert.equal(stopped.stderrTruncated, true);
  const diagnostic = await fs.readFile(path.join(f.root, stopped.stderrFile));
  assert.equal(diagnostic.length, 65536);
  assert.equal(createHash('sha256').update(diagnostic).digest('hex'), stopped.stderrSha256);
  assert.equal(process.cwd(), parentCwd); assert.equal(process.env.HOME, parentHome);
});

test('admission rejects duplicate run, busy slot, wrong partition/host and never queues work', async t => {
  const f = await fixture(t);
  const a = await f.launch(0);
  const b = await f.prepare(1, 1);
  assert.equal((await f.control('start', { ...b, partition: 'f'.repeat(64) })).code, 'PARTITION');
  assert.equal((await f.control('start', { ...b, runId: a.lease.runId })).code, 'RUN_ACTIVE');
  assert.equal((await f.control('start', { ...a.lease, leaseGeneration: '2', runId: randomUUID() })).code, 'BUSY');
  const wrong = await command(f.host.controlPath, { ...f.msg('stop', a.lease), hostGeneration: '8' });
  assert.equal(wrong.code, 'FENCED');
  assert.equal(f.host.status().tasks, 1);
  assert.equal(f.host.status().slots[1].active, null);
  a.data.send({ id: 1, method: 'fixture/echo', params: 'not cancelled' });
  await a.data.read(frame => frame.id === 1);
});

test('control socket bounds connection count and rejects oversized/coalesced task bytes', async t => {
  const f = await fixture(t);
  const held = [];
  try {
    for (let index = 0; index < 16; index++) {
      const socket = net.createConnection(f.host.controlPath);
      socket.on('error', () => {}); held.push(socket);
      await once(socket, 'connect');
    }
    const overflow = net.createConnection(f.host.controlPath);
    overflow.on('error', () => {});
    await once(overflow, 'close');
  } finally { for (const socket of held) socket.destroy(); }
  await until(() => f.control('status').then(result => result.ok).catch(() => false));
  for (const bytes of [Buffer.alloc(CONTROL_LIMIT + 2, 120),
    Buffer.from(JSON.stringify(f.msg('status')) + '\n{"jsonrpc":"2.0","id":1,"method":"initialize"}\n')]) {
    const socket = net.createConnection(f.host.controlPath);
    let response = '';
    socket.setEncoding('utf8'); socket.on('data', value => { response += value; });
    socket.on('error', () => {});
    const closed = once(socket, 'close').catch(error => {
      if (error.code !== 'ECONNRESET') throw error;
    });
    socket.once('connect', () => socket.write(bytes));
    await closed;
    assert.equal(response, '');
  }
  assert.equal((await f.control('status')).tasks, 0);
});

test('racing starts and stops reserve one generation and produce one cleanup receipt', async t => {
  const f = await fixture(t);
  const lease = await f.prepare(0, 1);
  const [first, second] = await Promise.all([f.control('start', lease), f.control('start', lease)]);
  const success = [first, second].find(result => result.ok);
  assert.ok(success); assert.equal([first, second].filter(result => result.code === 'BUSY').length, 1);
  const data = await client(success.dataPath); await data.read(frame => frame.method === 'fixture/ready');
  const stops = await Promise.all(Array.from({ length: 5 }, () => f.control('stop', lease)));
  assert.ok(stops.every(result => result.clean));
  assert.ok(stops.every(result => JSON.stringify(result) === JSON.stringify(stops[0])));
  assert.equal(f.host.status().tasks, 1);
});

test('stop racing a reserved startup waits for its guard and physically cleans it', async t => {
  let release;
  const gate = new Promise(resolve => { release = resolve; });
  const f = await fixture(t, { buildLaunch: async () => {
    await gate;
    return { command: [process.execPath, ENGINE], env: {} };
  } });
  const lease = await f.prepare(0, 1);
  const starting = f.control('start', lease);
  await until(() => f.host.status().slots[0].active?.phase === 'STARTING');
  const stopping = f.control('stop', lease);
  release();
  const [started, stopped] = await Promise.all([starting, stopping]);
  assert.equal(started.ok, true);
  assert.equal(stopped.clean, true);
  assert.equal(stopped.guardExit.signal, 'SIGKILL');
  assert.equal(f.host.status().slots[0].active, null);
  await assert.rejects(fs.lstat(started.runtimePath), { code: 'ENOENT' });
});

test('disconnect and invalid/oversized ACP output kill only their own actual tree', async t => {
  const f = await fixture(t);
  const b = await f.launch(1);
  for (const [generation, method] of [[1, null], [2, 'fixture/bad'], [3, 'fixture/flood'],
    [4, 'privateControl'], [5, 'oversizedInput']]) {
    const a = await f.launch(0, generation);
    if (method === 'privateControl') a.data.socket.write(JSON.stringify(f.msg('stop', b.lease)) + '\n');
    else if (method === 'oversizedInput') a.data.socket.write('x'.repeat(FRAME_LIMIT + 1));
    else if (method) a.data.send({ id: 1, method }); else a.data.socket.destroy();
    await until(() => f.host.status().slots[0].last?.leaseGeneration === String(generation));
    assert.equal(f.host.status().slots[0].last.clean, true);
    b.data.send({ id: generation, method: 'fixture/echo', params: generation });
    assert.equal((await b.data.read(frame => frame.id === generation)).result.value, generation);
  }
});

test('per-run transport permits one attachment and cannot replace an active ACP peer', async t => {
  const f = await fixture(t);
  const a = await f.launch(0);
  const intruder = net.createConnection(a.result.dataPath);
  intruder.on('error', () => {});
  await once(intruder, 'close');
  a.data.send({ id: 1, method: 'fixture/echo', params: 'original peer still owns transport' });
  assert.equal((await a.data.read(frame => frame.id === 1)).result.pid, a.ready.pid);
});

test('unattached runs expire with real cleanup; slot generation remains fenced', async t => {
  const f = await fixture(t, { attachTimeoutMs: 1000 });
  const lease = await f.prepare(0, 1);
  const started = await f.control('start', lease);
  assert.equal(started.ok, true);
  await until(() => f.host.status().slots[0].last);
  const receipt = f.host.status().slots[0].last;
  assert.equal(receipt.clean, true); assert.equal(receipt.reason, 'ATTACH_TIMEOUT');
  assert.equal(receipt.guardExit.signal, 'SIGKILL');
  await assert.rejects(fs.lstat(started.runtimePath), { code: 'ENOENT' });
  assert.equal((await f.control('start', lease)).code, 'FENCED');
});

test('closing the real private guard IPC self-kills its actual group on lost supervisor authority', async t => {
  const f = await fixture(t);
  await f.prepare(0, 1);
  const task = path.join(f.root, 'tasks', '0', '1');
  const guard = fork(fileURLToPath(new URL('./group-guard.mjs', import.meta.url)), [],
    { detached: true, cwd: task, env: {}, execArgv: [], stdio: ['pipe', 'pipe', 'pipe', 'ipc'] });
  guard.stdout.resume(); guard.stderr.resume(); guard.stdin.on('error', () => {});
  t.after(() => { if (guard.connected) guard.disconnect(); });
  const ready = once(guard, 'message');
  guard.send({ op: 'launch', command: [process.execPath, ENGINE], cwd: path.join(task, 'workspace'),
    env: { SA_POOL_CHANNELS: path.join(task, 'channels') } });
  const [event] = await ready;
  assert.equal(event.type, 'ready');
  const rows = (await census()).filter(row => [guard.pid, event.enginePid].includes(row.pid));
  assert.equal(rows.length, 2); assert.ok(rows.every(row => row.group === guard.pid));
  const exited = once(guard, 'exit'); guard.disconnect();
  assert.equal((await exited)[1], 'SIGKILL');
  await assertGone(rows.map(identity));
});

test('real guard orders EOF after the complete final ACP frame while retaining its live kill anchor', async t => {
  const root = await fs.mkdtemp(path.join(process.env.TMPDIR ?? '/tmp', 'ep-guard-'));
  await fs.writeFile(path.join(root, 'identity.json'), JSON.stringify({ identity: 'guard', modelGrant: 'synthetic', toolToken: 'synthetic' }));
  const guard = fork(fileURLToPath(new URL('./group-guard.mjs', import.meta.url)), [],
    { detached: true, cwd: root, env: {}, execArgv: [], stdio: ['pipe', 'pipe', 'pipe', 'ipc'] });
  const chunks = [];
  guard.stdout.on('data', bytes => chunks.push(bytes)); guard.stderr.resume();
  guard.stdin.on('error', () => {});
  t.after(async () => {
    const exited = guard.exitCode !== null || guard.signalCode !== null ? Promise.resolve() : once(guard, 'exit');
    if (guard.connected) guard.disconnect();
    await exited; await fs.rm(root, { recursive: true });
  });
  const ready = once(guard, 'message');
  guard.send({ op: 'launch', command: [process.execPath, ENGINE], cwd: root, env: { SA_POOL_CHANNELS: root } });
  assert.equal((await ready)[0].type, 'ready');
  const eof = once(guard.stdout, 'end');
  guard.stdin.write(JSON.stringify({ jsonrpc: '2.0', id: 101, method: 'fixture/finalExit' }) + '\n');
  await eof;
  const frames = Buffer.concat(chunks).toString('utf8').trim().split('\n').map(line => JSON.parse(line));
  assert.equal(frames.find(frame => frame.id === 101).result.final, 'z'.repeat(512 * 1024));
  assert.equal(guard.exitCode, null); assert.equal(guard.signalCode, null);
  const exited = once(guard, 'exit'); guard.send({ op: 'kill' });
  assert.equal((await exited)[1], 'SIGKILL');
});

test('normal engine exit physically reaps descendants before clean receipt', async t => {
  const f = await fixture(t);
  const a = await f.launch(0);
  a.data.send({ id: 1, method: 'fixture/tree' });
  const tree = (await a.data.read(frame => frame.id === 1)).result;
  const ids = (await census()).filter(row => [a.ready.pid, a.result.guardPid, tree.pid, tree.leafPid].includes(row.pid)).map(identity);
  a.data.send({ id: 2, method: 'fixture/exit' });
  await until(() => f.host.status().slots[0].last);
  assert.equal(f.host.status().slots[0].last.clean, true);
  await assertGone(ids);
});

test('natural exit delivers the full final ACP frame before physical cleanup', async t => {
  const f = await fixture(t);
  const a = await f.launch(0);
  a.data.send({ id: 77, method: 'fixture/finalExit' });
  const response = await a.data.read(frame => frame.id === 77);
  assert.equal(response.result.final.length, 512 * 1024);
  assert.equal(response.result.final, 'z'.repeat(512 * 1024));
  await until(() => f.host.status().slots[0].last);
  assert.equal(f.host.status().slots[0].last.clean, true);
  assert.deepEqual(f.host.status().slots[0].last.engineExit, { code: 0, signal: null });
});

test('drain on explicit request, age, task count and idle never kills healthy peers', async t => {
  const f = await fixture(t, { maxTasks: 1 });
  const a = await f.launch(0);
  await until(() => f.host.status().state === 'DRAINING');
  const b = await f.prepare(1, 1);
  assert.equal((await f.control('start', b)).code, 'DRAINING');
  assert.equal((await f.control('drain')).state, 'DRAINING');
  await assert.rejects(f.host.close(), /ACTIVE_RUNS/);
  a.data.send({ id: 1, method: 'fixture/echo', params: 'draining healthy' });
  assert.equal((await a.data.read(frame => frame.id === 1)).result.value, 'draining healthy');
  a.data.send({ id: 2, method: 'fixture/finalExit' });
  await a.data.read(frame => frame.id === 2);
  await until(() => f.host.status().slots[0].last);
  assert.equal(f.host.status().slots[0].last.engineExit.code, 0);
  const idle = await fixture(t, { idleMs: 50 });
  await until(() => idle.host.status().state === 'DRAINING');
  const aged = await fixture(t, { maxAgeMs: 500 });
  const oldRun = await aged.launch(0);
  await until(() => aged.host.status().state === 'DRAINING');
  oldRun.data.send({ id: 1, method: 'fixture/echo', params: 'old healthy host' });
  assert.equal((await oldRun.data.read(frame => frame.id === 1)).result.value, 'old healthy host');
});

test('root symlinks and restart refuse admission without reconciliation; no blind replay', async t => {
  const f = await fixture(t);
  const options = { enabled: true, root: f.root, hostId: f.hostId, hostGeneration: '8', partition: PARTITION,
    dedicatedNamespace: false, buildLaunch: () => ({ command: [process.execPath, ENGINE] }) };
  await assert.rejects(createSupervisor(options), /UNKNOWN_RECOVERY_REQUIRED/);
  const lease = await f.prepare(0, 1);
  const target = path.join(f.root, 'tasks', '0', '1', 'workspace');
  await fs.rmdir(target); await fs.symlink('/private/tmp', target);
  assert.equal((await f.control('start', lease)).code, 'STARTUP_FAILED');
  assert.equal(f.host.status().tasks, 1);
  assert.equal(f.host.status().slots[0].highestGeneration, '1');
});

test('actual escaped child quarantines host, preserves unknown evidence and drains peer naturally', async t => {
  const f = await fixture(t);
  const [a, b] = await Promise.all([f.launch(0), f.launch(1)]);
  a.data.send({ id: 1, method: 'fixture/escape' });
  const escapedPid = (await a.data.read(frame => frame.id === 1)).result.pid;
  const escaped = await until(async () => (await census()).find(row => row.pid === escapedPid));
  assert.notEqual(escaped.group, a.result.guardPid);
  await until(() => f.host.status().state === 'QUARANTINED');
  const stopped = await f.control('stop', a.lease);
  assert.equal(stopped.clean, false); assert.equal(stopped.reason, 'CLEANUP_UNPROVED');
  assert.ok((await fs.stat(a.result.runtimePath)).isDirectory());
  assert.ok((await census()).some(row => identity(row) === identity(escaped)));
  b.data.send({ id: 2, method: 'fixture/echo', params: 'peer drains naturally' });
  assert.equal((await b.data.read(frame => frame.id === 2)).result.value, 'peer drains naturally');
  assert.equal((await f.control('start', await f.prepare(1, 2))).code, 'DRAINING');
  const peerIds = (await census()).filter(row => [b.ready.pid, b.result.guardPid].includes(row.pid)).map(identity);
  b.data.send({ id: 3, method: 'fixture/finalExit' });
  await b.data.read(frame => frame.id === 3);
  await until(() => f.host.status().slots[1].last);
  assert.equal(f.host.status().slots[1].last.clean, true);
  assert.equal(f.host.status().slots[1].last.engineExit.code, 0);
  await assertGone(peerIds);
  // Never kill an escaped PID during test cleanup; fixture has a bounded natural lifetime.
  await assertGone([identity(escaped)], 15000);
});

test('lost real group leader yields UNKNOWN, never a saved-PID kill or false cleanup', async t => {
  const f = await fixture(t);
  const [a, b] = await Promise.all([f.launch(0), f.launch(1)]);
  const engine = (await census()).find(row => row.pid === a.ready.pid);
  a.data.send({ id: 1, method: 'fixture/loseGuard' });
  await until(() => f.host.status().state === 'QUARANTINED');
  assert.ok((await census()).some(row => identity(row) === identity(engine)),
    'engine must survive a lost guard until its own bounded exit; no fallback group/PID kill');
  await until(() => f.host.status().slots[0].last);
  assert.equal(f.host.status().slots[0].last.clean, false);
  assert.equal(f.host.status().state, 'QUARANTINED');
  b.data.send({ id: 2, method: 'fixture/echo', params: 'still alive' });
  assert.equal((await b.data.read(frame => frame.id === 2)).result.value, 'still alive');
  await assertGone([identity(engine)]);
});

test('ACP framing handles fragmentation, coalescing, frame cap, truncated and invalid input', async () => {
  const good = new AcpFrames(); const output = [];
  good.on('data', bytes => output.push(bytes));
  good.write('{"jsonrpc":"2.0",'); good.write('"id":1}\n{"jsonrpc":"2.0","id":2}\n'); good.end();
  await once(good, 'end');
  assert.equal(Buffer.concat(output).toString(), '{"jsonrpc":"2.0","id":1}\n{"jsonrpc":"2.0","id":2}\n');
  for (const value of [Buffer.alloc(FRAME_LIMIT + 1, 120), Buffer.from('{"jsonrpc":"2.0"}'),
    Buffer.from('{"op":"stop"}\n'), Buffer.from([0xff, 10])]) {
    const stream = new AcpFrames(); stream.resume();
    const error = once(stream, 'error'); stream.end(value);
    assert.ok((await error)[0] instanceof Error);
  }
});
