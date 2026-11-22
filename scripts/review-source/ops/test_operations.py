#!/usr/bin/env python3
"""Offline tests of real lock/archive operations and adversarial proof predicates.
No live adapter import, Docker, SQL, credentials, provider or business writes.
"""
import copy
import json
import os
import pathlib
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
import cache_guard as cache
import cache_runner
import origin_ops
import verify_candidate
import verify_actual
import helper_mountpoint
import host_namespace
from evidence import HERE, ROOT, DATA, FROZEN, input_files, sha, save, pin


class Operations(unittest.TestCase):
    def setUp(self):
        (ROOT / 'target').mkdir(exist_ok=True)
        self.scratch = tempfile.TemporaryDirectory(prefix='review-operator-test-', dir=ROOT / 'target')
        self.addCleanup(self.scratch.cleanup)
        self.folder = pathlib.Path(self.scratch.name).resolve()
        self.cache = self.folder / 'cache.git'
        subprocess.run(['/usr/bin/git', 'init', '--bare', str(self.cache)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=True)
        env = dict(os.environ, GIT_AUTHOR_NAME='Fixture', GIT_AUTHOR_EMAIL='fixture@example.invalid',
                   GIT_COMMITTER_NAME='Fixture', GIT_COMMITTER_EMAIL='fixture@example.invalid')
        self.env = env
        tree = subprocess.check_output(['/usr/bin/git', '--git-dir=' + str(self.cache), 'mktree'], input=b'').decode().strip()
        self.commit = subprocess.check_output(['/usr/bin/git', '--git-dir=' + str(self.cache), 'commit-tree', tree], input=b'fixture\n', env=env).decode().strip()
        self.marker = self.cache / cache.GUARDS[0]
        self.marker.write_bytes(b'REVIEW_SOURCE_CLEANUP_UNCONFIRMED\noriginal bytes\x00')

    def test_relocated_code_inputs_exclude_historical_receipts(self):
        self.assertEqual(HERE, ROOT / 'scripts/review-source/ops')
        self.assertTrue((ROOT / 'pom.xml').is_file())
        self.assertNotEqual(DATA, HERE)
        self.assertEqual(FROZEN, DATA / 'frozen')
        inputs = input_files()
        self.assertIn('scripts/review-source/ops/cache_guard.py', inputs)
        self.assertIn('scripts/review-source/ops/host_namespace.py', inputs)
        self.assertFalse(any(p.startswith(('docs/evidence/', 'target/')) for p in inputs))

    def test_exact_archive_preserves_bytes_inode_time_and_detects_replacement(self):
        before, body = cache.metadata(self.marker)
        self.assertEqual(body, self.marker.read_bytes())
        self.assertEqual(cache.metadata(self.marker)[0], before)
        self.marker.unlink()
        self.marker.write_bytes(body)
        self.assertNotEqual(cache.metadata(self.marker)[0], before)

    def test_symlink_and_hardlink_guard_rejected_without_following_target(self):
        other = self.folder / 'outside'
        other.write_bytes(b'protected')
        self.marker.unlink()
        self.marker.symlink_to(other)
        with self.assertRaises(RuntimeError):
            cache.metadata(self.marker)
        self.assertEqual(other.read_bytes(), b'protected')
        self.marker.unlink()
        os.link(other, self.marker)
        with self.assertRaises(RuntimeError):
            cache.metadata(self.marker)

    def test_actual_posix_locks_block_independent_process_and_release_after_scope(self):
        code = "import fcntl,os,sys; f=open(sys.argv[1],'r+'); fcntl.lockf(f,fcntl.LOCK_EX|fcntl.LOCK_NB)"
        with cache.locks(self.cache):
            for name in ('stream-agent-fetch.lock', 'stream-agent-process.lock'):
                q = subprocess.run([sys.executable, '-c', code, str(self.cache / name)], stdout=subprocess.PIPE, stderr=subprocess.PIPE)
                self.assertNotEqual(q.returncode, 0)
        q = subprocess.run([sys.executable, '-c', code, str(self.cache / 'stream-agent-fetch.lock')])
        self.assertEqual(q.returncode, 0)

    def test_lock_symlink_rejected(self):
        (self.cache / 'stream-agent-fetch.lock').symlink_to(self.marker)
        with self.assertRaises(OSError):
            with cache.locks(self.cache):
                self.fail('lock entered')

    def test_exact_empty_helper_mountpoint_can_be_removed_only_under_original_proof(self):
        proof = helper_mountpoint.create(self.folder, os.getuid(), os.getgid())
        path = self.folder / 'git-supervisor'
        self.assertEqual(path.read_bytes(), b'')
        self.assertEqual(proof['metadata']['mode'] & 0o777, 0o444)
        self.assertEqual(helper_mountpoint.metadata(path), proof['metadata'])
        helper_mountpoint.remove(proof)
        self.assertFalse(path.exists())

    def test_helper_mountpoint_never_overwrites_existing_bytes_or_symlink(self):
        path = self.folder / 'git-supervisor'
        path.write_bytes(b'existing protected helper')
        with self.assertRaises(FileExistsError):
            helper_mountpoint.create(self.folder, os.getuid(), os.getgid())
        self.assertEqual(path.read_bytes(), b'existing protected helper')
        path.unlink()
        path.symlink_to(self.marker)
        with self.assertRaises(FileExistsError):
            helper_mountpoint.create(self.folder, os.getuid(), os.getgid())
        self.assertIn(b'original bytes', self.marker.read_bytes())

    def test_changed_empty_mountpoint_is_never_removed_by_rollback(self):
        proof = helper_mountpoint.create(self.folder, os.getuid(), os.getgid())
        path = self.folder / 'git-supervisor'
        path.chmod(0o644)
        path.write_bytes(b'changed')
        with self.assertRaises(ValueError):
            helper_mountpoint.remove(proof)
        self.assertEqual(path.read_bytes(), b'changed')

    def test_cache_alternates_and_object_symlinks_fail_closed(self):
        alternate = self.cache / 'objects/info/alternates'
        alternate.write_text('/outside\n')
        with self.assertRaises(RuntimeError):
            cache.boundaries(self.cache, os.getuid())
        alternate.unlink()
        (self.cache / 'objects/escape').symlink_to(self.folder)
        with self.assertRaises(RuntimeError):
            cache.boundaries(self.cache, os.getuid())

    def test_configuration_rejects_includes_hooks_credentials_and_unsafe_remote(self):
        for row in (b'include.path\n/outside\0', b'core.hookspath\n/run\0',
                    b'credential.helper\nx\0', b'remote.origin.url\nhttps://other.invalid/repo\0'):
            with self.subTest(row=row), self.assertRaises(RuntimeError):
                cache.configuration(row)
        self.assertEqual(cache.configuration(b'core.bare\ntrue\0')['entries'], 1)

    def operate(self, archive, expected=None, applying=False, census=None, pins=None):
        import time
        def scan(_):
            return {'pid_namespace': 'fixture-only', 'inspected': 1, 'relevant': [], 'at_ns': time.time_ns()}
        def offline(path, helper, command, args, missing_ok=False):
            result = subprocess.run(['/usr/bin/git', '--no-replace-objects', '--git-dir=' + str(path), *args],
                                    env=self.env, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
            if missing_ok and result.returncode == 128:
                return None
            result.check_returncode()
            return result.stdout
        with patch.object(cache.platform, 'system', return_value='Linux'), patch.object(cache, 'census', side_effect=census or scan), patch.object(cache, 'offline_git', side_effect=offline):
            return cache.operate(self.cache, archive, os.getuid(), pins or [self.commit], HERE / 'cache_guard.py', [], applying, expected)

    def test_absent_future_pin_is_explicit_and_never_fetched_or_claimed_complete(self):
        absent = '1' * 40
        proof = self.operate(self.folder / 'missing-future', pins=[self.commit, absent])
        self.assertEqual(proof['requested_pins'], [self.commit, absent])
        self.assertEqual(proof['missing_pins_not_fetched'], [absent])
        self.assertEqual(set(proof['pins']), {self.commit})
        self.assertEqual(proof['integrity']['argv'], ['fsck', '--connectivity-only', '--no-dangling', '--no-reflogs'])
        self.assertTrue(self.marker.exists())
        applied = self.operate(self.folder / 'missing-future-unseal', proof['guards'], True,
                               pins=[self.commit, absent])
        self.assertFalse(self.marker.exists())
        self.assertEqual(applied['missing_pins_not_fetched'], [absent])

    def test_corrupt_existing_cache_remains_sealed_even_with_absent_future_pins(self):
        # A syntactically valid ref to a nonexistent object passes path/config
        # validation, but the independent connected-cache check must reject it.
        (self.cache / 'HEAD').write_text('e' * 40 + '\n')
        with self.assertRaises(subprocess.CalledProcessError):
            self.operate(self.folder / 'corrupt', pins=[self.commit, '1' * 40])
        self.assertTrue(self.marker.exists())

    def test_no_verified_cached_anchor_keeps_guard(self):
        with self.assertRaises(RuntimeError):
            self.operate(self.folder / 'only-missing', pins=['1' * 40])
        self.assertTrue(self.marker.exists())

    def test_real_offline_git_diagnosis_then_exact_unseal_no_implicit_collection(self):
        original = self.marker.read_bytes()
        diagnosed = self.operate(self.folder / 'diagnosis')
        self.assertTrue(self.marker.exists())
        self.assertEqual(diagnosed['removed'], [])
        applied = self.operate(self.folder / 'unseal', diagnosed['guards'], True)
        self.assertFalse(self.marker.exists())
        self.assertEqual(applied['removed'], [cache.GUARDS[0]])
        self.assertEqual((self.folder / 'unseal' / cache.GUARDS[0]).read_bytes(), original)
        self.assertGreater(applied['pins'][self.commit]['object_count'], 0)

    def test_replaced_marker_does_not_unseal_under_old_proof(self):
        diagnosed = self.operate(self.folder / 'diagnosis')
        self.marker.write_bytes(b'new uncertainty')
        with self.assertRaises(RuntimeError):
            self.operate(self.folder / 'rejected', diagnosed['guards'], True)
        self.assertEqual(self.marker.read_bytes(), b'new uncertainty')

    def test_census_failure_preserves_guard(self):
        def fail(_):
            raise PermissionError('fixture blind spot')
        with self.assertRaises(PermissionError):
            self.operate(self.folder / 'blind', census=fail)
        self.assertTrue(self.marker.exists())

    def test_unseal_requires_explicit_exact_expected_metadata(self):
        with self.assertRaises(RuntimeError):
            self.operate(self.folder / 'no-expected', applying=True)
        self.assertTrue(self.marker.exists())

    def test_cache_runner_is_exact_offline_and_does_not_accept_commands(self):
        args = cache_runner.host_argv('/owned/cache', '/owned/new-stage', '/owned/archive', True)
        self.assertEqual(args[:6], ['colima', 'ssh', '--', 'sudo', '-n', 'python3'])
        self.assertIn('--namespace-map', args)
        self.assertIn('--expected', args)
        self.assertIn('/owned/new-stage/cache-input-expected/expected.json', args)
        self.assertNotIn('sh', args)
        self.assertNotIn('--privileged', args)
        with self.assertRaises(ValueError):
            cache_runner.host_argv('/bad;command', '/new', '/archive', True)

    def test_nested_bind_resolution_matches_exact_shared_cache(self):
        spec = {'Mounts': [{'Type': 'bind', 'Source': '/vm/state', 'Destination': '/private/state'},
                           {'Type': 'bind', 'Source': '/vm/cache', 'Destination': cache.CACHE}]}
        self.assertEqual(cache_runner.source_for(spec, cache.CACHE), '/vm/cache')

    def test_spec_delta_preserves_all_unrelated_flags_mounts_and_services(self):
        spec = {'HostConfig': {'Binds': ['/old.jar:/private/artifacts/stream-agent.jar:ro', '/config:/private/config:ro'], 'NetworkMode': 'existing'},
                'Config': {'Env': ['SYNTHETIC=fixture'], 'User': '995:995'}, 'Image': 'unchanged'}
        before = {'java': copy.deepcopy(spec), 'runtime': copy.deepcopy(spec), 'mysql': {'id': 'same'}, 'frontend': {'id': 'same'}}
        after = origin_ops.desired_specs(before, '/new/immutable')
        origin_ops.assert_delta(before, after)
        self.assertEqual(before['java']['HostConfig']['Binds'][0], '/old.jar:/private/artifacts/stream-agent.jar:ro')
        for mutate in ('Config', 'HostConfig'):
            forged = copy.deepcopy(after)
            forged['runtime'][mutate]['new_grant'] = True
            with self.assertRaises(ValueError):
                origin_ops.assert_delta(before, forged)

    def test_origin_gate_rejects_worker_even_with_expected_cli_session(self):
        with patch.dict(os.environ, {'CODEX_THREAD_ID': 'worker'}), self.assertRaises(ValueError):
            origin_ops.origin_only(origin_ops.ORIGIN)

    def test_mounted_artifact_export_uses_read_only_networkless_existing_helper(self):
        from types import SimpleNamespace
        target = self.cache.parent / 'comparison.jar'
        calls = []
        def export(argv, **kwargs):
            calls.append(argv)
            self.assertTrue(kwargs['check'])
            self.assertEqual(kwargs['timeout'], 60)
            kwargs['stdout'].write(b'synthetic-mounted-jar')
        with patch.object(origin_ops.subprocess, 'run', side_effect=export):
            origin_ops.copy_mounted_artifact(SimpleNamespace(b=SimpleNamespace(PYTHON='existing-image')), 'java', target)
            with self.assertRaises(ValueError):
                origin_ops.copy_mounted_artifact(SimpleNamespace(), 'java', target)
        self.assertEqual(target.read_bytes(), b'synthetic-mounted-jar')
        self.assertEqual(calls[0][:11], ['docker', 'run', '--rm', '--pull=never', '--network', 'none',
                                       '--read-only', '--volumes-from', 'sa-mm-java:ro', '--entrypoint', 'python3'])
        self.assertNotIn('cp', calls[0])

    def test_rollback_seal_preserves_original_and_only_creates_missing_exact_guard(self):
        original = self.marker.read_bytes()
        before = cache.metadata(self.marker)[0]
        self.assertEqual(cache.seal_only(self.cache, os.getuid()), before)
        self.assertEqual(self.marker.read_bytes(), original)
        self.marker.unlink()
        created = cache.seal_only(self.cache, os.getuid())
        self.assertEqual(created['uid'], os.getuid())
        self.assertIn(b'ROLLBACK_RECONCILIATION_REQUIRED', self.marker.read_bytes())

    def test_role_helper_probe_has_no_production_cache_config_or_network(self):
        from role_helper_probe import fixture_spec
        spec = {'Image': 'same-image', 'Config': {'User': '995:995'},
                'HostConfig': {'Binds': ['/secret:/private/config:ro'], 'NetworkMode': 'existing',
                               'SecurityOpt': ['no-new-privileges'], 'CapDrop': ['ALL']},
                'Mounts': [{'Type': 'bind', 'Source': '/owned/tools', 'Destination': '/private/pr-recovery'}]}
        request = fixture_spec(spec, '/owned/new', 'runtime')
        self.assertEqual(request['HostConfig']['SecurityOpt'], spec['HostConfig']['SecurityOpt'])
        self.assertEqual(request['HostConfig']['CapDrop'], ['ALL'])
        self.assertEqual(request['HostConfig']['NetworkMode'], 'none')
        self.assertFalse(any('/private/config' in p or 'source-cache' in p or 'docker.sock' in p for p in request['HostConfig']['Binds']))
        self.assertIn('/owned/tools/tools:/private/pr-recovery/tools:ro', request['HostConfig']['Binds'])
        self.assertNotIn('/owned/tools:/private/pr-recovery:ro', request['HostConfig']['Binds'])
        self.assertEqual(spec['HostConfig']['NetworkMode'], 'existing')

    def test_mutable_cache_is_excluded_only_by_verified_physical_mount_identity(self):
        spec = {'Mounts': [
            {'Type': 'bind', 'Source': '/vm/recovery', 'Destination': '/private/pr-recovery'},
            {'Type': 'bind', 'Source': '/vm/recovery/shared-source/shenyu.git', 'Destination': cache.CACHE}]}
        before = {'git-maintenance.sh': 'wrapper', 'tools/usr/bin/git': 'git',
                  'shared-source/shenyu.git/stream-agent-maintenance-blocked': 'old-guard',
                  'shared-source/shenyu.git/objects/one': 'old-object',
                  'shared-source/shenyu.git-unrelated/config': 'retained'}
        expected = {k: before[k] for k in ('git-maintenance.sh', 'tools/usr/bin/git',
                                           'shared-source/shenyu.git-unrelated/config')}
        self.assertEqual(origin_ops.immutable_helpers(before, spec), expected)
        after = dict(before)
        del after['shared-source/shenyu.git/stream-agent-maintenance-blocked']
        after['shared-source/shenyu.git/objects/new'] = 'fetched-object'
        self.assertEqual(origin_ops.immutable_helpers(after, spec), expected)
        after['tools/usr/bin/git'] = 'unreviewed-tool'
        self.assertNotEqual(origin_ops.immutable_helpers(after, spec), expected)

    def test_helper_cache_filter_rejects_unproved_namespace_or_traversal(self):
        spec = {'Mounts': [
            {'Type': 'bind', 'Source': '/vm/recovery', 'Destination': '/private/pr-recovery'},
            {'Type': 'bind', 'Source': '/other/cache', 'Destination': cache.CACHE}]}
        with self.assertRaises(ValueError):
            origin_ops.immutable_helpers({'git-maintenance.sh': 'wrapper'}, spec)
        spec['Mounts'][1]['Source'] = '/vm/recovery/shared-source/shenyu.git'
        with self.assertRaises(ValueError):
            origin_ops.immutable_helpers({'../outside': 'secret'}, spec)

    def namespace_fixture(self):
        physical = self.folder / 'physical-root'
        physical.mkdir(mode=0o700)
        tools = physical / 'recovery'
        tools.mkdir(mode=0o700)
        cache_dir = tools / 'cache.git'
        cache_dir.mkdir(mode=0o700)
        alias = self.folder / 'deployment-alias'
        alias.symlink_to(physical)
        args = (alias / 'recovery/cache.git', alias / 'recovery', alias, physical, os.getuid(), self.folder)
        return args, alias, physical, cache_dir

    def test_existing_deployment_alias_is_bound_to_exact_target_owner_and_inode(self):
        args, alias, physical, cache_dir = self.namespace_fixture()
        proof = host_namespace.resolve(*args)
        self.assertEqual(proof['cache'], str(cache_dir))
        self.assertEqual(proof['cache_identity']['inode'], cache_dir.stat().st_ino)
        self.assertEqual(proof['cache_alias'], str(args[0]))
        other = self.folder / 'other-root'
        other.mkdir()
        alias.unlink()
        alias.symlink_to(other)
        with self.assertRaises(ValueError):
            host_namespace.resolve(*args)

    def test_alias_proof_rejects_descendant_symlink_world_write_wrong_owner_and_escape(self):
        args, alias, physical, cache_dir = self.namespace_fixture()
        cache_dir.rmdir()
        cache_dir.symlink_to(self.cache)
        with self.assertRaises(ValueError):
            host_namespace.resolve(*args)
        cache_dir.unlink()
        cache_dir.mkdir(mode=0o700)
        physical.chmod(0o777)
        with self.assertRaises(ValueError):
            host_namespace.resolve(*args)
        physical.chmod(0o700)
        with self.assertRaises(ValueError):
            host_namespace.resolve(*args[:4], os.getuid() + 1, self.folder)
        with self.assertRaises(ValueError):
            host_namespace.resolve(alias / '../cache.git', *args[1:])

    def test_absent_forged_unbound_candidate_receipts_rejected(self):
        with self.assertRaises(FileNotFoundError):
            verify_candidate.verify(self.folder / 'missing.json')
        fake = self.folder / 'forged.json'
        save(fake, {'kind': 'pr-review-repair-source-candidate-v1', 'source_inputs': {}, 'passed': True, 'complete': True})
        with self.assertRaises(ValueError):
            verify_candidate.verify(fake)
        save(fake, {'java_home': str(verify_candidate.JDK), 'requirements_sha256': '0'*64,
                    'frozen_check_sha256': '0'*64, 'passed': True})
        with self.assertRaises(ValueError):
            verify_candidate.verify_tests(fake)

    def test_forged_actual_flags_and_missing_receipts_never_pass(self):
        with self.assertRaises(FileNotFoundError):
            verify_actual.verify(self.folder / 'missing.json')
        fake = self.folder / 'actual.json'
        save(fake, {'passed': True, 'deployed': True, 'restored': True, 'candidate_sha256': '0'*64})
        with self.assertRaises((KeyError, ValueError, FileNotFoundError)):
            verify_actual.verify(fake)

    def test_mismatched_artifact_hash_rejected(self):
        from evidence import bound_file
        file = self.folder / 'artifact'
        file.write_bytes(b'fixture')
        with self.assertRaises(ValueError):
            bound_file({'path': str(file), 'sha256': 'f'*64})

    def test_current_spec_hash_accepts_only_docker_materialization_not_new_grants(self):
        from evidence import digest
        spec = {'Image': 'sha256:fixture', 'Config': {'Image': 'old-tag', 'User': '995:995'},
                'HostConfig': {'Binds': ['/candidate.jar:/private/artifacts/stream-agent.jar:ro'], 'OomKillDisable': None}}
        accepted = verify_actual.expected_spec_hashes(spec)
        actual = copy.deepcopy(spec)
        actual['Config']['Image'] = spec['Image']
        actual['HostConfig']['OomKillDisable'] = False
        self.assertIn(digest(actual), accepted)
        actual['HostConfig']['CapAdd'] = ['SYS_PTRACE']
        self.assertNotIn(digest(actual), accepted)

    def test_history_hash_accepts_sha256_identifier_and_never_exports_raw_body(self):
        from observations import history
        from types import SimpleNamespace
        queries = []
        def query(sql):
            queries.append(sql)
            return 'a'*64 + '\n'
        fixture = SimpleNamespace(original_columns=lambda _: ['resource_id', 'sha256', 'revision'],
                                  b=SimpleNamespace(sql=query))
        self.assertEqual(len(history(fixture)), 4)
        self.assertTrue(all('SELECT SHA2(' in q and 'HEX(CAST(`sha256` AS BINARY))' in q for q in queries))
        fixture.original_columns = lambda _: ['invalid`;SELECT']
        with self.assertRaises(ValueError):
            history(fixture)

    def test_native_qualification_cannot_be_replaced_by_pass_flags(self):
        path = self.folder / 'native'
        path.mkdir()
        save(path / 'native-receipt.json', {'passed': True, 'complete': True, 'files': {}, 'inputs': {},
                                         'tests': {'tests': 12, 'failures': 0, 'errors': 0}})
        with self.assertRaises((ValueError, FileNotFoundError, KeyError)):
            origin_ops.native_qualification(path)

    def test_actual_observations_require_more_than_completed_flag(self):
        with self.assertRaises((ValueError, KeyError)):
            verify_actual.validate_observations({'at_ns': 1}, {'at_ns': 3, 'passed': True}, {'at_ns': 2}, {})

    def observations_fixture(self):
        from observations import TASK, RUN
        event = {'event_id': 'fixture-event-8453', 'task_id': TASK, 'state': 'RECOVERY_BLOCKED', 'created_at': 1}
        base = {'at_ns': 1000000000, 'schema': [['126', 'fixture-checksum']], 'config': {'hash': 'fixture'},
                'host_namespace': {'cache': '/synthetic/physical/cache', 'cache_identity': {'inode': 1, 'dev': 2}},
                'repositories': [{'repository': 'aias00/stream-agent', 'enabled': 0},
                    {'repository': 'apache/shenyu', 'enabled': 1, 'publication': 'gated', 'capability_id': 'repo.triage', 'capability_version': '12'}],
                'holds': [{'delivery_id': '630'}, {'delivery_id': '631'}], 'protection': {'holds': 'fixture-hash'},
                'deliveries': [{'delivery_id': name, 'state': state, 'head_sha': name, 'repository': 'apache/shenyu', 'item_number': 1,
                                'action': 'REVIEW', 'updated_at': 1} for name, state in [('630', 'UNKNOWN'), ('631', 'SUBMITTING')]],
                'history8453': {'agent_run': ['a'*64]}, 'old_task': [{'task_id': TASK, 'run_id': RUN, 'error_code': 'EXECUTION_FAILED'}],
                'old_run': [{'run_id': RUN, 'status': 'FAILED'}],
                'old_recovery': [{'cause_class': 'org.streamagent.domain.context.ContextBudget$Exceeded', 'action': 'ATTENTION', 'retry_eligible': 0}],
                'events8453': [event], 'scans': []}
        after = copy.deepcopy(base)
        after['at_ns'] = 4000000000
        after['scans'] = [{'run_id': 'ordinary-scan', 'job_key': 'reviews:apache/shenyu', 'created_at': 2100,
                           'finished_at': 2200, 'status': 'COMPLETED', 'code': 'COMPLETED_WITH_PREPARATION_ERRORS'}]
        after['deliveries'].append({'delivery_id': 'new-platform-receipt', 'repository': 'apache/shenyu', 'item_number': 8539,
            'event_id': 'fresh-done', 'head_sha': 'a'*40, 'action': 'APPROVE', 'state': 'PUBLISHED', 'review_id': 123, 'updated_at': 2300})
        disposition = {'task_id': TASK, 'run_id': RUN, 'latest_event_id': event['event_id'], 'state': 'HELD', 'reason': 'CURRENT_PR_NOT_VERIFIED'}
        return base, after, {'at_ns': 2000000000}, disposition

    def test_actual_relationships_accept_only_consistent_synthetic_observations(self):
        before, after, activation, disposition = self.observations_fixture()
        result = verify_actual.validate_observations(before, after, activation, disposition)
        self.assertEqual(result['ordinary_scans'], ['ordinary-scan'])
        self.assertEqual(result['new_published'], ['new-platform-receipt'])
        # This tests predicates with fixtures; it does not create actual-proof.json.

    def test_actual_relationships_reject_health_only_failure_rewrite_and_uncertain_replay(self):
        before, after, activation, disposition = self.observations_fixture()
        mutations = [lambda a: a.update(scans=[]), lambda a: a['old_run'][0].update(status='COMPLETED'),
                     lambda a: a['old_recovery'][0].update(retry_eligible=1),
                     lambda a: a['deliveries'][0].update(state='PUBLISHED'),
                     lambda a: a['deliveries'][-1].update(state='UNKNOWN'),
                     lambda a: a.update(deliveries=a['deliveries'][:2]),
                     lambda a: a['repositories'][0].update(enabled=1),
                     lambda a: a['history8453'].update(agent_run=['b'*64]),
                     lambda a: a['host_namespace']['cache_identity'].update(inode=99)]
        for index, change in enumerate(mutations):
            altered = copy.deepcopy(after)
            change(altered)
            with self.subTest(index=index), self.assertRaises(ValueError):
                verify_actual.validate_observations(before, altered, activation, disposition)

    def test_actual_relationships_reject_duplicate_publication_on_same_head(self):
        before, after, activation, disposition = self.observations_fixture()
        duplicate = copy.deepcopy(after['deliveries'][-1])
        duplicate['delivery_id'] = 'earlier-published'
        before['deliveries'].append(duplicate)
        after['deliveries'].append(duplicate)
        with self.assertRaises(ValueError):
            verify_actual.validate_observations(before, after, activation, disposition)


if __name__ == '__main__':
    unittest.main(verbosity=2)
