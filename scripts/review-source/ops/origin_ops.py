#!/usr/bin/env python3
"""New origin operation; old rollout modules supply primitives, never activation.

No import-time live access. --preflight reads current state under operations.lock.
--apply requires that exact fresh private preflight and a qualified native helper.
Cache diagnosis/unseal is a separate bounded operation while these roles are stopped.
"""
import argparse
import copy
import importlib.util
import os
import pathlib
import subprocess
import sys
import time
from evidence import ROOT, HERE, BASE, require, read, save, sha, digest, pin, git, DATA

ORIGIN = '01a1f801-4236-7f00-bdc4-6e21fde10ac4'
PRIMITIVES = DATA / 'origin-primitives.py'
# Historical live entrypoints still require their original origin identity and fresh
# externally supplied proofs. This reconciliation never invokes these entrypoints.
ROLES = ('java', 'runtime')


def load_primitives():
    require(not sys.flags.optimize, 'optimized Python disables historical helper guards')
    spec = importlib.util.spec_from_file_location('review_repair_primitives', PRIMITIVES)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def origin_only(session):
    require(session == ORIGIN and os.environ.get('CODEX_THREAD_ID') == ORIGIN,
            'execute only from verified origin session; never scheduler worker')


def desired_specs(current, stage):
    desired = copy.deepcopy(current)
    for role in ROLES:
        binds = desired[role]['HostConfig']['Binds']
        suffix = ':/private/artifacts/stream-agent.jar:ro'
        require(sum(x.endswith(suffix) for x in binds) == 1, 'unexpected artifact mount')
        for target in ('/private/pr-recovery/git-maintenance.sh', '/private/pr-recovery/git-supervisor'):
            require(not any(x.split(':')[1] == target for x in binds), 'existing nested helper mount: review drift')
        desired[role]['HostConfig']['Binds'] = [stage + '/roles/' + role + '.jar' + suffix
                if x.endswith(suffix) else x for x in binds] + [
                stage + '/helpers/git-maintenance.sh:/private/pr-recovery/git-maintenance.sh:ro',
                stage + '/helpers/git-supervisor:/private/pr-recovery/git-supervisor:ro']
    assert_delta(current, desired)
    return desired


def assert_delta(before, after):
    for role in before:
        if role not in ROLES:
            require(before[role] == after[role], 'unrelated service changed')
            continue
        expected = copy.deepcopy(before[role])
        expected['HostConfig']['Binds'] = after[role]['HostConfig']['Binds']
        require(expected == after[role], 'configuration/image/security/network/grant drift')
        original = before[role]['HostConfig']['Binds']
        actual = after[role]['HostConfig']['Binds']
        artifact = ':/private/artifacts/stream-agent.jar:ro'
        retained = [p for p in original if not p.endswith(artifact)]
        require(actual[:len(original)] == [p if not p.endswith(artifact) else
                actual[original.index(p)] for p in original], 'retained mount changed')
        require(all(p in actual for p in retained), 'retained mount removed')
        require(len(actual) == len(original) + 2, 'unexpected helper mount count')
        require(actual[-2].endswith(':/private/pr-recovery/git-maintenance.sh:ro')
                and actual[-1].endswith(':/private/pr-recovery/git-supervisor:ro'), 'helper mount drift')


def native_qualification(folder):
    result = read(folder / 'native-receipt.json')
    for name, h in result['files'].items():
        require(sha(folder / name) == h, 'native artifact receipt drift')
    for name, h in result['inputs'].items():
        require(sha(ROOT / 'scripts/review-source' / name) == h, 'native source drift')
    require(result['tests']['tests'] == 12 and not result['tests']['failures']
            and not result['tests']['errors'], 'native tests incomplete')
    require('statically linked' in (folder / 'elf.txt').read_text()
            and 'AArch64' in (folder / 'elf.txt').read_text(), 'helper ABI not qualified')
    require(sha(folder / 'git-supervisor') == result['binary_sha256'], 'helper binding')
    require(result['java_cleanup'] == {'os': 'Linux', 'tests': 30, 'succeeded': 30,
            'failed': 0, 'skipped': 0, 'aborted': 0}, 'native Java cleanup not qualified')
    return result


