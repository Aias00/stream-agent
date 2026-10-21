// Node 22+, Docker Engine and Compose v2. Build stream-agent:local before running.
// Every invocation owns an isolated project and removes only its own test volume.
import assert from 'node:assert/strict';
import {randomUUID} from 'node:crypto';
import {spawnSync} from 'node:child_process';
import {mkdirSync, writeFileSync} from 'node:fs';
import {dirname, resolve} from 'node:path';
import {fileURLToPath} from 'node:url';
import {setTimeout as delay} from 'node:timers/promises';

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
  AGENT_DB_URL: 'jdbc:mysql://mysql:3306/stream_agent?allowPublicKeyRetrieval=true&sslMode=DISABLED',
  AGENT_DB_USER: 'stream_agent',
  AGENT_DB_PASSWORD: 'docker-local-smoke-db',
  MYSQL_ROOT_PASSWORD: 'docker-local-smoke-root',
  AGENT_REDIS_PASSWORD: 'docker-local-smoke-redis',
  AGENT_REDIS_PREFIX: 'stream-agent',
  AGENT_KAFKA_TOPIC: 'agent.session.events.v1',
};
// Ignore a developer's .env so this test cannot accidentally call a real model.
const composeArgs = ['compose', '--project-name', project, '--env-file', '/dev/null', '--file', resolve(root, 'compose.yml')];
const logsDirectory = resolve(root, 'target/deployment-logs');
mkdirSync(logsDirectory, {recursive: true});

function run(args, {quiet = false, allowFailure = false} = {}) {
  const result = spawnSync(docker, args, {cwd: root, env: environment, encoding: 'utf8', timeout: 480_000, maxBuffer: 16 * 1024 * 1024});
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
  compose(['up', '-d', '--no-build', '--wait', '--wait-timeout', '300', 'app']);
  const services = {};
  const dataMounts = {
    app: {destination: '/app/data', name: 'agent-data'},
    mysql: {destination: '/var/lib/mysql', name: 'mysql-data'},
    redis: {destination: '/data', name: 'redis-data'},
    kafka: {destination: '/var/lib/kafka/data', name: 'kafka-data'},
  };
  for (const service of ['app', 'mysql', 'redis', 'kafka']) {
    const container = compose(['ps', '-q', service], {quiet: true}).stdout.trim();
    assert.ok(container, `${service} container must exist`);
    const [inspection] = JSON.parse(run(['inspect', container], {quiet: true}).stdout);
    assert.equal(inspection.State.Health?.Status, 'healthy', `${service} healthcheck must pass`);
    const expected = dataMounts[service];
    const volume = inspection.Mounts.find(mount => mount.Destination === expected.destination);
    assert.equal(volume?.Type, 'volume', `${service} data must use a named volume`);
    assert.equal(volume.Name, `${project}_${expected.name}`, `${service} must use this Compose project's data volume`);
    services[service] = {container, volume: volume.Name};
  }
  const uid = compose(['exec', '-T', 'app', 'id', '-u'], {quiet: true}).stdout.trim();
  assert.match(uid, /^\d+$/);
  assert.notEqual(uid, '0', 'app must run as a non-root user');
  compose(['exec', '-T', 'app', 'sh', '-ec', 'test -w /app/data && test -w /app/data/audio']);
  return services;
}

function sql(query) {
  return compose(['exec', '-T', 'mysql', 'sh', '-ec',
    'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql --batch --skip-column-names --user="$MYSQL_USER" --database="$MYSQL_DATABASE" --execute "$1"',
    '--', query], {quiet: true}).stdout.trim();
}

function redis(...args) {
  return compose(['exec', '-T', 'redis', 'sh', '-ec',
    'REDISCLI_AUTH="$REDIS_PASSWORD" exec redis-cli --raw "$@"', '--', ...args], {quiet: true}).stdout.trim();
}

async function eventually(check, message, timeout = 30_000) {
  const deadline = Date.now() + timeout;
  do {
    if (check()) return;
    await delay(500);
  } while (Date.now() < deadline);
  assert.fail(message);
}

