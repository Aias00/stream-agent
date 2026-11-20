import net from 'node:net';
import { createHash } from 'node:crypto';

// Trusted metadata projection for ONE physical Pi attempt. No SDK capabilities except on().
export const LIMITS = Object.freeze({ queue: 32, recordBytes: 1024, events: 256, calls: 64, flushMs: 100 });
const resources = new Set(['resource_list', 'resource_read', 'resource_search', 'resource_diff']);
const denied = new Set(['read', 'write', 'edit', 'bash', 'grep', 'find', 'ls']);
const reasons = new Set(['stop', 'length', 'toolUse', 'error', 'aborted']);
const count = x => Number.isSafeInteger(x) && x >= 0 && x <= 1000000000 ? x : null;
const duration = x => typeof x === 'number' && Number.isFinite(x) && x >= 0 && x <= 86400000 ? Math.floor(x) : null;
function toolName(x, names) {
  if (typeof x !== 'string' || x.length > 80) return 'unknown';
  const name = x.startsWith('mcp__streamagent__') ? x.slice(18) : x;
  if (resources.has(name) && names.has(name)) return name;
  return denied.has(x) ? 'denied_builtin' : 'unknown';
}
function opaque(x) {
  // Hash even syntactically valid identifiers: never persist arbitrary provider strings.
  return typeof x === 'string' && /^[A-Za-z0-9_-]{1,128}$/.test(x)
    ? createHash('sha256').update(x).digest('hex') : null;
}

export function install(pi, socketPath, names = [], connect = p => net.createConnection(p)) {
  const allowed = new Set(names.filter(x => resources.has(x)));
  let seen = 0, dropped = 0, invalid = 0, sent = 0, closed = false, ending = false;
  let socket, scheduled = false, connected = false, deadline;
  const queue = [], calls = new Map();
  const schedule = () => {
    if (scheduled || closed) return;
    scheduled = true;
    setImmediate(() => { scheduled = false; try { pump(); } catch { fail(); } }).unref();
  };
  const fail = () => {
    if (closed) return;
    closed = true; dropped += queue.length; queue.length = 0; calls.clear();
    if (deadline) clearTimeout(deadline);
    try { socket?.destroy(); } catch { /* metadata outage */ }
  };
  const pump = () => {
    if (!socket) {
      if (typeof socketPath !== 'string' || Buffer.byteLength(socketPath) > 100 || !socketPath.startsWith('/')) { fail(); return; }
      socket = connect(socketPath); socket.unref();
      socket.on('connect', () => { connected = true; schedule(); });
      socket.on('error', fail); socket.on('close', fail); socket.on('drain', schedule);
      // Never keep a process/socket indefinitely alive when a collector accepts but stalls.
      socket.setTimeout(250, fail);
      return;
    }
    if (!connected || socket.writableLength >= 16384) return;
    while (queue.length && socket.writableLength < 16384) {
      const event = queue.shift();
      const line = JSON.stringify({ v: 1, ...event, seen, dropped, invalid }) + '\n';
      if (Buffer.byteLength(line) > LIMITS.recordBytes) { dropped++; continue; }
      sent++;
      if (!socket.write(line)) break;
    }
    if (ending && !queue.length) socket.end();
  };
  const emit = value => {
    seen = Math.min(1000000000, seen + 1);
    if (closed || seen > LIMITS.events || queue.length >= LIMITS.queue) { dropped = Math.min(1000000000, dropped + 1); return; }
    queue.push(value); schedule();
  };
  const finish = () => {
    if (ending) return;
    ending = true;
    emit({ kind: 'coverage', status: 'best_effort' });
    deadline = setTimeout(fail, LIMITS.flushMs); deadline.unref(); schedule();
  };
  const on = (name, project) => pi.on(name, event => {
    // Hooks are synchronous and always return undefined, including malformed SDK inputs.
    try { project(event ?? {}); } catch { invalid = Math.min(1000000000, invalid + 1); }
  });
  for (const kind of ['session_start', 'agent_start', 'agent_end', 'session_shutdown'])
    on(kind, () => { emit({ kind }); if (kind === 'session_shutdown') finish(); });
  on('agent_settled', e => { emit({ kind: 'agent_settled', status: e.aborted === true ? 'aborted' : 'settled' }); finish(); });
  on('turn_start', e => emit({ kind: 'turn_start', turn: count(e.turnIndex) }));
  on('turn_end', e => emit({ kind: 'turn_end', turn: count(e.turnIndex), status: ['completed', 'aborted', 'error'].includes(e.outcome) ? e.outcome : 'unknown' }));
  on('message_end', e => {
    const m = e.message;
    if (m?.role !== 'assistant') return;
    emit({ kind: 'model_end', stop: reasons.has(m.stopReason) ? m.stopReason : 'unknown',
      input: count(m.usage?.input), output: count(m.usage?.output),
      cacheRead: count(m.usage?.cacheRead), cacheWrite: count(m.usage?.cacheWrite) });
  });
  on('tool_execution_start', e => {
    const id = opaque(e.toolCallId);
    if (id && calls.size < LIMITS.calls) calls.set(id, performance.now());
    emit({ kind: 'tool_start', tool: toolName(e.toolName, allowed), call: id });
  });
  on('tool_execution_end', e => {
    const id = opaque(e.toolCallId), started = calls.get(id); calls.delete(id);
    emit({ kind: 'tool_end', tool: toolName(e.toolName, allowed), call: id,
      duration: duration(e.durationMs) ?? (started === undefined ? null : duration(performance.now() - started)),
      status: e.isError === true ? 'error' : e.isError === false ? 'ok' : 'unknown' });
  });
  // Deployment/tests may inspect counters; no identity, content or SDK object is exposed.
  return Object.freeze({ close: finish, stats: () => ({ seen, dropped, invalid, sent, queued: queue.length, calls: calls.size, closed }) });
}

export default function reporting(pi) {
  const names = (process.env.SA_PI_OBSERVABILITY_TOOLS ?? '').split(',').slice(0, 4);
  install(pi, process.env.SA_PI_OBSERVABILITY_SOCKET, names);
}
