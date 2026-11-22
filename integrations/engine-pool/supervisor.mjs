// Engine-neutral, default-off process host. Business leases, quotas, retries and
// four-layer settlement remain Java/DurableStore authority. No Docker API here.
import fs from 'node:fs/promises';
import net from 'node:net';
import path from 'node:path';
import { fork } from 'node:child_process';
import { randomBytes, createHash } from 'node:crypto';
import { fileURLToPath } from 'node:url';
import { census, descendants, identity } from './census.mjs';
import { AcpFrames, CONTROL_LIMIT, CONTROL_RESPONSE_LIMIT, decodeControl, fail, isId, isGeneration, socketPath } from './protocol.mjs';

const GUARD = fileURLToPath(new URL('./group-guard.mjs', import.meta.url));
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
async function within(promise, milliseconds) {
  let timer;
  try {
    return await Promise.race([promise, new Promise((resolve, reject) => {
      timer = setTimeout(() => reject(new Error('CLEANUP_TIMEOUT')), milliseconds);
    })]);
  } finally { clearTimeout(timer); }
}
const publicCodes = new Set(['PROTOCOL', 'CONTROL_LIMIT', 'FENCED', 'BUSY', 'DRAINING', 'PARTITION',
  'RUN_ACTIVE', 'PATH_BOUNDARY', 'UNKNOWN', 'STARTUP_FAILED']);
async function privateDirectory(directory) {
  const stat = await fs.lstat(directory);
  if (!stat.isDirectory() || stat.isSymbolicLink() || stat.uid !== process.getuid()
    || (stat.mode & 0o777) !== 0o700 || await fs.realpath(directory) !== directory) fail('PATH_BOUNDARY');
}
async function listen(server, address) {
  await new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(address, () => { server.off('error', reject); resolve(); });
  });
  await fs.chmod(address, 0o600);
}
async function closeServer(server) {
  if (server?.listening) await new Promise(resolve => server.close(resolve));
}