function storedSession(session, {runs, sequence}) {
  assert.match(session, /^[a-f0-9-]{36}$/);
  assert.equal(sql(`SELECT COUNT(*) FROM agent_session WHERE session_id='${session}'`), '1');
  assert.equal(sql(`SELECT COUNT(*) FROM agent_run WHERE session_id='${session}' AND status='COMPLETED'`), String(runs));
  assert.equal(sql(`SELECT COUNT(*) FROM agent_event WHERE session_id='${session}'`), String(sequence));
}

async function publishedSession(session) {
  await eventually(() => sql(`SELECT COUNT(*) FROM agent_outbox WHERE session_id='${session}' AND published=0`) === '0',
    'transactional outbox must be acknowledged by Kafka', 45_000);
  const count = Number(sql(`SELECT COUNT(*) FROM agent_outbox WHERE session_id='${session}' AND published=1`));
  assert.ok(count > 0, 'Kafka relay must publish real business events');
  return count;
}

function kafkaEvents(session, published) {
  const cli = ['exec', '-T', '-e', 'KAFKA_HEAP_OPTS=-Xms32m -Xmx128m', 'kafka'];
  const offsets = compose([...cli, '/opt/kafka/bin/kafka-get-offsets.sh',
    '--bootstrap-server', 'kafka:9092', '--topic', environment.AGENT_KAFKA_TOPIC, '--time', '-1'], {quiet: true}).stdout.trim();
  const count = offsets.split('\n').filter(Boolean).reduce((sum, line) => sum + Number(line.split(':').at(-1)), 0);
  assert.ok(count >= published, 'Kafka log must contain all acknowledged outbox events');
  const result = compose([...cli, '/opt/kafka/bin/kafka-console-consumer.sh',
    '--bootstrap-server', 'kafka:9092', '--topic', environment.AGENT_KAFKA_TOPIC,
    '--from-beginning', '--timeout-ms', '15000', '--max-messages', String(count)], {quiet: true});
  const events = result.stdout.trim().split('\n').filter(Boolean).map(line => JSON.parse(line));
  assert.equal(events.length, count, 'Kafka consumer must read the stored topic log');
  for (const event of events) assert.equal(event.session_id, session);
  // Outbox delivery allows duplicate records when an acknowledgement is lost.
  const unique = new Map();
  for (const event of events) {
    const value = {server_seq: event.server_seq, type: event.type, run_id: event.run_id, text: event.text};
    if (unique.has(value.server_seq)) assert.deepEqual(unique.get(value.server_seq), value);
    unique.set(value.server_seq, value);
  }
  return [...unique.values()].sort((a, b) => a.server_seq - b.server_seq);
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

async function frontend() {
  const request = async path => {
    const response = await fetch(origin + path, {headers:{Connection:'close'},signal:AbortSignal.timeout(10_000)});
    assert.equal(response.status,200,`frontend asset must be available: ${path}`);
    return response.text();
  };
  const html = await request('/');
  assert.match(html, /Stream Agent · 工作空间/);
  const assets = [...html.matchAll(/(?:src|href)="(\/assets\/[^"\s]+\.(?:js|css))"/g)].map(match => match[1]);
  assert.ok(assets.some(path => path.endsWith('.js')) && assets.some(path => path.endsWith('.css')), 'built UI must reference its JS and CSS');
  for (const path of assets) assert.ok((await request(path)).length > 100, `frontend asset must contain the built code: ${path}`);
  assert.match(await request('/chat-controller.js'), /class ChatController/);
  assert.match(await request('/third-party-notices.txt'), /Copyright \(c\) 2026 AgentbaseAI Inc\./);
  console.log('Local Compose: built React UI, assets, durable controller and third-party notices are served by the Java container');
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
  const firstContainers = start();
  await frontend();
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
  storedSession(credentials.session_id, {runs: 1, sequence: first.sequence});
  const cacheKey = `stream-agent:session:${credentials.session_id}`;
  await eventually(() => Number(redis('XLEN', cacheKey)) === first.sequence, 'Redis must cache the complete output stream');
  assert.match(redis('INFO', 'persistence'), /(?:^|\n)aof_enabled:1(?:\r?\n|$)/);
  const businessEvents = first.events.filter(event => !['text.delta', 'audio.chunk'].includes(event.type));
  const published = await publishedSession(credentials.session_id);
  assert.equal(published, businessEvents.length);
  assert.deepEqual(kafkaEvents(credentials.session_id, published), businessEvents, 'Kafka must carry the actual session business events');
  console.log('Local Compose: healthy non-root app, writable audio volume and WebSocket/gRPC text completion passed');
  console.log('Local Compose: MySQL session/run/event rows, Redis output stream/AOF and acknowledged Kafka outbox delivery passed');

  // Flush then stop Redis. Even if the projector refills it between commands,
  // the unavailable cache forces reconnect replay to use the MySQL event log.
  assert.equal(redis('FLUSHDB'), 'OK');
  compose(['stop', 'redis']);
  const databaseReplay = await exchange(credentials, {expectedClientSeq: 2});
  assert.deepEqual(databaseReplay.events, first.events, 'an unavailable Redis cache must fall back to the complete MySQL event log');
  compose(['up', '-d', '--no-build', '--wait', '--wait-timeout', '300', 'redis']);
  await eventually(() => Number(redis('XLEN', cacheKey)) === first.sequence, 'Redis projector must rebuild the cache after recovery');
  const markerKey = `docker-local-smoke:${credentials.session_id}`;
  assert.equal(redis('SET', markerKey, 'aof-persisted'), 'OK');
  console.log('Local Compose: cache flush/outage fell back to MySQL replay, and Redis recovery rebuilt the stream');

  compose(['restart', 'app']);
  const restarted = start();
  assert.deepEqual(restarted, firstContainers, 'app restart must retain all containers and named volumes');
  const afterRestart = await json(path, {headers});
  assert.deepEqual(afterRestart, snapshot, 'restart must preserve session and completed output');
  const restartReplay = await exchange(credentials, {expectedClientSeq: 2});
  assert.deepEqual(restartReplay.events, first.events, 'restart must replay every persisted output in the same order');
  console.log('Local Compose: same-session reconnect and complete event replay after restart passed');

  // A normal down leaves named volumes intact, just as the documented user workflow does.
  compose(['down', '--remove-orphans']);
  const recreated = start();
  for (const service of Object.keys(firstContainers)) {
    assert.notEqual(recreated[service].container, firstContainers[service].container, `down/up must recreate ${service}`);
    assert.equal(recreated[service].volume, firstContainers[service].volume, `down/up must reuse ${service} data volume`);
  }
  storedSession(credentials.session_id, {runs: 1, sequence: first.sequence});
  assert.deepEqual(await json(path, {headers}), snapshot, 'container recreation must preserve the MySQL session');
  assert.equal(redis('GET', markerKey), 'aof-persisted', 'Redis AOF data must survive container recreation');
  assert.equal(await publishedSession(credentials.session_id), published);
  assert.deepEqual(kafkaEvents(credentials.session_id, published), businessEvents, 'Kafka records must survive container recreation without outbox republication');
  const recreationReplay = await exchange(credentials, {expectedClientSeq: 2});
  assert.deepEqual(recreationReplay.events, first.events, 'container recreation must preserve event replay');
  await exchange(credentials, {input: '重建容器后继续同一会话', expectedClientSeq: 2, cursor: first.sequence});
  const continued = await json(path, {headers});
  assert.equal(continued.runs.length, 2);
  assert.equal(continued.runs[0].status, 'COMPLETED');
  assert.equal(continued.expected_client_seq, 3);
  storedSession(credentials.session_id, {runs: 2, sequence: continued.server_seq});
  await publishedSession(credentials.session_id);
  console.log('Local Compose: down/up retained MySQL/Redis/Kafka data and accepted the next command in the same session');
} finally {
  const logs = compose(['logs', '--no-color'], {quiet: true, allowFailure: true});
  writeFileSync(resolve(logsDirectory, 'local-compose.log'), (logs.stdout || '') + (logs.stderr || ''));
  compose(['down', '-v', '--remove-orphans'], {allowFailure: true});
}
