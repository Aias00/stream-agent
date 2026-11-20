#!/usr/bin/env python3
"""Check source layout and role dependencies without starting the application."""
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[1]
JAVA = ROOT / 'src/main/java'
BASE = JAVA / 'org/streamagent'
LAYERS = {'bootstrap', 'gateway', 'runtime', 'worker', 'domain', 'infrastructure'}
ROLES = {'gateway', 'runtime', 'worker'}
RETIRED = {'admin', 'context', 'deployment', 'durable', 'model', 'observability',
           'output', 'recovery', 'security', 'tools'}
errors = []
count = 0
for path in sorted(JAVA.rglob('*.java')):
    source = path.read_text()
    package = re.search(r'^package\s+([\w.]+);', source, re.M)
    if not package:
        errors.append(f'{path.relative_to(ROOT)}: missing package')
        continue
    package = package[1]
    if path.parent.relative_to(JAVA).as_posix() != package.replace('.', '/'):
        errors.append(f'{path.relative_to(ROOT)}: package does not match directory')
    for retired in RETIRED:
        if re.search(r'\borg\.streamagent\.' + retired + r'\.', source):
            errors.append(f'{path.relative_to(ROOT)}: reference to retired package {retired}')
    if not path.is_relative_to(BASE):
        continue  # Flyway migrations retain their discovery namespace db.migration.
    count += 1
    parts = package.split('.')
    if len(parts) == 2:
        if path.name != 'Application.java':
            errors.append(f'{path.name}: only the Boot discovery anchor belongs in the root package')
        continue
    layer = parts[2]
    if layer not in LAYERS:
        errors.append(f'{path.name}: unknown layer {layer}')
    references = set(re.findall(r'\borg\.streamagent\.(\w+)\.', source))
    forbidden = ROLES if layer in {'domain', 'infrastructure'} else ROLES - {layer} if layer in ROLES else set()
    for target in sorted(references & forbidden):
        errors.append(f'{path.relative_to(ROOT)}: {layer} must not depend directly on {target}')
    if layer in ROLES and 'org.streamagent.bootstrap.rpc.' in source:
        errors.append(f'{path.name}: role code must use the RPC contract rather than bootstrap assembly')
    if re.search(r'@(?:[\w.]+\.)?(?:RestController|Controller)\b', source):
        if layer != 'gateway':
            errors.append(f'{path.name}: business HTTP controllers belong in gateway')
        if not re.search(r'@(?:[\w.]+\.)?EnabledRole\("gateway"\)', source):
            errors.append(f'{path.name}: HTTP controllers must declare the gateway role')
    if layer == 'gateway' and re.search(r'@(?:[\w.]+\.)?EnabledRole\("(?:runtime|worker)"\)', source):
        errors.append(f'{path.name}: gateway component declares a different role')
    if layer == 'worker' and re.search(r'@(?:[\w.]+\.)?(?:Component|Service|Configuration)\b', source):
        if not re.search(r'@(?:[\w.]+\.)?EnabledRole\("worker"\)', source):
            errors.append(f'{path.name}: managed worker components must declare the worker role')
    if layer == 'worker' and re.search(r'@(?:[\w.]+\.)?EnabledRole\("(?:gateway|runtime)"\)', source):
        errors.append(f'{path.name}: worker component declares a different role')
    if re.search(r'\borg\.streamagent\.domain\.review\.', source):
        allowed_review_consumer = (
            package.startswith('org.streamagent.domain.review')
            or layer == 'gateway'
            or path.name == 'BrowserAuthorityMigration.java'
        )
        if not allowed_review_consumer:
            errors.append(f'{path.relative_to(ROOT)}: core package must not depend on domain.review')
if errors:
    print('\n'.join(errors), file=sys.stderr)
    sys.exit(1)
print(f'Backend package checks passed ({count} Java source files).')
