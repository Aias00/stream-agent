#!/usr/bin/env python3
"""Inspect two complete source builds; never open a deployed product artifact."""
import argparse
import hashlib
import os
import pathlib
import re
import shutil
import subprocess
import zipfile
from evidence import ROOT, HERE, JDK, BASE, require, sha, read, save, run, pin, git

ASM = pathlib.Path('/Volumes/data/.stream-agent-runtime/maven-repository/org/ow2/asm')
ASM_JARS = [ASM / a / v / (a + '-' + v + '.jar') for a, v in
            [('asm', '9.9.1'), ('asm-tree', '9.9'), ('asm-util', '9.9.1')]]


def jar_entries(path):
    with zipfile.ZipFile(path) as z:
        require(len(z.namelist()) == len(set(z.namelist())), 'duplicate ZIP entry')
        return {n: hashlib.sha256(z.read(n)).hexdigest() for n in z.namelist() if not n.endswith('/')}


def artifact(build):
    receipt = read(build / 'build-receipt.json')
    jars = [pathlib.Path(p) for p in receipt['artifacts'] if not p.endswith('.original')]
    require(len(jars) == 1, 'one full role artifact required')
    require(sha(jars[0]) == receipt['artifacts'][str(jars[0])], 'artifact binding')
    return jars[0]


def audit(source, out, tool, cp):
    run([JDK / 'bin/java', '-cp', str(tool) + os.pathsep + cp,
         'ClassAudit', source, out], out.parent / (out.name + '.log'))
    return {str(p.relative_to(out)).removesuffix('.asm'): sha(p) for p in out.rglob('*.asm')}


def compare(base, candidate, destination):
    destination.mkdir(parents=True, exist_ok=False)
    tool = destination / 'tool'
    tool.mkdir()
    shutil.copyfile(HERE / 'ClassAudit.java.in', tool / 'ClassAudit.java')
    cp = os.pathsep.join(map(str, ASM_JARS))
    run([JDK / 'bin/javac', '--release', '21', '-cp', cp, '-d', tool,
         tool / 'ClassAudit.java'], destination / 'compile-audit.log')
    before, after = artifact(base), artifact(candidate)
    be, ae = jar_entries(before), jar_entries(after)
    bc = audit(before, destination / 'base-asm', tool, cp)
    ac = audit(after, destination / 'candidate-asm', tool, cp)
    changed = {n for n in set(bc) | set(ac) if bc.get(n) != ac.get(n)}
    sources = set(git('diff', '--name-only', BASE, '--', 'src/main/java').splitlines())
    allowed = {p.removeprefix('src/main/java/').removesuffix('.java') for p in sources}
    require(changed, 'empty repair delta')
    require(not (set(bc) - set(ac)), 'removed product classes')
    for name in changed:
        require(name.removesuffix('.class').split('$')[0] in allowed,
                'unrelated class change: ' + name)
    resource_changes = {n for n in set(be) | set(ae)
                        if not n.endswith('.class') and be.get(n) != ae.get(n)}
    require(not resource_changes, 'unrelated resource/library changes: ' + repr(resource_changes))
    # All public/protected members of existing classes must remain callable.
    api = {}
    for name in sorted(changed & set(bc)):
        klass = name.removesuffix('.class').replace('/', '.')
        outputs = []
        for label, build in [('base', base), ('candidate', candidate)]:
            result = subprocess.check_output([str(JDK / 'bin/javap'), '-protected', '-s',
                       '-classpath', str(build / 'build/classes'), klass], text=True)
            (destination / (label + '-' + klass + '.api')).write_text(result)
            outputs.append(result)
        def members(text):
            return {line.strip() for line in text.splitlines() if line.startswith('  ')
                    and not line.strip().startswith('descriptor:')}
        require(members(outputs[0]) <= members(outputs[1]), 'binary member removal: ' + klass)
        api[klass] = {'before': hashlib.sha256(outputs[0].encode()).hexdigest(),
                      'after': hashlib.sha256(outputs[1].encode()).hexdigest()}
    # Resolve every product dependency with the role's pinned runtime/support classpath.
    deps = (candidate / 'runtime-classpath.txt').read_text().strip()
    command = run([JDK / 'bin/jdeps', '--multi-release', '21', '--missing-deps',
                   '--class-path', deps, candidate / 'build/classes'], destination / 'jdeps.log')
    require(not (destination / 'jdeps.log').read_text().strip(), 'unresolved product dependencies')
    with zipfile.ZipFile(after) as z:
        for name in ac:
            raw = z.read('BOOT-INF/classes/' + name)
            require(int.from_bytes(raw[6:8], 'big') == 65, 'non-JDK21 product class: ' + name)
    result = {'baseline_commit': BASE, 'baseline_build': pin(base / 'build-receipt.json'),
              'candidate_build': pin(candidate / 'build-receipt.json'),
              'baseline_artifact': pin(before), 'candidate_artifact': pin(after),
              'baseline_entries': be, 'candidate_entries': ae,
              'baseline_classes': bc, 'candidate_classes': ac,
              'changed_classes': sorted(changed), 'public_apis': api,
              'audit_source': pin(HERE / 'ClassAudit.java.in'),
              'audit_libraries': [pin(p) for p in ASM_JARS], 'dependency_check': command,
              'normalization': 'ASM source/line/local debug omitted; instructions, frames, annotations, reflective parameters retained',
              'source_only_baseline': True}
    save(destination / 'classdelta.json', result)
    return destination / 'classdelta.json'


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--role', choices=['java', 'runtime'], required=True)
    parser.add_argument('--candidate-root', type=pathlib.Path, required=True)
    parser.add_argument('--output', type=pathlib.Path, required=True)
    args = parser.parse_args()
    print(compare(ROOT / 'target/pr-review-baseline-source/target' / args.role,
                  args.candidate_root / args.role, args.output))
