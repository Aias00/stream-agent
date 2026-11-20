import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import os from 'node:os';
import http from 'node:http';
import readline from 'node:readline';
import { fileURLToPath } from 'node:url';
import { startContainerPi } from './container-entry.mjs';
import { diagnosticOutput } from './diagnostic-output.mjs';
import { PassThrough } from 'node:stream';

async function pinnedTestCli() {
  // The image has /opt/pi; host acceptance installs the same locked dependency
  // next to package-lock.json. An explicit override must never silently fall back.
  const installed = fileURLToPath(new URL('../node_modules/@earendil-works/pi-coding-agent/dist/bundle/cli.js', import.meta.url));
  const container = '/opt/pi/node_modules/@earendil-works/pi-coding-agent/dist/bundle/cli.js';
  const cli = process.env.PI_TEST_CLI ?? (await fs.access(installed).then(() => installed, () => container));
  try {
    await fs.access(cli);
    const metadata = JSON.parse(await fs.readFile(path.resolve(path.dirname(cli), '../../package.json'), 'utf8'));
    assert.equal(metadata.name, '@earendil-works/pi-coding-agent');
    assert.equal(metadata.version, '1.5.2');
  } catch {
    throw new Error('Pinned Pi 1.5.2 test runtime required: run npm ci --ignore-scripts --no-audit --no-fund in integrations/pi or set PI_TEST_CLI to its installed CLI');
  }
  return cli;
}

for (const kind of ['reject400', 'stream_failure', 'connection_failure']) test(`real CLI diagnostic RPC: ${kind}`, { timeout: 20000 }, async () => {
  const cli = await pinnedTestCli();
  const directory = await fs.mkdtemp(path.join(os.tmpdir(), 'pi-status-cli-'));
  await fs.writeFile(path.join(directory, 'manifest.json'), JSON.stringify({ model: {
    name: 'test-model', token: 'fixture_token_12345678901234567890' } }));
  const server = http.createServer((req, res) => {
    req.resume();
    req.on('end', () => {
      if (kind === 'connection_failure') { req.socket.destroy(); return; }
      if (kind === 'reject400') { res.writeHead(400, { 'content-type': 'application/json' }); res.end('{"error":{"message":"fixture"}}'); return; }
      res.writeHead(200, { 'content-type': 'text/event-stream' });
      res.flushHeaders();
      res.write('data: {"choices":[{"index":0,"delta":{"content":"partial"},"finish_reason":null}]}\n\n');
      setTimeout(() => res.destroy(), 5);
    });
  });
  await new Promise(resolve => server.listen(path.join(directory, 'model.sock'), resolve));
  let runtime;
  const output = new PassThrough();
  const mux = diagnosticOutput(output);
  const lines = readline.createInterface({ input: output });
  try {
    runtime = await startContainerPi(directory, cli, record => mux.status(record));
    runtime.child.stderr.resume();
    runtime.child.stdout.on('data', bytes => mux.data(bytes));
    runtime.child.stdin.write('{"id":"probe","type":"get_state"}\n');
    const statuses = []; let stop; let settled = false;
    for await (const line of lines) {
      const record = JSON.parse(line);
      if (record.type === 'streamagent_transport_status') statuses.push(record.status);
      if (record.id === 'probe') runtime.child.stdin.write('{"id":"prompt","type":"prompt","message":"fixture"}\n');
      if (record.type === 'message_end' && record.message?.role === 'assistant') stop = record.message.stopReason;
      if (record.type === 'agent_settled') { settled = true; break; }
    }
    assert.equal(settled, true); assert.equal(stop, 'error');
    if (kind === 'connection_failure') assert.deepEqual(statuses, []);
    else assert.ok(statuses.includes(kind === 'reject400' ? 400 : 200));
    // Explicit host integration output contains only our bounded numeric projection.
    if (process.env.PI_STATUS_CAPTURE) await fs.appendFile(process.env.PI_STATUS_CAPTURE,
      JSON.stringify({ scenario: kind, statuses: statuses.slice(-16) }) + '\n', { mode: 0o600 });
  } finally {
    lines.close(); output.destroy();
    if (runtime) await runtime.close();
    server.closeAllConnections();
    await new Promise(resolve => server.close(resolve));
    await fs.rm(directory, { recursive: true, force: true });
  }
});

