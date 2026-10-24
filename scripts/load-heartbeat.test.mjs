import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { once } from 'node:events';
import { mkdtemp, readFile, rm } from 'node:fs/promises';
import http from 'node:http';
import { createRequire } from 'node:module';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import test from 'node:test';

const require = createRequire(import.meta.url);
const { wsServer: WebSocketServer } = require('../node_modules/playwright-core/lib/utilsBundle.js');

test('load client answers server probes while its own heartbeat is outstanding', { timeout: 15000 }, async () => {
  const directory = await mkdtemp(join(tmpdir(), 'stream-agent-load-heartbeat-'));
  const reportPath = join(directory, 'report.json');
  let probeReplies = 0, repliedWhileOwnPingPending = false, pendingOwnPing;
  let probeSent = false, child;
  const server = http.createServer((request, response) => {
    request.resume();
    response.setHeader('Content-Type', 'application/json');
    let body = {};
    if (request.url === '/api/config') body = { mode: 'fake', auth_required: true, transport: { heartbeat_timeout_ms: 3500 } };
    if (request.url === '/api/admin/console/login') {
      response.setHeader('Set-Cookie', 'fixture=1; Path=/api/admin/console; HttpOnly');
      body = { csrfToken: 'fixture-csrf' };
    }
    if (request.url === '/api/sessions') body = {
      session_id: 'heartbeat-fixture', resume_token: 'fixture-resume',
      client_stream_id: 'fixture-stream', agent_id: 'default',
    };
    response.end(JSON.stringify(body));
  });
  const sockets = new WebSocketServer({ server, path: '/ws' });
  sockets.on('connection', socket => {
    const pong = id => socket.send(JSON.stringify({ type: 'heartbeat.pong', request_id: id }));
    socket.on('message', data => {
      const event = JSON.parse(data.toString());
      if (event.type === 'session.resume') {
        socket.send(JSON.stringify({ type: 'session.ready', expected_client_seq: 1 }));
      } else if (event.type === 'heartbeat' && event.request_id === 'server-probe') {
        probeReplies++;
        repliedWhileOwnPingPending = pendingOwnPing !== undefined;
        pong(event.request_id);
        if (pendingOwnPing !== undefined) pong(pendingOwnPing);
        pendingOwnPing = undefined;
      } else if (event.type === 'heartbeat' && !probeSent) {
        // Withhold the client's pong until it answers our independent liveness probe.
        pendingOwnPing = event.request_id;
        probeSent = true;
        socket.send(JSON.stringify({ type: 'heartbeat.ping', request_id: 'server-probe' }));
      } else if (event.type === 'heartbeat') pong(event.request_id);
    });
  });
  try {
    server.listen(0, '127.0.0.1');
    await once(server, 'listening');
    const origin = `http://127.0.0.1:${server.address().port}`;
    const script = process.env.LOAD_HEARTBEAT_SCRIPT || resolve('scripts/load-connections.mjs');
    child = spawn(process.execPath, [script], {
      env: {
        PATH: process.env.PATH,
        AGENT_LOAD_ORIGIN: origin,
        AGENT_LOAD_ADMIN_KEY: 'heartbeat-fixture-admin',
        AGENT_LOAD_JWT_SECRET: 'heartbeat-fixture-signing-secret-at-least-32-bytes',
        AGENT_LOAD_ISSUER: 'heartbeat-fixture', AGENT_LOAD_AUDIENCE: 'heartbeat-fixture',
        AGENT_LOAD_PREFIX: `load-heartbeat-${process.pid}`,
        AGENT_LOAD_CONNECTIONS: '1', AGENT_LOAD_TENANTS: '1', AGENT_LOAD_PARALLEL: '1',
        AGENT_LOAD_HEARTBEAT_MS: '1000', AGENT_LOAD_DEADLINE_MS: '3000',
        AGENT_LOAD_IDLE_MS: '2000', AGENT_LOAD_ACTIVE_RUNS: '0', AGENT_LOAD_RECONNECT: '0',
        AGENT_LOAD_REPORT: reportPath,
      },
      stdio: ['ignore', 'pipe', 'pipe'],
    });
    let stderr = '';
    child.stdout.resume();
    child.stderr.on('data', data => { stderr += data; });
    const [code] = await once(child, 'exit');
    assert.equal(code, 0, stderr);
    const report = JSON.parse(await readFile(reportPath, 'utf8'));
    assert.ok(probeReplies > 0, 'load client must answer heartbeat.ping');
    assert.equal(repliedWhileOwnPingPending, true);
    assert.equal(report.heartbeatTimeoutMs, 3500);
    assert.ok(report.latencyMs.heartbeat.samples > 0, 'the original client ping must still receive its matching pong');
    assert.equal(report.protocolErrors, 0);
    assert.equal(report.unexpectedClose, 0);
    assert.ok(report.diagnostics.traffic.heartbeatSent > 0);
    assert.ok(report.diagnostics.traffic.probeReplies > 0);
    assert.ok(report.diagnostics.traffic.pongReceived > 0);
    assert.ok(Number.isFinite(report.diagnostics.eventLoop.p99Ms));
    assert.ok(report.diagnostics.bufferedBytes >= 0);
    assert.ok(report.diagnostics.rssBytes > 0);
  } finally {
    if (child && child.exitCode === null) {
      child.kill('SIGKILL');
      await once(child, 'exit');
    }
    for (const socket of sockets.clients) socket.terminate();
    await new Promise(resolve => sockets.close(resolve));
    server.closeAllConnections();
    await new Promise(resolve => server.close(resolve));
    await rm(directory, { recursive: true, force: true });
  }
});