export async function createSupervisor({ enabled = false, root, hostId, hostGeneration, partition,
  buildLaunch, maxSlots = 2, dedicatedNamespace = true, idleMs = 300000, maxAgeMs = 3600000,
  maxTasks = 100, attachTimeoutMs = 5000, cleanupTimeoutMs = 3000, censusIntervalMs = 50 } = {}) {
  if (!enabled) fail('DISABLED');
  if (!isId(hostId) || !isGeneration(hostGeneration) || !/^[a-f0-9]{64}$/.test(partition ?? '')
    || ![1, 2].includes(maxSlots) || typeof buildLaunch !== 'function'
    || ![idleMs, maxAgeMs, maxTasks, attachTimeoutMs, cleanupTimeoutMs, censusIntervalMs]
      .every(value => Number.isSafeInteger(value) && value > 0)) fail('CONFIG');
  if (dedicatedNamespace && process.platform !== 'linux') fail('LINUX_NAMESPACE_REQUIRED');
  await privateDirectory(root);
  const controlPath = socketPath(path.join(root, 'control.sock'));
  // Check the longest generated transport before writing state or starting anything.
  socketPath(path.join(root, 'd-1-' + '0'.repeat(24) + '.sock'));
  socketPath(path.join(root, 'tasks', '1', '9223372036854775807', 'channels', 'model.sock'));
  const initialRows = await census();
  if (dedicatedNamespace && initialRows.some(row => ![1, process.pid].includes(row.pid))) fail('UNPROVED_NAMESPACE');
  const marker = await fs.open(path.join(root, 'host.json'), 'wx', 0o600).catch(error => {
    if (error.code === 'EEXIST') fail('UNKNOWN_RECOVERY_REQUIRED');
    throw error;
  });
  try { await marker.writeFile(JSON.stringify({ v: 1, hostId, hostGeneration, partition, status: 'UNKNOWN_UNTIL_RECONCILED' })); }
  finally { await marker.close(); }

  const slots = Array.from({ length: maxSlots }, () => ({ highest: 0n, active: null, last: null }));
  const connections = new Set();
  let controlInflight = 0;
  let state = 'OPEN', quarantineReason = null, closed = false, monitoring = false;
  let censusEpoch = 0;
  let tasks = 0, lastActivity = performance.now();
  const created = performance.now();
  let persistChain = Promise.resolve();
  function quarantine(reason) { state = 'QUARANTINED'; quarantineReason ??= reason; }
  function snapshot() {
    return { v: 1, hostId, hostGeneration, state, quarantineReason, partition, tasks,
      censusScope: dedicatedNamespace ? 'LINUX_PID_NAMESPACE' : 'LOCAL_SYNTHETIC_ONLY',
      slots: slots.map((slot, index) => ({ slot: index, highestGeneration: String(slot.highest),
        active: slot.active ? { runId: slot.active.runId, leaseGeneration: slot.active.leaseGeneration,
          phase: slot.active.phase, guardPid: slot.active.guard?.pid ?? null } : null, last: structuredClone(slot.last) })) };
  }
  function persist() {
    const content = JSON.stringify(snapshot());
    const next = persistChain.then(async () => {
      const file = path.join(root, 'state.new');
      await fs.writeFile(file, content, { mode: 0o600 });
      await fs.rename(file, path.join(root, 'state.json'));
    });
    persistChain = next.catch(() => { quarantine('STATE_WRITE'); });
    return next;
  }
  function account(rows) {
    const allowed = new Set([1, process.pid]);
    for (const slot of slots) {
      const run = slot.active;
      if (!run?.guard?.pid) continue;
      const group = run.guard.pid;
      const members = descendants(rows, [group]);
      for (const row of rows) if (row.group === group || members.some(member => member.pid === row.pid)) {
        allowed.add(row.pid);
        const old = run.observed.get(row.pid);
        if (old && old !== identity(row)) { run.unproved = true; quarantine('IDENTITY_CHANGED'); }
        if (run.observed.has(row.pid) || run.observed.size < 128) run.observed.set(row.pid, identity(row));
        else { run.unproved = true; quarantine('CENSUS_CAPACITY'); }
        if (row.group !== group) { run.unproved = true; quarantine('ESCAPED_CHILD'); }
      }
      for (const [pid, id] of run.observed) {
        const row = rows.find(item => item.pid === pid);
        if (row && identity(row) === id) {
          allowed.add(pid);
          if (row.group !== group) { run.unproved = true; quarantine('ESCAPED_CHILD'); }
        } else if (row) { run.unproved = true; quarantine('IDENTITY_CHANGED'); }
      }
    }
    // Production requires a dedicated PID namespace; a daemonized, reparented child
    // cannot hide by leaving the group before the first lineage sample.
    if (dedicatedNamespace && rows.some(row => !allowed.has(row.pid))) {
      quarantine('UNEXPLAINED_PROCESS');
      for (const slot of slots) if (slot.active) slot.active.unproved = true;
    }
  }
  async function inspect() {
    const epoch = censusEpoch;
    const rows = await census();
    // /proc/ps sampling is asynchronous. A sample from the previous slot
    // incarnation cannot classify that old incarnation as a new unexplained peer.
    const stable = epoch === censusEpoch;
    if (stable) account(rows);
    return { rows, stable };
  }
  async function receipt(run, clean, reason) {
    clean = clean && !run.unproved;
    if (!clean) reason = 'CLEANUP_UNPROVED';
    const slot = slots[run.slot];
    const result = { v: 1, hostId, hostGeneration, slot: run.slot, leaseGeneration: run.leaseGeneration,
      runId: run.runId, partition, clean, physicalOnly: true, settlement: 'JAVA_AUTHORITY_REQUIRED',
      reason, guardPid: run.guard?.pid ?? null, guardExit: run.guardExit ?? null, engineExit: run.engineExit ?? null,
      observed: [...run.observed.values()], stderrBytes: run.stderrBytes,
      stderrTruncated: run.stderrTruncated, stderrSha256: run.stderrHash.digest('hex'),
      stderrFile: `stderr-${run.slot}.log` };
    await fs.writeFile(path.join(root, `receipt-${run.slot}.new`), JSON.stringify(result), { mode: 0o600 });
    await fs.rename(path.join(root, `receipt-${run.slot}.new`), path.join(root, `receipt-${run.slot}.json`));
    slot.last = result;
    if (clean) { slot.active = null; censusEpoch++; }
    else { run.phase = 'UNKNOWN'; quarantine(reason); }
    lastActivity = performance.now();
    await persist();
    return result;
  }
  function stop(run, reason = 'STOP_REQUESTED') {
    if (run.stopping) return run.stopping;
    run.stopping = (async () => {
      // A stop racing startup waits for that startup's bounded identity handshake.
      await run.prepared;
      run.phase = 'STOPPING';
      clearTimeout(run.attachTimer);
      clearTimeout(run.exitDrainTimer);
      run.data?.destroy();
      run.input?.destroy(); run.output?.destroy();
      const serverClosing = closeServer(run.server);
      let clean = false;
      try {
        try { await inspect(); }
        catch { run.unproved = true; quarantine('CENSUS_FAILED'); }
        if (run.guard && !run.guardExited) {
          // Only the live IPC endpoint may kill its own group. Never kill(pid) here.
          await new Promise((resolve, reject) => {
            if (!run.guard.connected) return reject(new Error('GUARD_LOST'));
            run.killRequested = true;
            run.guard.send({ op: 'kill' }, error => error ? reject(error) : resolve());
          });
        }
        const deadline = performance.now() + cleanupTimeoutMs;
        let emptySamples = 0;
        do {
          const { rows, stable } = await inspect();
          const remains = rows.some(row => row.group === run.guard?.pid
            || run.observed.get(row.pid) === identity(row));
          if (stable && !remains && (!run.guard || run.guardExited)) emptySamples++;
          else emptySamples = 0;
          // A child may fork/escape between readdir and stat while the group dies.
          // A second independent empty census after exit closes that sampling race.
          if (emptySamples >= 2) { clean = !run.unproved; break; }
          await sleep(25);
        } while (performance.now() < deadline);
      } catch { clean = false; }
      // Always close our own FDs, including when census or IPC failed. An escaped
      // descendant retaining a pipe must not hang retirement or leak a transport.
      try {
        run.guard?.stdout.destroy();
        run.guard?.stdin.destroy();
        await within(serverClosing, cleanupTimeoutMs);
        // An escaped child may retain a diagnostic pipe. Closing our own read FD
        // is safe; waiting forever or signalling that child's saved PID is not.
        if (!clean) run.guard?.stderr.destroy();
        try { await within(run.stderrDone, cleanupTimeoutMs); }
        catch {
          clean = false;
          run.guard?.stderr.destroy();
          await run.stderrDone?.catch(() => {});
        }
        if (run.socketPath) await fs.unlink(run.socketPath).catch(error => { if (error.code !== 'ENOENT') throw error; });
        // Like the last physical receipt, keep one bounded diagnostic artifact per
        // slot. Java must archive/hash-bind it before admitting the next lease.
        const diagnostic = path.join(root, `stderr-${run.slot}.new`);
        await fs.copyFile(path.join(run.runtime, 'stderr.log'), diagnostic).catch(async error => {
          if (error.code !== 'ENOENT') throw error;
          await fs.writeFile(diagnostic, '', { mode: 0o600 });
        });
        await fs.rename(diagnostic, path.join(root, `stderr-${run.slot}.log`));
        // Never erase evidence/state of escaped or unproved children, even after they disappear.
        clean = clean && !run.unproved;
        if (clean) await fs.rm(run.runtime, { recursive: true, force: true });
      } catch { clean = false; }
      finally {
        if (!clean) {
          run.guard?.stderr.destroy();
          await run.stderrDone?.catch(() => {});
        }
      }
      if (!clean) quarantine('CLEANUP_UNPROVED');
      return receipt(run, clean, clean ? reason : 'CLEANUP_UNPROVED');
    })().catch(async () => {
      quarantine('RECEIPT_FAILED'); run.phase = 'UNKNOWN';
      throw new Error('UNKNOWN');
    });
    return run.stopping;
  }
  function automaticStop(run, reason) {
    void stop(run, reason).catch(() => { quarantine('RECEIPT_FAILED'); });
  }
  function finishEngineExit(run) {
    if (!run.engineExit || !run.outputEnded || run.flushingExit || run.stopping) return;
    run.flushingExit = true;
    void (async () => {
      if (run.output && !run.output.readableEnded) await new Promise((resolve, reject) => {
        run.output.once('end', resolve); run.output.once('error', reject);
      });
      if (run.data && !run.data.destroyed) await new Promise((resolve, reject) => {
        run.data.write(Buffer.alloc(0), error => error ? reject(error) : resolve());
      });
      automaticStop(run, 'ENGINE_EXIT');
    })().catch(() => automaticStop(run, 'ENGINE_EXIT_DRAIN_FAILED'));
  }
  async function start(message) {
    const slot = slots[message.slot];
    if (state !== 'OPEN') fail('DRAINING');
    if (message.partition !== partition) fail('PARTITION');
    if (slot.active) fail('BUSY');
    if (BigInt(message.leaseGeneration) <= slot.highest) fail('FENCED');
    if (slots.some(item => item.active?.runId === message.runId)) fail('RUN_ACTIVE');
    // Reserve synchronously before any await; there is no waiting/admission queue.
    slot.highest = BigInt(message.leaseGeneration);
    let releasePrepared;
    const run = { ...message, phase: 'STARTING', observed: new Map(), unproved: false,
      runtime: path.join(root, `r-${message.slot}-${message.leaseGeneration}`),
      stderrBytes: 0, stderrTruncated: false, stderrHash: createHash('sha256'),
      prepared: new Promise(resolve => { releasePrepared = resolve; }) };
    slot.active = run; censusEpoch++; tasks++; lastActivity = performance.now();
    try {
      await persist();
      const task = path.join(root, 'tasks', String(message.slot), message.leaseGeneration);
      for (const directory of [path.join(root, 'tasks'), path.join(root, 'tasks', String(message.slot)), task,
        path.join(task, 'channels'), path.join(task, 'workspace')]) await privateDirectory(directory);
      await fs.mkdir(run.runtime, { mode: 0o700 });
      for (const name of ['home', 'tmp', 'state']) await fs.mkdir(path.join(run.runtime, name), { mode: 0o700 });
      const context = Object.freeze({ task, channels: path.join(task, 'channels'), cwd: path.join(task, 'workspace'),
        home: path.join(run.runtime, 'home'), tmp: path.join(run.runtime, 'tmp'), state: path.join(run.runtime, 'state'),
        runId: message.runId, slot: message.slot, leaseGeneration: message.leaseGeneration });
      // Startup-owned engine factory, never an executable/env/path from a control frame.
      let launchTimer;
      const launch = await Promise.race([
        Promise.resolve().then(() => buildLaunch(context)),
        new Promise((resolve, reject) => {
          launchTimer = setTimeout(() => reject(new Error('STARTUP_FAILED')), attachTimeoutMs);
        }),
      ]).finally(() => clearTimeout(launchTimer));
      if (!launch || !Array.isArray(launch.command) || !launch.command.length || !path.isAbsolute(launch.command[0])
        || launch.command.some(arg => typeof arg !== 'string' || arg.includes('\0'))
        || (launch.env && Object.entries(launch.env).some(([key, value]) =>
          !/^[A-Z][A-Z0-9_]*$/.test(key) || typeof value !== 'string' || value.includes('\0')))
        || Buffer.byteLength(JSON.stringify(launch)) > 32768) fail('STARTUP_FAILED');
      const command = [...launch.command];
      const env = { ...launch.env, HOME: context.home, TMPDIR: context.tmp, XDG_STATE_HOME: context.state,
        XDG_CONFIG_HOME: context.state, SA_POOL_CHANNELS: context.channels, SA_POOL_RUN_ID: context.runId };
      // Node runtime injection and inherited IPC must never reach the task.
      for (const key of ['NODE_OPTIONS', 'NODE_PATH', 'NODE_CHANNEL_FD', 'NODE_CHANNEL_SERIALIZATION_MODE']) delete env[key];
      run.socketPath = socketPath(path.join(root, `d-${message.slot}-${randomBytes(12).toString('hex')}.sock`));
      run.server = net.createServer({ allowHalfOpen: true, highWaterMark: 16384 }, socket => {
        socket.on('error', () => {});
        if (run.attached || run.stopping || run.phase !== 'ACTIVE') { socket.destroy(); return; }
        run.attached = true; run.data = socket; clearTimeout(run.attachTimer);
        run.input = new AcpFrames(); run.output = new AcpFrames();
        const failure = () => automaticStop(run, 'DATA_PROTOCOL_OR_DISCONNECT');
        for (const stream of [run.input, run.output]) stream.on('error', failure);
        socket.pipe(run.input).pipe(run.guard.stdin);
        run.guard.stdout.pipe(run.output).pipe(socket, { end: false });
        socket.once('end', failure); socket.once('close', failure);
      });
      await listen(run.server, run.socketPath);
      const stderr = await fs.open(path.join(run.runtime, 'stderr.log'), 'wx', 0o600);
      run.stderrFile = stderr;
      run.guard = fork(GUARD, [hostId, hostGeneration, String(message.slot), message.leaseGeneration, message.runId], { detached: true, cwd: context.cwd, env: {},
        execArgv: [], stdio: ['pipe', 'pipe', 'pipe', 'ipc'] });
      censusEpoch++;
      run.guard.stdin.on('error', () => automaticStop(run, 'ENGINE_INPUT_CLOSED'));
      run.guard.stdout.on('error', () => automaticStop(run, 'ENGINE_OUTPUT_CLOSED'));
      run.guard.stdout.once('end', () => { run.outputEnded = true; finishEngineExit(run); });
      // Bounded per-run diagnostics. Drain excess instead of blocking a peer or exposing it on ACP/control.
      run.stderrDone = (async () => {
        try {
          for await (const bytes of run.guard.stderr) {
            const available = Math.max(0, 65536 - run.stderrBytes);
            const kept = bytes.subarray(0, available);
            if (kept.length) { await stderr.writeFile(kept); run.stderrHash.update(kept); run.stderrBytes += kept.length; }
            if (kept.length !== bytes.length) run.stderrTruncated = true;
          }
        } finally { await stderr.close(); }
      })();
      run.stderrDone.catch(() => { run.unproved = true; quarantine('STDERR_FAILED'); });
      run.guard.once('exit', (code, signal) => {
        run.guardExited = true;
        run.guardExit = { code, signal };
        if (!run.killRequested) { run.unproved = true; quarantine('GUARD_LOST'); }
        automaticStop(run, 'GUARD_EXIT');
      });
      const ready = new Promise((resolve, reject) => {
        const timer = setTimeout(() => reject(new Error('STARTUP_FAILED')), attachTimeoutMs);
        const error = () => {
          if (!run.guard.pid) run.guardExited = true;
          clearTimeout(timer); reject(new Error('STARTUP_FAILED'));
        };
        run.guard.once('error', error); run.guard.once('exit', error);
        run.guard.on('message', event => {
          if (event?.type === 'ready' && event.pid === run.guard.pid) { clearTimeout(timer); resolve(); }
          else if (event?.type === 'startupError') error();
          else if (event?.type === 'engineExit') {
            run.engineExit = { code: event.code, signal: event.signal };
            if (!run.stopping) run.exitDrainTimer = setTimeout(() => automaticStop(run, 'ENGINE_EXIT_DRAIN_TIMEOUT'), cleanupTimeoutMs);
            finishEngineExit(run);
          }
        });
      });
      run.guard.send({ op: 'launch', command, cwd: context.cwd, env });
      await ready;
      const { rows } = await inspect();
      const anchor = rows.find(row => row.pid === run.guard.pid);
      if (!anchor || anchor.group !== run.guard.pid || run.guardExited) { run.unproved = true; fail('STARTUP_FAILED'); }
      run.phase = 'ACTIVE';
      run.attachTimer = setTimeout(() => automaticStop(run, 'ATTACH_TIMEOUT'), attachTimeoutMs);
      await persist();
      return { v: 1, ok: true, hostId, hostGeneration, slot: message.slot, runId: message.runId,
        leaseGeneration: message.leaseGeneration, dataPath: run.socketPath, guardPid: run.guard.pid,
        runtimePath: run.runtime, settlement: 'JAVA_AUTHORITY_REQUIRED' };
    } catch {
      // Invalid mounted paths and launch failures consume the generation; never retry a run invisibly.
      if (!run.guard) run.guardExited = true;
      if (run.stderrFile && !run.stderrDone) await run.stderrFile.close().catch(() => {});
      releasePrepared();
      await stop(run, 'STARTUP_FAILED');
      fail('STARTUP_FAILED');
    } finally { releasePrepared(); }
  }
  async function request(message) {
    if (closed) fail('DRAINING');
    if (message.hostId !== hostId || message.hostGeneration !== hostGeneration) fail('FENCED');
    if (message.op === 'status') return { ...snapshot(), ok: true };
    if (message.op === 'drain') { if (state === 'OPEN') state = 'DRAINING'; await persist(); return { ...snapshot(), ok: true }; }
    if (message.op === 'start') return start(message);
    if (message.partition !== partition) fail('PARTITION');
    const slot = slots[message.slot], run = slot.active;
    const matches = value => value?.runId === message.runId && value.leaseGeneration === message.leaseGeneration;
    if (matches(run)) return { ok: true, ...await stop(run) };
    if (matches(slot.last)) return { ok: true, ...slot.last };
    fail('FENCED');
  }
  const server = net.createServer({ allowHalfOpen: true, highWaterMark: 8192 }, socket => {
    socket.on('error', () => {});
    if (closed || connections.size >= 16 || controlInflight >= 16) { socket.destroy(); return; }
    connections.add(socket);
    socket.setTimeout(15000, () => socket.destroy());
    let pending = Buffer.alloc(0), received = false;
    const timer = setTimeout(() => socket.destroy(), 3000);
    socket.once('close', () => { clearTimeout(timer); connections.delete(socket); });
    socket.on('data', bytes => {
      if (received) { socket.destroy(); return; }
      if (pending.length + bytes.length > CONTROL_LIMIT + 1) { socket.destroy(); return; }
      pending = Buffer.concat([pending, bytes]);
      const at = pending.indexOf(10);
      if (at < 0) return;
      received = true;
      if (at !== pending.length - 1) { socket.destroy(); return; }
      clearTimeout(timer); socket.pause();
      controlInflight++;
      void (async () => {
        try {
          const result = await request(decodeControl(pending.subarray(0, at), maxSlots));
          const frame = JSON.stringify(result) + '\n';
          if (Buffer.byteLength(frame) > CONTROL_RESPONSE_LIMIT) fail('UNKNOWN');
          socket.end(frame);
        } catch (error) {
          socket.end(JSON.stringify({ v: 1, ok: false, code: publicCodes.has(error.message) ? error.message : 'UNKNOWN' }) + '\n');
        }
      })().catch(() => socket.destroy()).finally(() => { controlInflight--; });
    });
  });
  try { await listen(server, controlPath); await persist(); }
  catch (error) { await closeServer(server); throw error; }
  let monitorWork = Promise.resolve();
  const monitor = setInterval(() => {
    if (monitoring || closed) return;
    monitoring = true;
    monitorWork = (async () => {
      try {
        const previous = state;
        await inspect();
        if (state === 'OPEN' && (tasks >= maxTasks || performance.now() - created >= maxAgeMs
          || (!slots.some(slot => slot.active) && performance.now() - lastActivity >= idleMs))) {
          state = 'DRAINING'; await persist();
        }
        else if (state !== previous) await persist();
      } catch { quarantine('CENSUS_FAILED'); }
      finally { monitoring = false; }
    })();
  }, censusIntervalMs);
  return { controlPath, status: snapshot,
    // Graceful host retirement NEVER kills active peers. Caller must reconcile UNKNOWN.
    close: async () => {
      // A quarantined host may retire its control endpoint after all healthy peers
      // have drained and all guards have exited. UNKNOWN artifacts remain intact;
      // this never asserts cleanup or kills escaped children. Java still owns
      // whole-container disposal/reconciliation.
      if (slots.some(slot => slot.active && (slot.active.phase !== 'UNKNOWN'
        || !slot.active.guardExited))) fail('ACTIVE_RUNS');
      closed = true; clearInterval(monitor);
      for (const socket of connections) socket.destroy();
      await closeServer(server); await monitorWork; await persistChain;
      await fs.unlink(controlPath).catch(error => { if (error.code !== 'ENOENT') throw error; });
    } };
}
