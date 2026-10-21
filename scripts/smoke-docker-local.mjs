// Node 22+, Docker Engine and Compose v2. Build stream-agent:local before running.
// Every invocation owns an isolated project and removes only its own test volume.
import assert from 'node:assert/strict';
import {randomUUID} from 'node:crypto';
import {spawnSync} from 'node:child_process';
import {mkdirSync, writeFileSync} from 'node:fs';
import {dirname, resolve} from 'node:path';
import {fileURLToPath} from 'node:url';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const project = `stream-agent-local-smoke-${randomUUID().slice(0, 8)}`;
const docker = process.env.DOCKER_BINARY || 'docker';
const port = process.env.DOCKER_LOCAL_SMOKE_PORT || '18081';
const origin = `http://127.0.0.1:${port}`;
const environment = {
  ...process.env,
  AGENT_HTTP_BIND: '127.0.0.1',
  AGENT_HTTP_PORT: port,
  AGENT_MODELS_MODE: 'fake',
  AGENT_MODELS_TTS_ENABLED: 'false',
  AGENT_AUTH_ENABLED: 'false',
};
// Ignore a developer's .env so this test cannot accidentally call a real model.
const composeArgs = ['compose', '--project-name', project, '--env-file', '/dev/null', '--file', resolve(root, 'compose.yml')];
const logsDirectory = resolve(root, 'target/deployment-logs');
mkdirSync(logsDirectory, {recursive: true});

function run(args, {quiet = false, allowFailure = false} = {}) {
  const result = spawnSync(docker, args, {cwd: root, env: environment, encoding: 'utf8', timeout: 240_000});
  if (!quiet && result.stdout) process.stdout.write(result.stdout);
  if (!quiet && result.stderr) process.stderr.write(result.stderr);
  if (!allowFailure && (result.error || result.status !== 0)) {
    throw result.error || new Error(`${docker} ${args.join(' ')} failed (${result.status}): ${result.stderr}`);
  }
  return result;
}

function compose(args, options) {
  return run([...composeArgs, ...args], options);
}

function start() {
  compose(['up', '-d', '--no-build', '--wait', '--wait-timeout', '180', 'app']);
  const container = compose(['ps', '-q', 'app'], {quiet: true}).stdout.trim();
  assert.ok(container, 'app container must exist');
  const [inspection] = JSON.parse(run(['inspect', container], {quiet: true}).stdout);
  assert.equal(inspection.State.Health?.Status, 'healthy', 'readiness healthcheck must pass');
  const volume = inspection.Mounts.find(mount => mount.Destination === '/app/data');
  assert.equal(volume?.Type, 'volume', 'H2 data must use a named volume');
  const uid = compose(['exec', '-T', 'app', 'id', '-u'], {quiet: true}).stdout.trim();
  assert.match(uid, /^\d+$/);
  assert.notEqual(uid, '0', 'app must run as a non-root user');
  compose(['exec', '-T', 'app', 'sh', '-ec', 'test -w /app/data && test -w /app/data/audio && test -f /app/data/stream-agent.mv.db']);
  return {container, volume: volume.Name};
}

async function json(path, options = {}) {
  // Compose commands block this process while restarting the server. Do not retain
  // an HTTP socket whose close event cannot be processed until Compose returns.
  const response = await fetch(origin + path, {
    ...options,
    headers: {...options.headers, Connection: 'close'},
    signal: AbortSignal.timeout(10_000),
  });
  assert.equal(response.status, 200, `${path}: ${response.status} ${await response.clone().text()}`);
  return response.json();
}

