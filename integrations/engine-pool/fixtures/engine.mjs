// Offline synthetic executable. No packages, provider calls or host credentials.
import fs from 'node:fs/promises';
import readline from 'node:readline';
import { fork } from 'node:child_process';
import { fileURLToPath } from 'node:url';
const self = fileURLToPath(import.meta.url);
const role = process.argv[2] ?? 'engine';
const lifetime = setTimeout(() => process.exit(0), 12000);
process.on('SIGTERM', () => {}); // hard cancellation must really use SIGKILL
if (role !== 'engine') {
  if (role === 'branch') {
    const leaf = fork(self, ['leaf'], { stdio: ['ignore', 'ignore', 'ignore', 'ipc'], execArgv: [] });
    leaf.once('message', message => process.send({ pid: process.pid, leafPid: message.pid }));
  } else process.send({ pid: process.pid });
} else {
  const manifest = JSON.parse(await fs.readFile(process.env.SA_POOL_CHANNELS + '/identity.json', 'utf8'));
  const write = value => process.stdout.write(JSON.stringify({ jsonrpc: '2.0', ...value }) + '\n');
  let work;
  function finishWork(stopReason) {
    if (!work) return;
    clearInterval(work.ticks); clearTimeout(work.done);
    write({ id: work.id, result: { stopReason } }); work = null;
  }
  write({ method: 'fixture/ready', params: { pid: process.pid, ppid: process.ppid, cwd: process.cwd(),
    home: process.env.HOME, tmp: process.env.TMPDIR, state: process.env.XDG_STATE_HOME,
    inherited: process.env.PATH ?? null, modelGrant: manifest.modelGrant,
    toolToken: manifest.toolToken, identity: manifest.identity } });
  for await (const line of readline.createInterface({ input: process.stdin })) {
    const frame = JSON.parse(line);
    const { id, method, params } = frame;
    if (method === 'fixture/echo') write({ id, result: { value: params, pid: process.pid } });
    else if (method === 'session/prompt') {
      if (work) throw new Error('fixture accepts one active prompt');
      work = { id, ticks: setInterval(() => write({ method: 'session/update', params: {
        sessionId: params.sessionId, update: { sessionUpdate: 'agent_message_chunk', content: { type: 'text', text: 'tick' } },
      } }), 25), done: setTimeout(() => finishWork('end_turn'), params.durationMs) };
    } else if (method === 'session/cancel') {
      finishWork('cancelled'); write({ method: 'fixture/cancelled', params: { pid: process.pid } });
    }
    else if (method === 'fixture/tree' || method === 'fixture/escape') {
      const branch = fork(self, [method === 'fixture/tree' ? 'branch' : 'leaf'], {
        detached: method === 'fixture/escape', execArgv: [], stdio: ['ignore', 'ignore', 'ignore', 'ipc'] });
      branch.once('message', message => write({ id, result: message }));
    } else if (method === 'fixture/stderr') {
      process.stderr.write(manifest.identity.repeat(100000), () => write({ id, result: true }));
    } else if (method === 'fixture/bad') process.stdout.write('{broken}\n');
    else if (method === 'fixture/flood') process.stdout.write('x'.repeat(1024 * 1024 + 1));
    else if (method === 'fixture/finalExit') process.stdout.write(JSON.stringify({ jsonrpc: '2.0', id,
      result: { final: 'z'.repeat(512 * 1024) } }) + '\n', () => process.exit(0));
    else if (method === 'fixture/exit') { clearTimeout(lifetime); process.exit(0); }
    else if (method === 'fixture/loseGuard') {
      process.kill(process.ppid, 'SIGKILL');
      // This still-running engine must never be mistaken for successful group cleanup.
      setTimeout(() => process.exit(0), 1500);
    }
  }
}
