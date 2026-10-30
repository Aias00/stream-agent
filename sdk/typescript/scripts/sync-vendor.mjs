import { createHash } from 'node:crypto';
import { spawnSync } from 'node:child_process';
import { readFile, readdir, mkdir, copyFile, writeFile, mkdtemp, rm } from 'node:fs/promises';
import { dirname, join, resolve, isAbsolute } from 'node:path';
import { tmpdir } from 'node:os';
import { fileURLToPath } from 'node:url';
const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const target = process.argv[2];
if (!target || !isAbsolute(target)) throw new Error('Pass an explicit absolute vendor directory');
const pkg = JSON.parse(await readFile(join(root, 'package.json'), 'utf8'));
async function sourceDigest() {
 const files = ['package.json', 'package-lock.json', 'tsconfig.json', 'README.md'];
 async function walk(dir) { for (const entry of await readdir(join(root, dir), { withFileTypes: true })) { const name = dir + '/' + entry.name; if (entry.isDirectory()) await walk(name); else files.push(name); } }
 await walk('src'); await walk('scripts');
 const digest = createHash('sha256');
 for (const path of files.sort()) digest.update(path).update('\0').update(await readFile(join(root, path))).update('\0');
 return { sha256: digest.digest('hex'), files };
}
const source = await sourceDigest();
const temp = await mkdtemp(join(tmpdir(), 'stream-agent-sdk-pack-'));
try {
 const result = spawnSync('npm', ['pack', '--json', '--pack-destination', temp], { cwd: root, encoding: 'utf8' });
 if (result.status !== 0) { process.stderr.write(result.stderr); throw new Error('npm pack failed'); }
 const after = await sourceDigest();
 if (after.sha256 !== source.sha256 || JSON.stringify(after.files) !== JSON.stringify(source.files)) throw new Error('SDK source changed while packing; artifact not installed');
 const artifact = `${pkg.name.replace('@', '').replace('/', '-')}-${pkg.version}.tgz`;
 const bytes = await readFile(join(temp, artifact));
 const manifest = { package: pkg.name, version: pkg.version, protocol: 'v1', node: pkg.engines.node, artifact, sha256: createHash('sha256').update(bytes).digest('hex'), source_sha256: source.sha256, source_files: source.files };
 await mkdir(target, { recursive: true }); await copyFile(join(temp, artifact), join(target, artifact));
 await writeFile(join(target, 'manifest.json'), JSON.stringify(manifest, null, 2) + '\n');
 process.stdout.write(JSON.stringify(manifest, null, 2) + '\n');
} finally { await rm(temp, { recursive: true, force: true }); }