def immutable_helpers(hashes, spec):
    # The historical helper bind also contains the mutable Git cache. Its
    # markers/objects are separately verified by cache_guard and must not be
    # mistaken for immutable executable/configuration bytes after normal fetch.
    from cache_runner import source_for, CACHE, TOOLS
    tools = pathlib.PurePosixPath(source_for(spec, TOOLS))
    cache = pathlib.PurePosixPath(source_for(spec, CACHE))
    require(cache.is_relative_to(tools) and cache != tools, 'unproved helper/cache namespace')
    relative = cache.relative_to(tools)
    require('..' not in relative.parts, 'noncanonical helper/cache namespace')
    prefix = str(relative) + '/'
    require(all(not p.startswith('/') and '..' not in pathlib.PurePosixPath(p).parts for p in hashes), 'unsafe helper entry')
    return {p: h for p, h in hashes.items() if not p.startswith(prefix)}


def capture(o):
    specs = o.specs()
    o.retained_topology(specs)
    from cache_runner import source_for, CACHE, TOOLS
    cache, tools = source_for(specs['runtime'], CACHE), source_for(specs['runtime'], TOOLS)
    require(cache == source_for(specs['java'], CACHE) and tools == source_for(specs['java'], TOOLS), 'unshared host namespace')
    namespace = __import__('json').loads(subprocess.check_output(
        ['colima', 'ssh', '--', 'sudo', '-n', 'python3', '-c', (HERE / 'host_namespace.py').read_text(),
         '--cache', cache, '--tools', tools], timeout=30))
    return {'specs': specs, 'mounted': {r: o.mounted(r) for r in ROLES},
            'host_namespace': namespace,
            'helpers': {r: immutable_helpers(o.tree_hashes(r, '/private/pr-recovery'), specs[r]) for r in ROLES},
            'config': {r: o.tree_hashes(r, '/private/config') for r in ROLES},
            'schema': o.b.history(), 'protection': o.protection(),
            'primitive_sha256': sha(PRIMITIVES), 'at_ns': time.time_ns()}


def unchanged(o, baseline):
    now = capture(o)
    for name in ('specs', 'mounted', 'helpers', 'config', 'schema', 'primitive_sha256', 'host_namespace'):
        # Runtime State/health timestamps change; compare immutable spec and IDs.
        if name == 'specs':
            for role, spec in baseline[name].items():
                require(now[name][role]['Id'] == spec['Id'] and now[name][role]['State']['Running'], 'service identity drift')
                require(o.spec_digest(now[name][role]) == o.spec_digest(spec), 'service spec drift')
        else:
            require(now[name] == baseline[name], 'fresh preflight drift: ' + name)
    for key, value in baseline['protection'].items():
        if key != 'frozen_events':
            require(now['protection'][key] == value, 'protected ledger/config drift')
    return now


def copy_mounted_artifact(o, role, target):
    require(role in ROLES and not target.exists(), 'artifact comparison target/role')
    # docker cp can fail on an existing nested bind under a read-only root.
    # Export bytes through an existing disposable read-only helper instead.
    code = "import sys; sys.stdout.buffer.write(open('/private/artifacts/stream-agent.jar','rb').read())"
    with target.open('xb') as output:
        subprocess.run(['docker', 'run', '--rm', '--pull=never', '--network', 'none',
                        '--read-only', '--volumes-from', 'sa-mm-' + role + ':ro',
                        '--entrypoint', 'python3', o.b.PYTHON, '-c', code],
                       stdout=output, check=True, timeout=60)