for (const withTools of [false, true]) test(`real Pi completes a model turn through fixed Unix socket (tools=${withTools})`, { timeout: 20000 }, async () => {
  const cli = await pinnedTestCli();
  const directory = await fs.mkdtemp(path.join(os.tmpdir(), 'pi-bridge-'));
  const token = 'fixture_token_12345678901234567890';
  await fs.writeFile(path.join(directory, 'manifest.json'), JSON.stringify({ model: { name: 'test-model', token }, ...(withTools ? { tools: { token, names: ['resource_read'] } } : {}) }));
  let calls = 0;
  let toolCalls = 0;
  const mcp = http.createServer((req, res) => {
    assert.equal(req.headers.authorization, 'Bearer ' + token);
    if (req.method !== 'POST') { res.writeHead(405); res.end(); return; }
    let body = ''; req.on('data', b => { body += b; });
    req.on('end', () => {
      const r = JSON.parse(body);
      if (!r.id) { res.writeHead(204); res.end(); return; }
      let result;
      if (r.method === 'initialize') result = { protocolVersion: '2025-03-26', capabilities: { tools: {} }, serverInfo: { name: 'fixture', version: '1' } };
      else if (r.method === 'tools/list') result = { tools: [{ name: 'resource_read', description: 'Read frozen evidence', inputSchema: { type: 'object', properties: { ref: { type: 'string' } }, required: ['ref'] } }] };
      else if (r.method === 'tools/call') { assert.equal(r.params.name, 'resource_read'); toolCalls++; result = { content: [{ type: 'text', text: 'tool-evidence' }] }; }
      else result = {};
      res.writeHead(200, { 'Content-Type': 'application/json' }); res.end(JSON.stringify({ jsonrpc: '2.0', id: r.id, result }));
    });
  });
  if (withTools) await new Promise(resolve => mcp.listen(path.join(directory, 'mcp.sock'), resolve));
  const upstream = http.createServer((req, res) => {
    assert.equal(req.url, '/v1/chat/completions');
    assert.equal(req.headers.authorization, 'Bearer ' + token);
    let body = '';
    req.on('data', b => { body += b; });
    req.on('end', () => {
      assert.equal(JSON.parse(body).model, 'test-model'); calls++;
      if (withTools && calls === 2) assert.ok(body.includes('tool-evidence'));
      res.writeHead(200, { 'Content-Type': 'text/event-stream' });
      for (const chunk of [
        ...(withTools && calls === 1 ? [
          { delta: { role: 'assistant', tool_calls: [{ index: 0, id: 'read1', type: 'function', function: { name: 'mcp__streamagent__resource_read', arguments: '{\"ref\":\"fixture\"}' } }] }, finish_reason: null },
          { delta: {}, finish_reason: 'tool_calls' },
        ] : [
          { delta: { role: 'assistant', content: 'container-model-ok' }, finish_reason: null },
          { delta: {}, finish_reason: 'stop' },
        ]),
      ]) res.write('data: ' + JSON.stringify({ id: 'fixture', object: 'chat.completion.chunk', model: 'test-model',
        choices: [{ index: 0, ...chunk }] }) + '\n\n');
      res.end('data: [DONE]\n\n');
    });
  });
  await new Promise(resolve => upstream.listen(path.join(directory, 'model.sock'), resolve));
  let runtime;
  const statuses = [];
  try {
    runtime = await startContainerPi(directory, cli, record => statuses.push(record));
    runtime.child.stderr.resume();
    const records = readline.createInterface({ input: runtime.child.stdout });
    runtime.child.stdin.write('{"id":"probe","type":"get_state"}\n');
    let answer = '';
    let settled = false;
    for await (const line of records) {
      const record = JSON.parse(line);
      if (record.id === 'probe') runtime.child.stdin.write('{"id":"prompt","type":"prompt","message":"Say container-model-ok"}\n');
      if (record.type === 'message_end' && record.message?.role === 'assistant')
        answer = record.message.content.filter(p => p.type === 'text').map(p => p.text).join('');
      if (record.type === 'agent_settled') { settled = true; break; }
    }
    assert.equal(settled, true); assert.equal(answer, 'container-model-ok'); assert.equal(calls, withTools ? 2 : 1); assert.equal(toolCalls, withTools ? 1 : 0);
    assert.ok(statuses.length > 0);
    assert.ok(statuses.every(record => record.status === 200 && record.peer === 'model_bridge'));
  } finally {
    if (runtime) await runtime.close();
    await new Promise(resolve => upstream.close(resolve));
    if (withTools) await new Promise(resolve => mcp.close(resolve));
    await fs.rm(directory, { recursive: true, force: true });
  }
});

test('manifest cannot introduce provider URLs or unauthorized tools', async () => {
  const directory = await fs.mkdtemp(path.join(os.tmpdir(), 'pi-invalid-'));
  try {
    const model = { name: 'test-model', token: 'fixture_token_12345678901234567890' };
    for (const manifest of [ { model: { ...model, baseUrl: 'https://example.com' } },
      { model, tools: { token: model.token, names: ['shell_execute'] } } ]) {
      await fs.writeFile(path.join(directory, 'manifest.json'), JSON.stringify(manifest));
      await assert.rejects(startContainerPi(directory));
    }
  } finally { await fs.rm(directory, { recursive: true, force: true }); }
});
