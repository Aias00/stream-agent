// Origin-owned Linux image fixture. No external network/provider or business work.
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import net from 'node:net';
import http from 'node:http';
import path from 'node:path';
import { randomUUID, createHash } from 'node:crypto';
import { fileURLToPath } from 'node:url';
import { createSupervisor } from '../supervisor.mjs';
import { census, identity } from '../census.mjs';
const sleep = ms => new Promise(r => setTimeout(r, ms));
const sha = b => createHash('sha256').update(b).digest('hex');
const receipt = { schema: 1, layer: 'native-linux-pi-acp', platform: process.platform,
  started: Date.now(), fixturePid: process.pid, cases: [], commands: [], errors: [] };
const root = '/tmp/ep', servers = [], sockets = new Set();
let host;
async function until(fn, timeout = 30000) {
  const end = Date.now() + timeout;
  do { const result = await fn(); if (result) return result; await sleep(25); } while (Date.now() < end);
  throw new Error('observable fixture deadline');
}
async function listen(server, address) {
  servers.push(server); server.on('connection', s => { sockets.add(s); s.on('close', () => sockets.delete(s)); });
  await new Promise((resolve, reject) => { server.once('error', reject); server.listen(address, resolve); });
}
async function rows() {
  const found = await census();
  return Promise.all(found.map(async r => ({ ...r,
    argv: (await fs.readFile(`/proc/${r.pid}/cmdline`).catch(() => Buffer.alloc(0))).toString().split('\0').filter(Boolean),
    exe: await fs.readlink(`/proc/${r.pid}/exe`).catch(() => null), cwd: await fs.readlink(`/proc/${r.pid}/cwd`).catch(() => null),
    env: Object.fromEntries((await fs.readFile(`/proc/${r.pid}/environ`).catch(() => Buffer.alloc(0))).toString().split('\0')
      .filter(v => /^(HOME|TMPDIR|XDG_CONFIG_HOME|XDG_STATE_HOME|OPENAI_API_KEY|STREAMAGENT_MODEL)=/.test(v))
      .map(v => [v.slice(0, v.indexOf('=')), v.slice(v.indexOf('=') + 1)])) })));
}
async function control(op, lease = {}) {
  const command = { v: 1, op, hostId: host.status().hostId, hostGeneration: '1', ...lease };
  const socket = net.createConnection(host.controlPath);
  let value = '';
  const result = await new Promise((resolve, reject) => {
    socket.on('error', reject); socket.setTimeout(10000, () => socket.destroy(new Error('control deadline')));
    socket.on('data', b => { value += b; assert.ok(value.length <= 32768); });
    socket.once('connect', () => socket.write(JSON.stringify(command) + '\n'));
    socket.once('end', () => { try { resolve(JSON.parse(value)); } catch (e) { reject(e); } });
  }).finally(() => socket.destroy());
  receipt.commands.push({ command, response: result, at: Date.now() }); return result;
}
function peer(address) {
  const socket = net.createConnection(address), frames = [];
  let buffer = ''; socket.setEncoding('utf8'); socket.on('error', () => {});
  socket.on('data', chunk => {
    buffer += chunk; assert.ok(buffer.length <= 2 * 1024 * 1024);
    while (buffer.includes('\n')) {
      const i = buffer.indexOf('\n'); const frame = JSON.parse(buffer.slice(0, i)); buffer = buffer.slice(i + 1);
      assert.equal(frame.jsonrpc, '2.0'); assert.equal(frame.method, 'streamagent/acp-bridge');
      assert.equal(frame.clean, undefined); frames.push({ at: Date.now(), ...frame.params });
    }
  });
  sockets.add(socket); socket.once('close', () => sockets.delete(socket));
  return { socket, frames, send: params => socket.write(JSON.stringify({ jsonrpc: '2.0', method: 'streamagent/acp-bridge', params }) + '\n') };
}
async function prepare(slot, generation, kind = 'plain') {
  const lease = { slot, leaseGeneration: String(generation), runId: randomUUID(), partition: 'a'.repeat(64) };
  const task = path.join(root, 'tasks', String(slot), String(generation));
  for (const dir of ['tasks', `tasks/${slot}`, `tasks/${slot}/${generation}`, `tasks/${slot}/${generation}/workspace`, `tasks/${slot}/${generation}/channels`])
    await fs.mkdir(path.join(root, dir), { mode: 0o700 }).catch(e => { if (e.code !== 'EEXIST') throw e; });
  const channel = path.join(task, 'channels'), token = 'synthetic-' + randomUUID(), model = 'owned-' + lease.runId;
  const row = { lease, kind, token, model, requests: [], tools: [], frames: [], before: [], after: [] };
  receipt.cases.push(row);
  const modelServer = http.createServer(async (req, res) => {
    const q = { at: Date.now(), method: req.method, url: req.url, auth: req.headers.authorization, bytes: 0 };
    row.requests.push(q); res.once('close', () => { q.end = Date.now(); q.finished = res.writableFinished; });
    try {
      assert.ok(row.requests.length <= 6);
      const parts = []; for await (const part of req) { q.bytes += part.length; assert.ok(q.bytes <= 200000); parts.push(part); }
      q.body = Buffer.concat(parts).toString(); q.sha256 = sha(q.body); const payload = JSON.parse(q.body);
      assert.equal(q.auth, 'Bearer ' + token); assert.equal(payload.model, model);
      assert.equal(req.url, '/v1/chat/completions'); assert.equal(req.method, 'POST');
      assert.equal(payload.stream, true);
      if (kind === 'error') { q.status = 400; res.writeHead(400, { 'content-type': 'application/json' }); res.end(JSON.stringify({ error: { message: 'owned synthetic model rejection' } })); return; }
      q.status = 200; res.writeHead(200, { 'content-type': 'text/event-stream' }); res.flushHeaders();
      // Both streams must be active before the independent kill. Survivor keeps streaming afterwards.
      if (kind === 'plain') {
        await until(() => receipt.cases.filter(c => c.kind === 'plain' && c.requests.length).length === 2);
        await sleep(slot === 0 ? 12000 : 4000);
      }
      const tool = kind === 'tool' && row.requests.length === 1;
      const choices = tool ? [
        { delta: { role: 'assistant', tool_calls: [{ index: 0, id: 'owned-call', type: 'function', function: { name: 'mcp__streamagent__resource_read', arguments: '{"ref":"owned"}' } }] }, finish_reason: null },
        { delta: {}, finish_reason: 'tool_calls' },
      ] : [{ delta: { role: 'assistant', content: 'OWNED_RESULT:' + lease.runId }, finish_reason: null }, { delta: {}, finish_reason: 'stop' }];
      for (const c of choices) if (!res.destroyed) res.write('data: ' + JSON.stringify({ id: 'owned', object: 'chat.completion.chunk', created: 1, model, choices: [{ index: 0, ...c }], ...(c.finish_reason ? { usage: { prompt_tokens: 3, completion_tokens: 2, total_tokens: 5 } } : {}) }) + '\n\n');
      res.end('data: [DONE]\n\n');
    } catch (e) { q.error = String(e); if (!res.headersSent) res.writeHead(400); res.end(); }
  });
  await listen(modelServer, path.join(channel, 'model.sock'));
  const toolsToken = 'synthetic-tools-' + randomUUID();
  if (kind === 'tool') {
    const toolServer = http.createServer(async (req, res) => {
      if (req.method !== 'POST') { res.writeHead(405).end(); return; }
      let body = ''; for await (const b of req) { body += b; assert.ok(body.length < 65536); }
      const q = JSON.parse(body); row.tools.push({ at: Date.now(), method: q.method, auth: req.headers.authorization, params: q.params });
      if (req.headers.authorization !== 'Bearer ' + toolsToken) { res.writeHead(403).end(); return; }
      if (q.id === undefined) { res.writeHead(202).end(); return; }
      let result;
      if (q.method === 'initialize') result = { protocolVersion: '2025-03-26', capabilities: { tools: {} }, serverInfo: { name: 'owned-fixture', version: '1' } };
      else if (q.method === 'tools/list') result = { tools: [{ name: 'resource_read', description: 'Owned synthetic resource', inputSchema: { type: 'object', properties: { ref: { type: 'string' } }, required: ['ref'] } }] };
      else if (q.method === 'tools/call') { assert.equal(q.params.name, 'resource_read'); result = { content: [{ type: 'text', text: 'OWNED_TOOL:' + lease.runId }] }; }
      else { res.writeHead(400).end(); return; }
      res.writeHead(200, { 'content-type': 'application/json' }).end(JSON.stringify({ jsonrpc: '2.0', id: q.id, result }));
    });
    await listen(toolServer, path.join(channel, 'mcp.sock'));
  }
  await fs.writeFile(path.join(channel, 'manifest.json'), JSON.stringify({ model: { name: model, token, basePath: '/v1' },
    ...(kind === 'tool' ? { tools: { names: ['resource_read'], token: toolsToken } } : {}) }), { mode: 0o600 });
  const started = await control('start', lease); assert.equal(started.ok, true);
  const data = peer(started.dataPath); row.frames = data.frames; row.started = started;
  await new Promise((resolve, reject) => { data.socket.once('connect', resolve); data.socket.once('error', reject); });
  data.send({ type: 'start', requestId: lease.runId, agent: 'pi', cwd: path.join(task, 'workspace'), prompt: 'Return the owned synthetic result.' + (kind === 'tool' ? ' First read the granted owned resource.' : ''), model,
    allowedTools: kind === 'tool' ? ['resource_read'] : [], timeoutMs: 25000 });
  return { row, data, lease, started };
}
async function stop(run) {
  run.row.before = await rows();
  run.row.physical = await control('stop', run.lease);
  assert.equal(run.row.physical.clean, true); assert.equal(run.row.physical.physicalOnly, true);
  assert.equal(run.row.physical.guardExit.signal, 'SIGKILL');
  run.row.after = await rows();
  const observed = new Set(run.row.physical.observed);
  assert.ok(!run.row.after.some(r => observed.has(identity(r)) || r.group === run.started.guardPid));
  assert.ok(run.row.physical.observed.length >= 2);
  await assert.rejects(fs.stat(run.started.runtimePath), { code: 'ENOENT' });
  const stderr = await fs.readFile(path.join(root, run.row.physical.stderrFile));
  run.row.stderrBase64 = stderr.toString('base64');
  run.row.stderrSha256 = sha(stderr); run.row.stderrBytes = stderr.length;
  assert.equal(run.row.stderrSha256, run.row.physical.stderrSha256);
  assert.equal(stderr.length, run.row.physical.stderrBytes);
  return run.row.physical;
}
try {
  assert.equal(process.platform, 'linux'); assert.equal(process.getuid(), 995);
  const config = JSON.parse(await fs.readFile('/fixture-config.json', 'utf8'));
  const pkg = await fs.readFile(config.piPackage); const metadata = JSON.parse(pkg);
  assert.equal(metadata.name, '@earendil-works/pi-coding-agent'); assert.equal(metadata.version, '1.5.2');
  receipt.pi = { package: config.piPackage, sha256: sha(pkg), name: metadata.name, version: metadata.version };
  // A missing existing dependency is a retained missing step, never an install/rebuild trigger.
  const runtime = await fs.readFile(config.runtimeModule);
  receipt.runtime = { path: config.runtimeModule, sha256: sha(runtime) };
  receipt.cgroupBefore = {};
  for (const name of ['memory.max', 'memory.events', 'cpu.max', 'pids.max']) receipt.cgroupBefore[name] = await fs.readFile('/sys/fs/cgroup/' + name, 'utf8');
  await fs.mkdir(root, { mode: 0o700 });
  const worker = fileURLToPath(new URL('../acp-worker.mjs', import.meta.url));
  host = await createSupervisor({ enabled: true, root, hostId: randomUUID(), hostGeneration: '1', partition: 'a'.repeat(64), dedicatedNamespace: true,
    attachTimeoutMs: 10000, cleanupTimeoutMs: 5000,
    buildLaunch: () => ({ command: [process.execPath, worker], env: { PATH: '/usr/local/bin:/usr/bin:/bin', SA_POOL_BRIDGE: config.bridgeScript,
      ACPX_RUNTIME_MODULE: config.runtimeModule, PI_OFFLINE: '1', NO_UPDATE_NOTIFIER: '1', DISABLE_TELEMETRY: '1' } }) });
  receipt.baseline = await rows();
  const [a, b] = await Promise.all([prepare(0, 1), prepare(1, 1)]);
  await until(() => a.row.requests.length && b.row.requests.length);
  receipt.concurrentCensus = await rows();
  const piRows = receipt.concurrentCensus.filter(r => r.exe === process.execPath && r.argv.length === 1 && r.argv[0] === 'pi' && [a,b].some(x => r.cwd === path.join(root,'tasks',String(x.lease.slot),'1','workspace') && r.env.OPENAI_API_KEY === x.row.token && r.group === x.started.guardPid) && receipt.concurrentCensus.some(p => p.pid === r.ppid && p.group === r.group && p.argv.includes('/usr/local/bin/pi-acp')));
  assert.ok(piRows.some(r => r.group === a.started.guardPid)); assert.ok(piRows.some(r => r.group === b.started.guardPid));
  assert.notEqual(a.started.guardPid, b.started.guardPid);
  receipt.killedAt = Date.now(); await stop(a);
  const completed = await until(() => b.data.frames.find(f => f.type === 'settled'));
  assert.equal(completed.turnResult.status, 'completed'); assert.equal(completed.turnResult.stopReason, 'end_turn');
  assert.equal(completed.assistantText, 'OWNED_RESULT:' + b.lease.runId); assert.ok(completed.at > receipt.killedAt);
  assert.ok(!a.data.frames.some(f => f.assistantText?.includes(b.lease.runId)));
  receipt.wrongPartition = await control('start', { ...a.lease, leaseGeneration: '2', partition: 'b'.repeat(64) });
  assert.equal(receipt.wrongPartition.code, 'PARTITION');
  await stop(b);
  const tool = await prepare(0, 2, 'tool');
  const toolDone = await until(() => tool.data.frames.find(f => f.type === 'settled'));
  assert.equal(toolDone.turnResult.status, 'completed'); assert.equal(toolDone.assistantText, 'OWNED_RESULT:' + tool.lease.runId);
  assert.equal(tool.row.tools.filter(q => q.method === 'tools/call').length, 1);
  const beforeStale = await rows(); receipt.stale = await control('stop', a.lease);
  assert.equal(receipt.stale.clean, true); assert.equal(receipt.stale.runId, a.lease.runId);
  assert.ok((await rows()).some(r => r.pid === tool.started.guardPid && r.birth === beforeStale.find(p => p.pid === r.pid)?.birth));
  await stop(tool);
  const error = await prepare(0, 3, 'error');
  const errorDone = await until(() => error.data.frames.find(f => f.type === 'settled'));
  assert.notEqual(errorDone.turnResult.status, 'completed'); await stop(error);
  receipt.finalStatus = host.status(); assert.equal(receipt.finalStatus.censusScope, 'LINUX_PID_NAMESPACE');
  assert.ok(receipt.finalStatus.slots.every(s => !s.active)); assert.equal(receipt.finalStatus.state, 'OPEN');
  await host.close(); receipt.finalCensus = await rows();
  assert.ok(receipt.finalCensus.every(r => [1, process.pid].includes(r.pid)));
} catch (e) { receipt.errors.push(String(e.stack ?? e)); process.exitCode = 1; }
finally {
  // Kill only through live owned guards. Never signal a saved or escaped PID.
  if (host) {
    for (const slot of host.status().slots) if (slot.active && slot.active.phase !== 'UNKNOWN')
      await control('stop', { slot: slot.slot, runId: slot.active.runId, leaseGeneration: slot.active.leaseGeneration, partition: 'a'.repeat(64) }).catch(e => receipt.errors.push('cleanup: ' + e));
    await host.close().catch(e => receipt.errors.push('close: ' + e));
  }
  for (const socket of sockets) socket.destroy();
  for (const server of servers) { server.closeAllConnections?.(); await new Promise(r => server.close(r)); }
  receipt.finalObservedStatus = host?.status() ?? null;
  receipt.failureCensus = await rows().catch(e => ({ error: String(e) }));
  for (const c of receipt.cases) {
    if (c.stderrBase64 !== undefined) continue;
    const slot = host?.status().slots[c.lease.slot];
    const file = slot?.last?.runId === c.lease.runId ? path.join(root, slot.last.stderrFile) : path.join(root, `r-${c.lease.slot}-${c.lease.leaseGeneration}`, 'stderr.log');
    const raw = await fs.readFile(file).catch(() => null);
    if (raw) c.failedDiagnostic = { base64: raw.subarray(0, 65536).toString('base64'), sha256: sha(raw.subarray(0, 65536)) };
    c.finalPhysicalReceipt = slot?.last?.runId === c.lease.runId ? slot.last : null;
  }
  receipt.cgroupAfter = {};
  for (const name of ['memory.max', 'memory.events', 'cpu.max', 'pids.max']) receipt.cgroupAfter[name] = await fs.readFile('/sys/fs/cgroup/' + name, 'utf8').catch(e => String(e));
  receipt.ended = Date.now();
  // Even failed native attempts retain their raw frames, provider requests and process evidence.
  console.log(JSON.stringify(receipt));
  if (receipt.errors.length) process.exitCode = 1;
}
