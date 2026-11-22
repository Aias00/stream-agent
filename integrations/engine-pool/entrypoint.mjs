// Fixed reviewed container entrypoint. Startup file is Java-owned; control cannot override it.
import fs from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { createSupervisor } from './supervisor.mjs';
const root = process.argv[2];
if (!path.isAbsolute(root ?? '')) throw new Error('ROOT');
const bytes = await fs.readFile(path.join(root, 'startup.json'));
if (bytes.length > 8192) throw new Error('STARTUP_LIMIT');
const c = JSON.parse(bytes);
if (c.enabled !== true || c.engine !== 'pi@1.5.2' || c.resourceClass !== 'experimental-1g-v1'
  || ![c.node, c.bridgeScript, c.runtimeModule].every(p => typeof p === 'string' && path.isAbsolute(p))) throw new Error('STARTUP_CONFIG');
const worker = fileURLToPath(new URL('./acp-worker.mjs', import.meta.url));
await createSupervisor({ enabled: true, root, hostId: c.hostId, hostGeneration: c.hostGeneration,
  partition: c.partition, maxSlots: c.maxSlots, idleMs: c.idleMs, maxAgeMs: c.maxAgeMs, maxTasks: c.maxTasks,
  dedicatedNamespace: true,
  buildLaunch: () => ({ command: [c.node, worker], env: { PATH: '/usr/local/bin:/usr/bin:/bin',
    SA_POOL_BRIDGE: c.bridgeScript, ACPX_RUNTIME_MODULE: c.runtimeModule, PI_OFFLINE: '1',
    NO_UPDATE_NOTIFIER: '1', DISABLE_TELEMETRY: '1' } }),
});
