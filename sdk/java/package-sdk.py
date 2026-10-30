#!/usr/bin/env python3
"""Package an explicitly built SDK artifact with reproducible source and artifact SHA256 receipts."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import subprocess

parser = argparse.ArgumentParser()
parser.add_argument('--output', type=Path, required=True)
parser.add_argument('--maven', default='mvn', help='Explicit Maven executable; JAVA_HOME selects Java 21+')
args = parser.parse_args()
root = Path(__file__).resolve().parent
version = '0.1.0'
jar = root / 'target' / f'stream-agent-java-sdk-{version}.jar'
files = sorted([root / 'pom.xml', *(root / 'src/main').rglob('*.java')])
source_files = {str(p.relative_to(root)): hashlib.sha256(p.read_bytes()).hexdigest() for p in files}
source_hash = hashlib.sha256(json.dumps(source_files, sort_keys=True, separators=(',', ':')).encode()).hexdigest()
# Rebuild from these sources before issuing a provenance receipt; never attest an old target JAR.
subprocess.run([args.maven, '-B', '-f', str(root / 'pom.xml'), 'clean', 'verify'], check=True)
if any(hashlib.sha256((root / path).read_bytes()).hexdigest() != digest for path, digest in source_files.items()):
    parser.error('SDK source changed during packaging; no provenance receipt issued')
args.output.mkdir(parents=True, exist_ok=True)
manifest = {'format_version': 1, 'coordinates': f'org.streamagent:stream-agent-java-sdk:{version}',
            'version': version, 'source_sha256': source_hash, 'source_files': source_files, 'files': {}}
for original, name in [(jar, jar.name), (root / 'pom.xml', 'pom.xml')]:
    target = args.output / name
    shutil.copyfile(original, target)
    manifest['files'][name] = hashlib.sha256(target.read_bytes()).hexdigest()
(args.output / 'manifest.json').write_text(json.dumps(manifest, indent=2, sort_keys=True) + '\n')
print(f'Packaged {manifest["coordinates"]}; source SHA256 {source_hash}')
