// Collect the licenses of installed production dependencies without using the network.
// Usage: node scripts/collect-web-licenses.mjs [output-file]
import {existsSync, mkdirSync, readFileSync, readdirSync, statSync, writeFileSync} from 'node:fs';
import {dirname, relative, resolve} from 'node:path';
import {fileURLToPath} from 'node:url';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const output = process.argv[2]
  ? resolve(process.argv[2])
  : resolve(root, 'dist/third-party-notices.txt');
const lock = JSON.parse(readFileSync(resolve(root, 'package-lock.json'), 'utf8'));
if (!lock.packages) throw new Error('A package-lock.json with a packages map is required.');

const licenseName = /^(?:licen[cs]es?|copying|copyright|notice|unlicense)(?:[._ -].*)?$/i;

function licenseFiles(directory) {
  const files = [];
  function collect(path) {
    const info = statSync(path);
    if (info.isFile()) files.push(path);
    else if (info.isDirectory()) {
      for (const entry of readdirSync(path).sort()) collect(resolve(path, entry));
    }
  }
  for (const name of readdirSync(directory).filter(name => licenseName.test(name)).sort()) {
    collect(resolve(directory, name));
  }
  return files;
}

function metadata(value) {
  if (typeof value === 'string') return value;
  return value == null ? 'Not provided by the package' : JSON.stringify(value);
}

const sections = [];
let missingLicenses = 0;
for (const [location, entry] of Object.entries(lock.packages).sort(([left], [right]) => left.localeCompare(right, 'en'))) {
  if (!location || entry.dev || !location.includes('node_modules/')) continue;
  const directory = resolve(root, location);
  if (!existsSync(resolve(directory, 'package.json'))) {
    if (entry.optional) continue;
    throw new Error(`Production dependency is not installed: ${location}. Run npm ci before collecting licenses.`);
  }
  const manifest = JSON.parse(readFileSync(resolve(directory, 'package.json'), 'utf8'));
  const files = licenseFiles(directory);
  const lines = [
    '='.repeat(80),
    `${manifest.name || location} ${manifest.version || entry.version || '(version not provided)'}`,
    `Installed path: ${location}`,
    `Declared license: ${metadata(manifest.license || manifest.licenses || entry.license)}`,
    `Homepage: ${metadata(manifest.homepage)}`,
    `Repository: ${metadata(manifest.repository)}`,
    `Author: ${metadata(manifest.author)}`,
  ];
  if (!files.length) {
    missingLicenses++;
    lines.push('', 'No standard license file was included in this installed package.',
      'The package metadata above is retained for attribution and license review.');
  }
  for (const file of files) {
    lines.push('', `--- ${relative(directory, file)} ---`, '', readFileSync(file, 'utf8'));
  }
  sections.push(lines.join('\n'));
}
if (!sections.length) throw new Error('No installed production dependencies were found.');

sections.push(['OpenSuperAgent — adapted task detail composer',
  readFileSync(resolve(root,'vendor/opensuperagent/NOTICE'),'utf8'),
  readFileSync(resolve(root,'vendor/opensuperagent/LICENSE'),'utf8')].join('\n\n'));

sections.push(['assistant-ui — adapted ChatGPT page template',readFileSync(resolve(root,'vendor/assistant-ui-chatgpt/NOTICE'),'utf8'),readFileSync(resolve(root,'vendor/assistant-ui-chatgpt/LICENSE'),'utf8')].join('\n\n'));

sections.push(readFileSync(resolve(root,'THIRD_PARTY_NOTICES.md'),'utf8'));
for(const name of ['LICENSE','NOTICE','THIRD_PARTY_NOTICES.md']) sections.push(readFileSync(resolve(root,'vendor/nacos-arco-reference',name),'utf8'));
mkdirSync(dirname(output), {recursive: true});
writeFileSync(output, [
  'Stream Agent — third-party frontend notices',
  '',
  'Generated from the installed non-development packages recorded in package-lock.json.',
  'This inventory includes runtime dependencies that may be removed by bundler tree shaking.',
  'Original license files are reproduced below; each package retains its own license.',
  '',
  ...sections,
  '',
].join('\n'), 'utf8');
console.log(`Collected ${sections.length} frontend dependency notices into ${relative(root, output) || output}`);
if (missingLicenses) console.log(`${missingLicenses} packages supplied metadata without a standard license file.`);