def preflight(o, folder):
    folder.mkdir(mode=0o700, parents=True, exist_ok=False)
    version = subprocess.check_output(['colima', 'ssh', '--', 'sudo', '-n', 'python3', '--version'], timeout=30)
    match = __import__('re').search(rb'Python (\d+)\.(\d+)\.', version)
    require(match and tuple(map(int, match.groups())) >= (3, 9), 'existing VM host Python >=3.9 required; no package install or capability increase')
    baseline = capture(o)
    save(folder / 'baseline.private.json', baseline)
    (folder / 'baseline.private.json').chmod(0o600)
    # Read-only copies are ONLY comparison evidence; never inputs to a build.
    from qualify_artifacts import audit, ASM_JARS, jar_entries
    from evidence import JDK, run
    tool = folder / 'audit-tool'
    tool.mkdir()
    (tool / 'ClassAudit.java').write_bytes((HERE / 'ClassAudit.java.in').read_bytes())
    cp = os.pathsep.join(map(str, ASM_JARS))
    run([JDK / 'bin/javac', '--release', '21', '-cp', cp, '-d', tool, tool / 'ClassAudit.java'], folder / 'audit-compile.log')
    candidate = read(DATA / 'candidate.json')
    comparisons = {}
    for role in ROLES:
        live = folder / (role + '-mounted-comparison-only.jar')
        copy_mounted_artifact(o, role, live)
        require(sha(live) == baseline['mounted'][role], 'copy/mounted hash mismatch')
        actual = audit(live, folder / (role + '-live-asm'), tool, cp)
        expected = read(candidate['roles'][role]['classdelta']['path'])
        require(actual == expected['baseline_classes'], 'live classes differ from canonical baseline: requalify before deploying')
        entries = jar_entries(live)
        old = expected['baseline_entries']
        resources = {n: h for n, h in entries.items() if not n.endswith('.class')
                     and not n.endswith('/pom.xml')}
        require(resources == {n: h for n, h in old.items() if not n.endswith('.class')
                               and not n.endswith('/pom.xml')}, 'live resources/runtime libraries differ')
        comparisons[role] = {'mounted_sha256': sha(live), 'canonical_class_count': len(actual)}
    save(folder / 'baseline-comparison.json', comparisons)
    from observations import observe
    save(folder / 'before.private.json', observe(o))
    (folder / 'before.private.json').chmod(0o600)
    return baseline


