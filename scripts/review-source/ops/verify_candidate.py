#!/usr/bin/env python3
"""Independent candidate acceptance. Never equate a receipt's passed flag with proof.

Validate complete bindings, inspect artifacts, replay source compilation, and run
fresh behavioral tests. This does NOT certify a deployment or Linux host support.
"""
import hashlib
import os
import pathlib
import re
import subprocess
import tempfile
import time
import xml.etree.ElementTree as ET
from evidence import ROOT, HERE, FROZEN, BASE, JDK, require, sha, read, input_files, changed_java, bound_file, run, git, DATA
from qualify_artifacts import compare, artifact, audit, ASM_JARS

REQUIRED_SUITES = {'PrReviewPipelineRecoveryTest', 'ReviewContextBudgetTest', 'ReviewSourceCleanupTest',
                   'ContextBudgetIntegrationTest', 'GenericReviewRecoveryTest', 'GenericReviewContextUsageTest',
                   'ContextResourcesTest', 'GenericAdmissionTest', 'GenericRecoveryTest',
                   'PublishedProtocolInstructionsTest', 'ResourceSnapshotsTest', 'ResourceToolContractTest',
                   'AgentRuntimeConfigurationTest'}
PRODUCTION = {'ContextResources', 'ContextBudget', 'ContextService', 'RecoveryDecisions', 'ResourceSnapshots',
              'ReviewAdmission', 'ReviewBusiness', 'ReviewEvidence', 'ReviewFailureDetails',
              'ReviewPreparationFailures', 'ReviewRecovery', 'ReviewScheduleBridge', 'ReviewSourceCache', 'SessionSecurity'}


def verify_tests(path):
    result = read(path)
    require(result['java_home'] == str(JDK), 'JDK21 receipt required')
    require((FROZEN / 'requirements.md').is_file() and (FROZEN / 'check.py').is_file(),
            'explicit external frozen requirements/check required')
    require(result['requirements_sha256'] == sha(FROZEN / 'requirements.md')
            and result['frozen_check_sha256'] == sha(FROZEN / 'check.py'), 'unbound frozen requirements/check')
    manifest = bound_file({'path': result['input_manifest'], 'sha256': result['input_manifest_sha256']})
    tested = read(manifest)
    expected = {p: h for p, h in input_files().items() if p == 'pom.xml' or p.startswith(('src/', 'build/', 'scripts/review-source/'))}
    require(tested == expected, 'test receipt not bound to complete current tested inputs')
    found = set()
    checks = result['checks']
    require(len(checks) == 8, 'missing executed stage checks')
    required = ['ContextBudgetIntegrationTest', 'GenericReviewRecoveryTest', 'GenericReviewContextUsageTest', 'ContextResourcesTest']
    related = ['GenericAdmissionTest', 'GenericRecoveryTest', 'PublishedProtocolInstructionsTest', 'ResourceSnapshotsTest', 'ResourceToolContractTest', 'AgentRuntimeConfigurationTest']
    def mvn(*args):
        return ['env', 'JAVA_HOME=' + str(JDK), 'mvn', *args]
    exact = [mvn('test', '-Dfrontend.skip=true', '-Dtest=PrReviewPipelineRecoveryTest'),
             mvn('test', '-Dfrontend.skip=true', '-Dtest=ReviewContextBudgetTest'),
             mvn('test', '-Dfrontend.skip=true', '-Dtest=' + ','.join(required)),
             mvn('test', '-Dfrontend.skip=true', '-Dtest=' + ','.join(related)),
             mvn('test', '-Dfrontend.skip=true', '-Dtest=ReviewSourceCleanupTest'),
             ['python3', 'scripts/check-backend-packages.py'], ['python3', str(FROZEN / 'check.py'), 'scope'],
             mvn('spotless:check', '-Dfrontend.skip=true', '-DspotlessFiles=(?:' + '|'.join(re.escape(p) for p in changed_java()) + ')')]
    require([c['command'] for c in checks] == exact, 'forged/unreviewed validation commands')
    for check in checks:
        require(check['returncode'] == 0, 'failed test command')
        log = bound_file({'path': check['log'], 'sha256': check['log_sha256']}).read_text()
        argv = check['command']
        require(not any('skipTests' in p or 'failIfNoTests=false' in p for p in argv), 'masked tests')
        for suite in check['suites']:
            name = suite['name'].split('.')[-1]
            require(name in REQUIRED_SUITES and name not in found, 'unexpected/repeated suite')
            xml = ET.parse(bound_file({'path': suite['xml'], 'sha256': suite['xml_sha256']})).getroot()
            require(xml.attrib['name'] == suite['name'], 'wrong executed XML')
            stats = {k: int(xml.attrib[k]) for k in ('tests', 'errors', 'failures', 'skipped')}
            require(stats['tests'] > 0 and all(stats[k] == 0 for k in ('errors', 'failures', 'skipped')), 'tests failed/skipped/missing')
            require(all(suite[k] == v for k, v in stats.items()), 'forged suite summary')
            require(len(xml.findall('testcase')) == stats['tests'] and name in log and 'BUILD SUCCESS' in log,
                    'XML/log/command execution binding missing')
            require('-Dtest=' in ' '.join(argv) and name in ' '.join(argv), 'suite not selected by command')
            found.add(name)
        if 'spotless:check' in argv:
            count = len(changed_java())
            require(count > 0 and re.search(r'Spotless.Java is keeping ' + str(count) + r' files clean', log), 'exact nonzero selective formatting missing')
    require(found == REQUIRED_SUITES, 'missing mandatory suite')
    for index, name in [(0, 'PrReviewPipelineRecoveryTest'), (1, 'ReviewContextBudgetTest'), (4, 'ReviewSourceCleanupTest')]:
        require('-Dtest=' + name in checks[index]['command'] and len(checks[index]['suites']) == 1, 'suite must execute individually')
    require(sorted(result['spotless_absolute_paths']) == changed_java(), 'wrong selective Java paths')