function exchange(credentials, {input, expectedClientSeq, cursor = 0} = {}) {
  return new Promise((resolveExchange, reject) => {
    const events = [];
    const ws = new WebSocket(origin.replace('http:', 'ws:') + '/ws');
    let settled = false, submitted = false, final = '';
    let sequence = cursor;
    const finish = error => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      ws.close();
      if (error) reject(error);
      else resolveExchange({events, final, sequence});
    };
    const timer = setTimeout(() => finish(new Error('Docker local text/replay smoke timed out')), 30_000);
    ws.onopen = () => ws.send(JSON.stringify({type: 'session.resume', ...credentials, last_server_seq: cursor}));
    ws.onerror = () => finish(new Error('Docker local WebSocket failed'));
    ws.onclose = () => {if (!settled) finish(new Error('Docker local WebSocket closed before completion'));};
    ws.onmessage = ({data}) => {
      try {
        const event = JSON.parse(data);
        if (['recovery.error', 'command.nack', 'generation.failed', 'generation.interrupted'].includes(event.type)) {
          throw new Error(`${event.type}: ${event.text}`);
        }
        if (event.server_seq > 0) {
          assert.equal(event.server_seq, sequence + 1, 'durable output must remain ordered and gap-free');
          sequence = event.server_seq;
          events.push({server_seq: event.server_seq, type: event.type, run_id: event.run_id, text: event.text});
          ws.send(JSON.stringify({type: 'event.ack', server_seq: sequence}));
        }
        if (event.type === 'session.ready') {
          assert.equal(event.expected_client_seq, expectedClientSeq, 'client command sequence must survive restart');
          if (!input) {finish(); return;}
          submitted = true;
          ws.send(JSON.stringify({type: 'text.submit', text: input, command_id: randomUUID(), client_seq: expectedClientSeq}));
        }
        if (submitted && event.type === 'text.final') final = event.text;
        if (submitted && event.type === 'generation.completed') {
          assert.ok(final.includes(input), 'fake model must complete the real WebSocket/gRPC text path');
          finish();
        }
      } catch (error) {finish(error);}
    };
  });
}

try {
  const firstContainer = start();
  const config = await json('/api/config');
  assert.equal(config.mode, 'fake');
  assert.equal(config.auth_required, false);
  const credentials = await json('/api/sessions', {
    method: 'POST',
    headers: {'Content-Type': 'application/json'},
    body: JSON.stringify({client_stream_id: randomUUID()}),
  });
  const headers = {Authorization: `Bearer ${credentials.resume_token}`, 'X-Client-Stream': credentials.client_stream_id};
  const path = `/api/sessions/${credentials.session_id}`;
  const first = await exchange(credentials, {input: 'Docker 本地文字与持久化验收', expectedClientSeq: 1});
  const snapshot = await json(path, {headers});
  assert.equal(snapshot.runs[0].status, 'COMPLETED');
  assert.equal(snapshot.runs[0].output_text, first.final);
  assert.equal(snapshot.server_seq, first.sequence);
  console.log('Local Compose: healthy non-root app, writable named volume and WebSocket/gRPC text completion passed');

  compose(['restart', 'app']);
  const restarted = start();
  assert.equal(restarted.container, firstContainer.container, 'restart must retain its container');
  assert.equal(restarted.volume, firstContainer.volume);
  const afterRestart = await json(path, {headers});
  assert.deepEqual(afterRestart, snapshot, 'restart must preserve session and completed output');
  const restartReplay = await exchange(credentials, {expectedClientSeq: 2});
  assert.deepEqual(restartReplay.events, first.events, 'restart must replay every persisted output in the same order');
  console.log('Local Compose: same-session reconnect and complete event replay after restart passed');

  // A normal down leaves named volumes intact, just as the documented user workflow does.
  compose(['down', '--remove-orphans']);
  const recreated = start();
  assert.notEqual(recreated.container, firstContainer.container, 'down/up must create a new container');
  assert.equal(recreated.volume, firstContainer.volume, 'down/up must reuse the existing data volume');
  assert.deepEqual(await json(path, {headers}), snapshot, 'container recreation must preserve the H2 session');
  const recreationReplay = await exchange(credentials, {expectedClientSeq: 2});
  assert.deepEqual(recreationReplay.events, first.events, 'container recreation must preserve event replay');
  await exchange(credentials, {input: '重建容器后继续同一会话', expectedClientSeq: 2, cursor: first.sequence});
  const continued = await json(path, {headers});
  assert.equal(continued.runs.length, 2);
  assert.equal(continued.runs[0].status, 'COMPLETED');
  assert.equal(continued.expected_client_seq, 3);
  console.log('Local Compose: down/up retained H2 data and accepted the next command in the same session');
} finally {
  const logs = compose(['logs', '--no-color'], {quiet: true, allowFailure: true});
  writeFileSync(resolve(logsDirectory, 'local-compose.log'), (logs.stdout || '') + (logs.stderr || ''));
  compose(['down', '-v', '--remove-orphans'], {allowFailure: true});
}