def apply(o, folder, native):
    from verify_candidate import verify
    verify()
    candidate = read(DATA / 'candidate.json')
    require(git('branch', '--show-current') == 'fix/pr-review-source-and-context'
            and git('rev-parse', 'HEAD') != BASE and not git('status', '--porcelain', '--untracked-files=all'),
            'reviewed clean local repairbranch commit required before deployment')
    for path, expected in candidate['source_inputs'].items():
        raw = subprocess.check_output(['git', '-C', str(ROOT), 'show', 'HEAD:' + path])
        require(__import__('hashlib').sha256(raw).hexdigest() == expected, 'uncommitted/unreviewed candidate source')
    baseline = read(folder / 'baseline.private.json')
    require(time.time_ns() - baseline['at_ns'] < 30 * 60 * 10**9, 'preflight older than 30 minutes')
    unchanged(o, baseline)
    require(all('git-supervisor' not in baseline['helpers'][role] for role in ROLES),
            'preexisting helper mountpoint: review its ownership instead of overwriting')
    qualification = native_qualification(native)
    require(qualification['bundle_sha256'] == candidate['native_bundle']['sha256'], 'native Java fixture not bound to candidate')
    require(not (folder / 'activation.json').exists(), 'activation is immutable; verify existing result')
    stage = o.b.VM + '/java-consumer-replacement/pr-review-repair-' + str(time.time_ns())
    files = {'roles/' + role + '.jar': (pathlib.Path(candidate['roles'][role]['artifact']['path']).read_bytes(), False)
             for role in ROLES}
    files['helpers/git-supervisor'] = ((native / 'git-supervisor').read_bytes(), True)
    files['helpers/git-maintenance.sh'] = ((ROOT / 'scripts/review-source/git-maintenance.sh').read_bytes(), True)
    files['mountpoint/helper_mountpoint.py'] = ((HERE / 'helper_mountpoint.py').read_bytes(), False)
    o.h.reusable.e.vm_tree(stage, files)
    expected = {n: __import__('hashlib').sha256(body).hexdigest() for n, (body, _) in files.items()}
    # Existing helper creates exact immutable VM files. Check actual mounted bytes
    # before any role is stopped; no package pull/install or old activation.
    code = "import pathlib,hashlib,json; r=pathlib.Path('/stage'); print(json.dumps({str(p.relative_to(r)):hashlib.sha256(p.read_bytes()).hexdigest() for p in r.rglob('*') if p.is_file()},sort_keys=True))"
    actual = __import__('json').loads(o.b.docker('run', '--rm', '--pull=never', '--network', 'none', '--read-only',
                 '-v', stage + ':/stage:ro', '--entrypoint', 'python3', o.b.PYTHON, '-c', code))
    require(actual == expected, 'staging mismatch')
    from role_helper_probe import probe
    probe(o, baseline['specs'], stage, folder, qualification['binary_sha256'])
    desired = desired_specs(baseline['specs'], stage)
    save(folder / 'desired.private.json', desired)
    (folder / 'desired.private.json').chmod(0o600)
    with o.fence(300) as gate:
        unchanged(o, baseline)
        require(not any(o.activity().values()) and gate.poll() is None, 'not safely idle')
        o.h.reusable.graceful_stop(*ROLES)
        require(all(not o.b.info(r)['State']['Running'] for r in ROLES), 'role stop incomplete')
    require(int(o.b.sql("SELECT COUNT(*) FROM information_schema.processlist WHERE USER='stream_agent'").strip()) == 0, 'app writer still connected')
    frozen, ledger, protected = o.frozen_database(), o.ledger_snapshot(), o.protection()
    save(folder / 'frozen.private.json', frozen)
    save(folder / 'ledger.private.json', ledger)
    save(folder / 'protected.private.json', protected)
    from cache_runner import run_cache
    cache_receipts = run_cache(o, baseline, stage, folder)
    o.assert_frozen(frozen)
    o.assert_ledgers(ledger)
    require(o.protection() == protected, 'ledger changed while roles stopped')
    from cache_runner import source_for, TOOLS
    require(source_for(baseline['specs']['runtime'], TOOLS) == baseline['host_namespace']['tools_alias']
            == source_for(baseline['specs']['java'], TOOLS), 'unshared helper parent')
    parent = baseline['host_namespace']['tools']
    mountpoint = __import__('json').loads(subprocess.check_output(
        ['colima', 'ssh', '--', 'sudo', '-n', 'python3', stage + '/mountpoint/helper_mountpoint.py',
         '--directory', parent], timeout=30))
    save(folder / 'helper-mountpoint.private.json', mountpoint)
    (folder / 'helper-mountpoint.private.json').chmod(0o600)
    for role in ROLES:
        o.b.recreate(role, desired[role])
    for role in ROLES:
        require(o.tree_hashes(role, '/private/artifacts')['stream-agent.jar']
                == candidate['roles'][role]['artifact']['sha256'], 'stopped mounted artifact mismatch')
        helper = o.tree_hashes(role, '/private/pr-recovery')
        require(helper['git-supervisor'] == qualification['binary_sha256']
                and helper['git-maintenance.sh'] == expected['helpers/git-maintenance.sh'], 'paired helper mount mismatch')
    with o.fence(60):
        for role in ROLES:
            o.b.docker('start', 'sa-mm-' + role)
        o.b.health()
        o.prior.prior.health()
        o.unchanged_specs(o.specs(), desired)
        o.retained_topology(o.specs())
        o.assert_ledgers(ledger)
        require(o.protection() == protected and o.b.history() == baseline['schema'], 'protection/schema drift')
        for role in ROLES:
            require(o.mounted(role) == candidate['roles'][role]['artifact']['sha256'], 'running JAR mismatch')
            require(o.tree_hashes(role, '/private/config') == baseline['config'][role], 'private configuration drift')
    receipt = {'origin': ORIGIN, 'candidate_sha256': sha(DATA / 'candidate.json'),
               'at_ns': time.time_ns(), 'stage': stage, 'staged': expected,
               'roles': {r: {'id': o.b.info(r)['Id'], 'jar_sha256': o.mounted(r)} for r in ROLES},
               'native_receipt': pin(native / 'native-receipt.json'),
               'role_helper_probe': pin(folder / 'role-helper-probe.json'),
               'baseline': pin(folder / 'baseline.private.json'), 'desired': pin(folder / 'desired.private.json'),
               'schema': baseline['schema'], 'cache_receipt': pin(folder / 'cache-unseal/cache-receipt.json')}
    receipt['helper_mountpoint'] = pin(folder / 'helper-mountpoint.private.json')
    with (folder / 'activation.json').open('x') as output:
        __import__('json').dump(receipt, output, indent=2)
    return receipt


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--origin-session', required=True)
    parser.add_argument('--evidence', type=pathlib.Path, required=True)
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument('--preflight', action='store_true')
    group.add_argument('--apply', action='store_true')
    parser.add_argument('--native', type=pathlib.Path)
    args = parser.parse_args()
    origin_only(args.origin_session)
    o = load_primitives()
    lock = o.b.lock()  # Keep exact existing operations lock for the entire operation.
    if args.preflight:
        preflight(o, args.evidence)
    else:
        require(args.native is not None, 'qualified native helper required')
        apply(o, args.evidence, args.native)