def assembled_source_hashes(origin, spec):
    """Reproduce declared selection for both historical and current manifests."""
    expected = {str(p.relative_to(origin / 'src/main/java')): sha(p)
                for p in (origin / 'src/main/java').rglob('*.java')}
    for name in spec['excluded_sources']:
        expected.pop(name)
    for key in ('common_source_overrides', 'source_overrides'):
        if key in spec:
            expected.update({str(p.relative_to(origin / spec[key])): sha(p)
                             for p in (origin / spec[key]).rglob('*.java')})
    return expected


def verify_build(role, pin, baseline=False):
    receipt_path = bound_file(pin)
    build = receipt_path.parent
    receipt = read(receipt_path)
    require(receipt['role'] == role, 'wrong deployed role')
    source = pathlib.Path(receipt['source_directory'])
    require(source == build / 'sources' and source.is_relative_to(ROOT / 'target'), 'foreign/class overlay source directory')
    require(not list(source.rglob('*.class')), 'product bytecode build input')
    origin = ROOT / 'target/pr-review-baseline-source' if baseline else ROOT
    for name, h in receipt['inputs'].items():
        require(sha(origin / name) == h, 'source build input drift: ' + name)
        if baseline:
            raw = subprocess.check_output(['git', '-C', str(ROOT), 'show', BASE + ':' + name])
            require(hashlib.sha256(raw).hexdigest() == h, 'baseline not canonical Git source')
    spec = read(ROOT / 'build/deployed-roles.json')['roles'][role]
    expected = assembled_source_hashes(origin, spec)
    require({str(p.relative_to(source)): sha(p) for p in source.rglob('*') if p.is_file()} == expected, 'deployed-role source assembly mismatch')
    for command in receipt['commands']:
        require(command['exit_code'] == 0 and sha(command['log']) == command['log_sha256'], 'build command/log mismatch')
        if 'mvn' in pathlib.Path(command['argv'][0]).name:
            require('-Dbaseline.sourceDirectory=' + str(source) in command['argv'], 'Maven did not compile exact role source')
            require('-Dbaseline.buildDirectory=' + str(build / 'build') in command['argv'], 'foreign build classes')
    jar = artifact(build)
    import zipfile
    with zipfile.ZipFile(jar) as z:
        for path in (build / 'build/classes').rglob('*.class'):
            name = 'BOOT-INF/classes/' + str(path.relative_to(build / 'build/classes'))
            require(z.read(name) == path.read_bytes(), 'packaged/source-compiled class mismatch')
        libs = {name.removeprefix('BOOT-INF/lib/'): hashlib.sha256(z.read(name)).hexdigest()
                for name in z.namelist() if name.startswith('BOOT-INF/lib/') and not name.endswith('/')}
    require(libs == read(ROOT / 'build/deployed-dependencies.lock.json')['packaged_runtime_libraries'], 'runtime dependency drift')
    for path, h in receipt['dependency_jars'].items():
        require(sha(path) == h, 'dependency/compiler input drift')
    return build


