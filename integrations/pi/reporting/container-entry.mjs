import fs from 'node:fs/promises';
import { createHash } from 'node:crypto';
import path from 'node:path';
import os from 'node:os';
import { spawn } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { openSocketRelay } from './socket-relay.mjs';
import { diagnosticOutput } from './diagnostic-output.mjs';

const PLUGIN = fileURLToPath(new URL('./observability.mjs', import.meta.url));
const PLUGIN_SHA = 'b526ad57552f11133b76cabce52c9883158098e7792d1d11983ae4f6ecc19699';
const CLI = '/opt/pi/node_modules/@earendil-works/pi-coding-agent/dist/bundle/cli.js';
const allowed = new Set(['resource_list', 'resource_read', 'resource_search', 'resource_diff']);
function exact(value, keys) {
  if (!value || typeof value !== 'object' || Array.isArray(value)
      || Object.keys(value).some(key => !keys.includes(key))) throw new Error('Invalid channel manifest');
}
function token(value) {
  if (typeof value !== 'string' || !/^[A-Za-z0-9_-]{20,200}$/.test(value)) throw new Error('Invalid channel token');
}

export async function startContainerPi(directory, cli = CLI, onStatus) {
  // Deployment integrity failure is fatal before Pi starts; telemetry availability is best effort.
  if (createHash('sha256').update(await fs.readFile(PLUGIN)).digest('hex') !== PLUGIN_SHA)
    throw new Error('Fixed Pi reporting extension integrity failure');
  // directory and cli are deployment/test-owned, never model or request arguments.
  const stat = await fs.lstat(directory);
  if (!stat.isDirectory() || stat.isSymbolicLink()) throw new Error('Invalid channel directory');
  const bytes = await fs.readFile(path.join(directory, 'manifest.json'));
  if (bytes.length > 16384) throw new Error('Channel manifest exceeds limit');
  const manifest = JSON.parse(bytes.toString('utf8'));
  exact(manifest, ['model', 'tools']); exact(manifest.model, ['name', 'token']);
  token(manifest.model.token);
  if (typeof manifest.model.name !== 'string'
      || !/^[A-Za-z0-9][A-Za-z0-9_./:@+\-]{0,199}$/.test(manifest.model.name)) throw new Error('Invalid model');
  if (manifest.tools !== undefined) {
    exact(manifest.tools, ['token', 'names']); token(manifest.tools.token);
    if (!Array.isArray(manifest.tools.names) || manifest.tools.names.length > 4
        || manifest.tools.names.length === 0 || new Set(manifest.tools.names).size !== manifest.tools.names.length
        || manifest.tools.names.some(name => !allowed.has(name))) throw new Error('Invalid tools');
  }
  const home = await fs.mkdtemp(path.join(os.tmpdir(), 'pi-channel-'));
  await fs.chmod(home, 0o700);
  const agent = path.join(home, 'agent');
  await fs.mkdir(agent, { mode: 0o700 });
  const relays = [];
  let child;
  let cleaned = false;
  const cleanup = async () => {
    if (cleaned) return;
    cleaned = true;
    await Promise.all(relays.map(relay => relay.close()));
    await fs.rm(home, { recursive: true, force: true });
  };
  try {
    const model = await openSocketRelay(path.join(directory, 'model.sock'), onStatus); relays.push(model);
    await fs.writeFile(path.join(agent, 'models.json'), JSON.stringify({ providers: {
      'stream-agent': { baseUrl: model.baseUrl + '/v1', api: 'openai-completions',
        apiKey: manifest.model.token, models: [{ id: manifest.model.name }] },
    } }), { mode: 0o600 });
    const args = [cli, '--mode', 'rpc', '--no-session', '--no-tools', '--no-extensions',
      '-e', PLUGIN, '--no-skills', '--no-prompt-templates', '--no-context-files', '--no-themes',
      '--provider', 'stream-agent', '--model', manifest.model.name];
    if (manifest.tools) {
      const tools = await openSocketRelay(path.join(directory, 'mcp.sock')); relays.push(tools);
      await fs.writeFile(path.join(agent, 'mcp.json'), JSON.stringify({ autoEnableCodemode: false,
        mcpServers: { streamagent: { url: tools.baseUrl + '/mcp',
          headers: { Authorization: 'Bearer ' + manifest.tools.token }, exposure: 'direct' } },
      }), { mode: 0o600 });
      args.push('-e', 'builtin:mcp', '--tools', manifest.tools.names.map(name => 'mcp__streamagent__' + name).join(','));
    } else args.push('--no-mcp');
    const system = path.join(directory, 'system-prompt.txt');
    try {
      const info = await fs.lstat(system);
      if (!info.isFile() || info.isSymbolicLink() || info.size > 262144) throw new Error('Invalid system prompt');
      args.push('--system-prompt', system);
    } catch (error) { if (error.code !== 'ENOENT') throw error; }
    child = spawn(process.execPath, args, { cwd: home, stdio: ['pipe', 'pipe', 'pipe'],
      env: { HOME: home, PI_CODING_AGENT_DIR: agent, PI_OFFLINE: '1',
        SA_PI_OBSERVABILITY_SOCKET: path.join(directory, 'o.sock'),
        SA_PI_OBSERVABILITY_TOOLS: manifest.tools?.names.join(',') ?? '' } });
    child.once('exit', () => { void cleanup(); });
    child.once('error', () => { void cleanup(); });
    return { child, close: async () => {
      if (child.exitCode === null && child.signalCode === null) {
        const exited = new Promise(resolve => child.once('exit', resolve));
        child.kill('SIGKILL'); await exited;
      }
      await cleanup();
    } };
  } catch (error) { await cleanup(); throw error; }
}

if (process.argv[1] && fileURLToPath(import.meta.url) === path.resolve(process.argv[1])) {
  let runtime;
  try {
    const output = diagnosticOutput(process.stdout);
    runtime = await startContainerPi('/run/streamagent', CLI,
      record => output.status(record));
    process.stdin.pipe(runtime.child.stdin);
    // Serialize complete lines so relay metadata never interleaves with a partial RPC frame.
    runtime.child.stdout.on('data', bytes => output.data(bytes));
    // Drain, but do not publish raw child diagnostics or configuration.
    runtime.child.stderr.resume();
    const stop = () => { void runtime.close().finally(() => process.exit(0)); };
    process.on('SIGTERM', stop); process.on('SIGINT', stop);
    runtime.child.once('exit', (code, signal) => { process.exitCode = signal ? 1 : (code ?? 1); });
  } catch {
    process.stderr.write('Pi channel startup failed\n'); process.exitCode = 1;
  }
}
