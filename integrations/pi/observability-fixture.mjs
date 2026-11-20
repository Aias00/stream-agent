// Offline test fixture only. Never used by deployment entry; no real provider/credentials.
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import http from 'node:http';
import net from 'node:net';
import readline from 'node:readline';
import { createHash } from 'node:crypto';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { startContainerPi as baseline } from './container/container-entry.mjs';
import { startContainerPi as reporting } from './reporting/container-entry.mjs';
const CLI_SHA256 = 'e79626f2dd6f94aa45d30f3fa63cd84319a6eefcd150b353cfaf274366926774';
export const CLI = process.env.PI_TEST_CLI ?? fileURLToPath(new URL('./node_modules/@earendil-works/pi-coding-agent/dist/bundle/cli.js', import.meta.url));
export async function pinned() {
  const pkg = JSON.parse(await fs.readFile(path.resolve(path.dirname(CLI), '../../package.json')));
  assert.equal(pkg.name, '@earendil-works/pi-coding-agent'); assert.equal(pkg.version, '1.5.2');
  assert.equal(execFileSync(process.execPath, [CLI, '--version'], { encoding: 'utf8', timeout: 10000 }).trim(), '1.5.2');
  const cliSha = createHash('sha256').update(await fs.readFile(CLI)).digest('hex');
  assert.equal(cliSha, CLI_SHA256, 'actual bundled CLI source differs from pinned1.5.2');
  return { version: pkg.version, cli_sha256: cliSha };
}
const TOKEN = 'fixture_token_12345678901234567890';
export async function scenario({ enabled = true, kind = 'tool', directory, externalTools, collect = true, stall = false, captureRpc = false } = {}) {
  const owned = !directory;
  directory ??= await fs.mkdtemp(path.join(os.tmpdir(), 'po-'));
  await fs.chmod(directory, 0o700);
  let calls = 0, tools = 0, runtime;
  const observations = [], connections = new Set();
  const collector = net.createServer(socket => {
    connections.add(socket); socket.on('close', () => connections.delete(socket));
    if (stall) { socket.pause(); return; }
    let line = ''; socket.on('data', b => {
      line += b; assert.ok(line.length < 65536);
      const lines = line.split('\n'); line = lines.pop();
      for (const item of lines) if (item) observations.push(JSON.parse(item));
    });
  });
  if (collect) await new Promise(resolve => collector.listen(path.join(directory, 'o.sock'), resolve));
  const usesTools = ['tool', 'failure', 'denied', 'malicious_id'].includes(kind);
  await fs.writeFile(path.join(directory, 'manifest.json'), JSON.stringify({ model: { name: 'test-model', token: TOKEN },
    ...(usesTools ? { tools: { token: externalTools?.token ?? TOKEN, names: ['resource_read'] } } : {}) }));
  const mcp = http.createServer((req, res) => {
    assert.equal(req.headers.authorization, 'Bearer ' + TOKEN);
    if (req.method !== 'POST') { res.writeHead(405); res.end(); return; }
    let body = ''; req.on('data', b => { body += b; });
    req.on('end', () => {
      const r = JSON.parse(body);
      if (!r.id) { res.writeHead(204); res.end(); return; }
      let result;
      if (r.method === 'initialize') result = { protocolVersion: '2025-03-26', capabilities: { tools: {} }, serverInfo: { name: 'fixture', version: '1' } };
      else if (r.method === 'tools/list') result = { tools: [{ name: 'resource_read', description: 'offline frozen tool', inputSchema: { type: 'object', properties: { ref: { type: 'string' } }, required: ['ref'] } }] };
      else if (r.method === 'tools/call') { tools++; result = { isError: kind === 'failure', content: [{ type: 'text', text: kind === 'failure' ? 'PRIVATE_FAILURE_MUST_NOT_REPORT' : 'PRIVATE_FILE_MUST_NOT_REPORT' }] }; }
      else result = {};
      res.writeHead(200, { 'content-type': 'application/json' }); res.end(JSON.stringify({ jsonrpc: '2.0', id: r.id, result }));
    });
  });
  if (usesTools && !externalTools) await new Promise(resolve => mcp.listen(path.join(directory, 'mcp.sock'), resolve));
  const upstream = http.createServer((req, res) => {
    let body = ''; req.on('data', b => { body += b; });
    req.on('end', () => {
      calls++;
      res.writeHead(200, { 'content-type': 'text/event-stream' });
      if (kind === 'cancel') { res.flushHeaders(); return; }
      const chunks = usesTools && calls === 1 ? [
        { delta: { role: 'assistant', tool_calls: [{ index: 0, id: kind === 'malicious_id' ? 'PRIVATE_ID_' + 'x'.repeat(2048) : 'sdk_call_1', type: 'function', function: {
          name: kind === 'denied' ? 'bash' : 'mcp__streamagent__resource_read', arguments: '{"ref":"PRIVATE_ARGUMENT_MUST_NOT_REPORT"}' } }] }, finish_reason: null },
        { delta: {}, finish_reason: 'tool_calls' },
      ] : [{ delta: { role: 'assistant', content: 'PRIVATE_ANSWER_MUST_NOT_REPORT' }, finish_reason: null }, { delta: {}, finish_reason: 'stop' }];
      for (const chunk of chunks) res.write('data: ' + JSON.stringify({ id: 'fixture', object: 'chat.completion.chunk', model: 'test-model', choices: [{ index: 0, ...chunk }] }) + '\n\n');
      res.end('data: [DONE]\n\n');
    });
  });
  await new Promise(resolve => upstream.listen(path.join(directory, 'model.sock'), resolve));
  const rpc = []; let aborted = false, settled = false;
  try {
    runtime = await (enabled ? reporting : baseline)(directory, CLI);
    let runtimeFailure = 'unknown';
    runtime.child.stderr.on('data', bytes => {
      const text = bytes.toString();
      if (/pthread_create|uv_thread_create|Resource temporarily unavailable/.test(text)) runtimeFailure = 'thread_capacity';
      else if (/heap out of memory/.test(text)) runtimeFailure = 'heap_limit';
    });
    runtime.child.stdin.on('error', () => {});
    const lines = readline.createInterface({ input: runtime.child.stdout });
    runtime.child.stdin.write('{"id":"probe","type":"get_state"}\n');
    const timeout = setTimeout(() => runtime.child.kill('SIGKILL'), 15000);
    try {
      for await (const line of lines) {
        const r = JSON.parse(line); rpc.push(r);
        if (r.id === 'probe') runtime.child.stdin.write('{"id":"prompt","type":"prompt","message":"PRIVATE_PROMPT_MUST_NOT_REPORT"}\n');
        if (kind === 'cancel' && r.type === 'message_start' && r.message?.role === 'assistant') {
          runtime.child.stdin.write('{"id":"abort","type":"abort"}\n'); aborted = true;
        }
        // Provider headers are not necessarily surfaced as an assistant start. Fixed timeout abort is fixture-only.
        if (kind === 'cancel' && r.id === 'prompt') setTimeout(() => { if (!aborted) { aborted = true; runtime.child.stdin.write('{"id":"abort","type":"abort"}\n'); } }, 150);
        if (r.type === 'agent_settled') { settled = true; break; }
      }
      assert.equal(settled, true, `SDK settlement missing: ${runtimeFailure}; exit=${runtime.child.exitCode}; signal=${runtime.child.signalCode}`);
      // Bounded plugin end flush occurs outside every SDK hook.
      await new Promise(resolve => setTimeout(resolve, 130));
    } finally { clearTimeout(timeout); lines.close(); }
    const assistants = rpc.filter(x => x.type === 'message_end' && x.message?.role === 'assistant');
    const result = { kind, settled, aborted, calls, tools, stop: assistants.at(-1)?.message.stopReason ?? null,
      answer: assistants.at(-1)?.message.content.filter(x => x.type === 'text').map(x => x.text).join('') ?? '',
      permission_tools: rpc.find(x => x.id === 'probe')?.data?.tools ?? null,
      tool_starts: rpc.filter(x => x.type === 'tool_execution_start').length,
      tool_ends: rpc.filter(x => x.type === 'tool_execution_end').length,
      observations, ...(captureRpc ? { protocol_records: rpc } : {}) };
    return result;
  } finally {
    if (runtime) await runtime.close();
    for (const s of connections) s.destroy();
    if (collect) await new Promise(resolve => collector.close(resolve));
    upstream.closeAllConnections(); await new Promise(resolve => upstream.close(resolve));
    if (usesTools && !externalTools) { mcp.closeAllConnections(); await new Promise(resolve => mcp.close(resolve)); }
    if (owned) await fs.rm(directory, { recursive: true, force: true });
  }
}
if (process.argv[1] && fileURLToPath(import.meta.url) === path.resolve(process.argv[1])) {
  await pinned();
  const r = await scenario({ directory: process.argv[2], kind: process.argv[3] ?? 'tool', collect: false,
    externalTools: process.argv[4] ? { token: process.argv[4] } : undefined, captureRpc: process.env.PI_FIXTURE_PROTOCOL_CAPTURE === '1' });
  // No raw SDK content in receipts, even synthetic fixture content.
  console.log(JSON.stringify({ kind: r.kind, settled: r.settled, calls: r.calls, tool_starts: r.tool_starts, tool_ends: r.tool_ends, stop: r.stop, ...(r.protocol_records ? { protocol_records: r.protocol_records } : {}) }));
}
