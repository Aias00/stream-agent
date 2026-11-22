// One trusted, detached group leader per run. Never loads engine code into its heap.
// SIGKILL targets our OWN live process group: no stored/recycled PID can be signalled.
import { spawn } from 'node:child_process';
let started = false;
const hold = setInterval(() => {}, 1000);
function killOwnGroup() { process.kill(-process.pid, 'SIGKILL'); }
process.on('disconnect', killOwnGroup);
process.on('SIGTERM', killOwnGroup);
process.on('SIGINT', killOwnGroup);
process.on('message', message => {
  if (message?.op === 'kill') return killOwnGroup();
  if (started || message?.op !== 'launch') return killOwnGroup();
  started = true;
  const { command, cwd, env } = message;
  if (!Array.isArray(command) || !command.length || typeof cwd !== 'string' || !env) return killOwnGroup();
  const engine = spawn(command[0], command.slice(1), { cwd, env, detached: false, stdio: ['pipe', 'pipe', 'pipe'] });
  engine.once('spawn', () => process.send({ type: 'ready', pid: process.pid, enginePid: engine.pid }));
  engine.once('error', () => process.send({ type: 'startupError' }));
  process.stdin.pipe(engine.stdin);
  engine.stdin.on('error', () => {});
  engine.stdout.pipe(process.stdout, { end: false });
  engine.stderr.pipe(process.stderr, { end: false });
  // close, not exit: wait for engine output to drain. The guard remains an identity anchor.
  engine.once('close', (code, signal) => {
    // EOF orders the final ACP bytes before cleanup in the parent. IPC and stdout
    // are different pipes; an IPC exit hint alone must not truncate final output.
    process.stdout.end();
    process.stderr.end();
    process.send({ type: 'engineExit', code, signal });
  });
});
// A guard without initialization must not become an orphan resident.
setTimeout(() => { if (!started) killOwnGroup(); }, 5000).unref();
void hold;
