// One trusted bridge per process group. No Pi SDK multiplexing, globals or private pi_event.
import { Transform } from 'node:stream';
import fs from 'node:fs/promises';
import net from 'node:net';
import path from 'node:path';
import { pathToFileURL } from 'node:url';
import { AcpFrames, FRAME_LIMIT } from './protocol.mjs';
const method = 'streamagent/acp-bridge';
export function bridgeEnvelopeStreams(prepare = value => value) {
  const decoder = new Transform({ transform(chunk, encoding, done) {
    try {
      const frame = JSON.parse(chunk.toString('utf8'));
      if (Object.keys(frame).sort().join() !== 'jsonrpc,method,params' || frame.jsonrpc !== '2.0'
        || frame.method !== method || !frame.params || typeof frame.params !== 'object' || Array.isArray(frame.params)) throw new Error('ACP_ENVELOPE');
      done(null, JSON.stringify(prepare(frame.params)) + '\n');
    } catch (error) { done(error); }
  } });
  let pending = Buffer.alloc(0);
  const encoder = new Transform({ transform(chunk, encoding, done) {
    try {
      let rest = chunk;
      while (rest.length) {
        const at = rest.indexOf(10), piece = at < 0 ? rest : rest.subarray(0, at);
        if (pending.length + piece.length > FRAME_LIMIT) throw new Error('ACP_FRAME_LIMIT');
        pending = Buffer.concat([pending, piece]);
        if (at < 0) break;
        const frame = { jsonrpc: '2.0', method, params: JSON.parse(pending.toString('utf8')) };
        const bytes = Buffer.from(JSON.stringify(frame) + '\n');
        if (bytes.length > FRAME_LIMIT) throw new Error('ACP_FRAME_LIMIT');
        this.push(bytes); pending = Buffer.alloc(0); rest = rest.subarray(at + 1);
      } done();
    } catch (error) { done(error); }
  }, flush(done) { done(pending.length ? new Error('ACP_TRUNCATED') : undefined); } });
  return { decoder, encoder };
}
// Fixed Unix peer, at most four loopback connections per per-run service; no caller URLs.
async function relay(socketPath) {
  const peers = new Set(); let count = 0;
  const server = net.createServer({ allowHalfOpen: true }, incoming => {
    if (count >= 4) { incoming.destroy(); return; }
    count++;
    const outgoing = net.createConnection({ path: socketPath, allowHalfOpen: true });
    peers.add(incoming); peers.add(outgoing); let released = false;
    const release = () => { incoming.destroy(); outgoing.destroy(); peers.delete(incoming); peers.delete(outgoing); if (!released) { released = true; count--; } };
    for (const socket of [incoming, outgoing]) { socket.on('error', release); socket.on('close', release); }
    const timeout = setTimeout(release, 3000); timeout.unref();
    outgoing.once('connect', () => clearTimeout(timeout)); outgoing.once('close', () => clearTimeout(timeout));
    incoming.pipe(outgoing); outgoing.pipe(incoming);
  });
  await new Promise((resolve, reject) => { server.once('error', reject); server.listen(0, '127.0.0.1', resolve); });
  return { baseUrl: `http://127.0.0.1:${server.address().port}` };
}
export async function main() {
  const { attachBridgeConnection } = await import(pathToFileURL(process.env.SA_POOL_BRIDGE).href);
  const channels = process.env.SA_POOL_CHANNELS;
  const manifestBytes = await fs.readFile(path.join(channels, 'manifest.json'));
  if (manifestBytes.length > 16384) throw new Error('MANIFEST_LIMIT');
  const manifest = JSON.parse(manifestBytes);
  const model = await relay(path.join(channels, 'model.sock'));
  const tools = manifest.tools ? await relay(path.join(channels, 'mcp.sock')) : null;
  const { decoder, encoder } = bridgeEnvelopeStreams(command => {
    if (command.type !== 'start') return command;
    if (command.agent !== 'pi' || command.model !== manifest.model.name || command.agentCommand
      || JSON.stringify(command.allowedTools) !== JSON.stringify(manifest.tools?.names ?? [])) throw new Error('START_AUTHORITY');
    // Every path, token, endpoint and environment is this lease's startup-owned value.
    const agentEnv = { PI_OFFLINE: '1', NO_UPDATE_NOTIFIER: '1', DISABLE_TELEMETRY: '1',
      HOME: process.env.HOME, TMPDIR: process.env.TMPDIR, XDG_CONFIG_HOME: process.env.XDG_CONFIG_HOME,
      XDG_STATE_HOME: process.env.XDG_STATE_HOME, STREAMAGENT_MODEL: manifest.model.name,
      OPENAI_BASE_URL: model.baseUrl + manifest.model.basePath, OPENAI_API_KEY: manifest.model.token };
    return { ...command, cwd: path.join(path.dirname(channels), 'workspace'), agentEnv,
      ...(tools ? { mcpServer: { url: tools.baseUrl + '/mcp', token: manifest.tools.token } } : {}) };
  });
  const frames = new AcpFrames();
  for (const stream of [frames, decoder, encoder]) stream.on('error', () => process.exit(1));
  process.stdin.pipe(frames).pipe(decoder); encoder.pipe(process.stdout);
  attachBridgeConnection(decoder, encoder, { runtimeModule: process.env.ACPX_RUNTIME_MODULE, processGroupCleanup: false });
}
if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) await main();