def replay_changed_sources(build, scratch, role):
    source = build / 'sources'
    changed = [p for p in source.rglob('*.java') if p.stem in PRODUCTION]
    require(len(changed) == len(PRODUCTION), 'missing selected production source')
    out = scratch / 'recompiled'
    out.mkdir()
    deps = (build / 'runtime-classpath.txt').read_text().strip()
    run([JDK / 'bin/javac', '--release', '21', '-g', '-parameters', '-implicit:none', '-sourcepath', '',
         '-cp', str(build / 'build/classes') + os.pathsep + deps, '-d', out, *changed], scratch / 'source-replay.log')
    cp = os.pathsep.join(map(str, ASM_JARS))
    replay = audit(out, scratch / 'replay-asm', scratch / 'independent/tool', cp)
    comparison = read(scratch / 'independent/classdelta.json')
    require(replay and all(comparison['candidate_classes'].get(n) == h for n, h in replay.items()), 'candidate does not match independently compiled changed sources')


def verify(manifest=DATA / 'candidate.json'):
    candidate = read(manifest)
    require(candidate['kind'] == 'pr-review-repair-source-candidate-v1', 'wrong receipt kind')
    require(candidate['source_inputs'] == input_files(), 'candidate receipt is absent/unbound/modified')
    require(candidate['requirements_sha256'] == sha(FROZEN / 'requirements.md'), 'wrong requirements')
    bound_file(candidate['review_report'])
    for script in HERE.glob('*.py'):
        require(os.access(script, os.X_OK), 'operation/verifier script is not executable: ' + script.name)
    source_manifest = read(DATA / 'manifests/source.json')
    expected_product = {p: h for p, h in input_files().items() if p.startswith(('src/', 'build/', 'scripts/')) or p == 'pom.xml'}
    require(source_manifest['baseline_commit'] == BASE and source_manifest['inputs'] == expected_product, 'source manifest drift')
    paths = set(git('diff', '--name-only', BASE).splitlines() + git('ls-files', '--others', '--exclude-standard').splitlines())
    for name in paths:
        require(name.startswith(('src/main/java/', 'src/test/java/', 'scripts/review-source/', 'scripts/review-source/ops/')), 'unrelated repair scope: ' + name)
        if name.startswith('src/main/java/'):
            require(pathlib.Path(name).stem in PRODUCTION, 'unreviewed production change')
    for name in paths:
        body = (ROOT / name).read_text(errors='replace') if (ROOT / name).is_file() else ''
        require(not re.search(r'-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----|gh[pousr]_[A-Za-z0-9]{30,}', body), 'credential material in tracked candidate')
    subprocess.run(['python3', str(FROZEN / 'check.py'), 'scope'], check=True, cwd=ROOT)
    require(candidate['host_gates'] == ['linux_native_and_java_cleanup', 'current_live_baseline', 'origin_commit_deploy_cache_and_normal_restoration'], 'missing explicit host gates')
    verify_tests(bound_file(candidate['tests']))
    op = read(bound_file(candidate['operator_tests']))
    require(op['argv'] == ['python3', str(HERE / 'test_operations.py')]
            and op['exit_code'] == 0 and sha(op['log']) == op['log_sha256'], 'unbound operator tests')
    require('OK' in pathlib.Path(op['log']).read_text(), 'missing operation test execution')
    require(candidate['native_bundle']['sha256'] == sha(bound_file(candidate['native_bundle'])), 'native bundle binding')
    bundle = read(bound_file(candidate['native_bundle']))
    for name, h in bundle['files'].items():
        require(sha(pathlib.Path(candidate['native_bundle']['path']).parent / name) == h, 'native fixture bundle drift')
    require(set(candidate['roles']) == {'java', 'runtime'}, 'wrong role candidate set')
    runs = ROOT / 'target/pr-review-independent'
    runs.mkdir(exist_ok=True)
    # Preserve every challenge/build log, including failed attempts.
    with __import__('contextlib').nullcontext(str(runs / ('run-' + str(time.time_ns())))) as temp:
        folder = pathlib.Path(temp)
        folder.mkdir()
        for role, values in candidate['roles'].items():
            delta = read(bound_file(values['classdelta']))
            baseline = verify_build(role, delta['baseline_build'], True)
            repaired = verify_build(role, delta['candidate_build'])
            require(bound_file(values['artifact']) == artifact(repaired), 'artifact path not bound to role build')
            require(sha(artifact(repaired)) == values['artifact']['sha256'], 'role artifact mismatch')
            if role == 'java':
                bundle_root = pathlib.Path(candidate['native_bundle']['path']).parent
                require(bundle['product_build_sha256'] == sha(repaired / 'build-receipt.json'), 'native fixture uses foreign product build')
                def classes(path):
                    return {str(p.relative_to(path)): sha(p) for p in path.rglob('*.class')}
                require(classes(bundle_root / 'classes') == classes(repaired / 'build/classes'), 'native fixture product class drift')
                require(classes(bundle_root / 'test-classes') == classes(ROOT / 'target/test-classes'), 'native fixture test class drift')
                dependencies = read(repaired / 'build-receipt.json')['dependency_jars']
                require({p.name: sha(p) for p in (bundle_root / 'libs').glob('*.jar')}
                        == {pathlib.Path(p).name: h for p, h in dependencies.items()}, 'native fixture dependency drift')
                for name in ('git-supervisor.c', 'test_supervisor.py'):
                    require(sha(bundle_root / 'scripts/review-source' / name) == sha(ROOT / 'scripts/review-source' / name), 'native fixture source drift')
                runner = folder / 'runner'
                runner.mkdir()
                (runner / 'NativeCleanupRunner.java').write_bytes((HERE / 'NativeCleanupRunner.java.in').read_bytes())
                cp = os.pathsep.join(dependencies)
                run([JDK / 'bin/javac', '--release', '21', '-cp', cp, '-d', runner,
                     runner / 'NativeCleanupRunner.java'], runner / 'compile.log')
                require(sha(runner / 'NativeCleanupRunner.class') == sha(bundle_root / 'NativeCleanupRunner.class'), 'forged native Java test runner')
            work = folder / role
            work.mkdir()
            recomputed = read(compare(baseline, repaired, work / 'independent'))
            for key in ('baseline_classes', 'candidate_classes', 'baseline_entries', 'candidate_entries', 'changed_classes', 'public_apis'):
                require(delta[key] == recomputed[key], 'forged class/API/dependency manifest: ' + key)
            replay_changed_sources(repaired, work, role)
        # Fresh challenges prevent forged green summaries from standing in for behavior.
        run(['python3', HERE / 'test_operations.py'], folder / 'operations.log')
        # A fresh Maven directory compiles product and test sources; cached or
        # modified sibling target/classes never substitutes for executed tests.
        test_output = folder / 'fresh-tests'
        test_build = '-Dbaseline.buildDirectory=' + str(test_output)
        for suite in ('ReviewSourceCleanupTest', 'PrReviewPipelineRecoveryTest', 'ReviewContextBudgetTest'):
            run(['mvn', '-o', 'test', '-Dfrontend.skip=true', test_build, '-Dtest=' + suite], folder / (suite + '.log'), timeout=300)
            matches = list((test_output / 'surefire-reports').glob('TEST-*.' + suite + '.xml'))
            require(len(matches) == 1, 'fresh challenge suite absent')
            xml = ET.parse(matches[0]).getroot()
            require(int(xml.attrib['tests']) > 0 and all(int(xml.attrib[k]) == 0 for k in ('errors', 'failures', 'skipped')), 'fresh challenge failed')
        # Retain the original validator's separate fixture groups/JVMs.
        groups = [['ContextBudgetIntegrationTest', 'GenericReviewRecoveryTest', 'GenericReviewContextUsageTest', 'ContextResourcesTest'],
                  ['GenericAdmissionTest', 'GenericRecoveryTest', 'PublishedProtocolInstructionsTest', 'ResourceSnapshotsTest', 'ResourceToolContractTest', 'AgentRuntimeConfigurationTest']]
        for index, regressions in enumerate(groups):
            run(['mvn', '-o', 'test', '-Dfrontend.skip=true', test_build, '-Dtest=' + ','.join(regressions)], folder / ('regressions-' + str(index) + '.log'), timeout=300)
            for suite in regressions:
                reports = list((test_output / 'surefire-reports').glob('TEST-*.' + suite + '.xml'))
                require(len(reports) == 1, 'fresh regression absent: ' + suite)
                xml = ET.parse(reports[0]).getroot()
                require(int(xml.attrib['tests']) > 0 and all(int(xml.attrib[k]) == 0 for k in ('errors', 'failures', 'skipped')), 'fresh regression failed')
    require(candidate['source_inputs'] == input_files(), 'verification input drift')
    print('CANDIDATE_VERIFIED: source artifacts and offline behavior only; origin gates remain mandatory')
    return candidate


if __name__ == '__main__':
    try:
        verify()
    except Exception as error:
        raise SystemExit('CANDIDATE_REJECTED: ' + str(error))
