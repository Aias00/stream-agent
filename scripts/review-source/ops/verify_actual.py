#!/usr/bin/env python3
"""Actual acceptance needs bound origin observations and real durable relationships.
No passed/deployed/restored boolean is accepted as evidence. No live mutation.
"""
import pathlib
import re
import copy
from evidence import FROZEN, ROOT, HERE, BASE, require, read, sha, bound_file, git, input_files, digest, DATA
from origin_ops import ORIGIN, native_qualification, assert_delta
from observations import TASK, RUN


def expected_spec_hashes(spec):
    value = copy.deepcopy(spec)
    value['Config']['Image'] = value['Image']
    possibilities = [value]
    if value['HostConfig'].get('OomKillDisable') is None:
        materialized = copy.deepcopy(value)
        materialized['HostConfig']['OomKillDisable'] = False
        possibilities.append(materialized)
    return {digest({k: p[k] for k in ('Config', 'HostConfig', 'Image')}) for p in possibilities}


def validate_observations(before, after, activation, disposition):
    at_ms = activation['at_ns'] // 1000000
    require(before['at_ns'] <= activation['at_ns'] < after['at_ns'], 'observations do not bracket deployment')
    require(before['schema'] == after['schema'], 'schema changed')
    require(before['config'] == after['config'], 'configuration changed')
    require(before['host_namespace'] == after['host_namespace'], 'deployment alias/physical inode mapping changed')
    require(before['repositories'] == after['repositories'], 'repository grants/gates changed')
    require(before['holds'] == after['holds'], 'uncertain holds changed')
    for key, value in before['protection'].items():
        if key != 'frozen_events':
            require(after['protection'][key] == value, 'security/ACL/pool/authority protection changed: ' + key)
    repositories = {r['repository']: r for r in after['repositories']}
    require(not repositories['aias00/stream-agent']['enabled'], 'disabled repository enabled')
    shenyu = repositories['apache/shenyu']
    require(shenyu['enabled'] and shenyu['publication'] == 'gated'
            and shenyu['capability_id'] == 'repo.triage' and shenyu['capability_version'] == '12', 'publication/capability scope drift')
    completed = [s for s in after['scans'] if s['job_key'] == 'reviews:apache/shenyu'
                 and s['created_at'] >= at_ms and s['finished_at'] > s['created_at']
                 and s['status'] == 'COMPLETED' and s['code'] in {'OK', 'COMPLETED_WITH_PREPARATION_ERRORS'}]
    require(completed, 'no ordinary post-deploy scan completed all stages')
    old = {r['delivery_id']: r for r in before['deliveries']}
    current = {r['delivery_id']: r for r in after['deliveries']}
    require(len(old) == len(before['deliveries']) and len(current) == len(after['deliveries']), 'duplicate delivery IDs')
    require(set(old) <= set(current), 'delivery history deleted')
    uncertain = {r['delivery_id'] for r in before['deliveries'] if r['state'] in {'UNKNOWN', 'SUBMITTING'}}
    uncertain.update(h['delivery_id'] for h in before['holds'])
    for ident in uncertain:
        require(current.get(ident) == old.get(ident), 'uncertain publication replay or rewrite')
    new = [r for key, r in current.items() if key not in old]
    require(new and any(r['state'] == 'PUBLISHED' and r['review_id'] and r['updated_at'] >= at_ms for r in new),
            'no new real platform publication receipt; retain waiting/held status')
    require(all(r['state'] not in {'UNKNOWN', 'SUBMITTING'} for r in new), 'new publication uncertainty')
    def key(row):
        return tuple(row[c] for c in ('repository', 'item_number', 'head_sha', 'action'))
    occupied = {key(row) for row in old.values() if row['state'] == 'PUBLISHED'}
    for row in new:
        if row['state'] == 'PUBLISHED':
            require(key(row) not in occupied, 'duplicate publication/head replay')
            occupied.add(key(row))
    require(before['history8453'] == after['history8453'], 'original #8453 Task/Run/recovery/context history changed')
    require(after['old_task'] == before['old_task'] and after['old_run'] == before['old_run']
            and after['old_recovery'] == before['old_recovery'], 'original failure rewritten')
    require(len(after['old_task']) == len(after['old_run']) == 1, 'missing original failure')
    require(after['old_task'][0]['task_id'] == TASK and after['old_task'][0]['run_id'] == RUN
            and after['old_run'][0]['status'] == 'FAILED', 'old failed identity/status drift')
    require(any('ContextBudget$Exceeded' in r['cause_class'] and r['action'] == 'ATTENTION'
                and not r['retry_eligible'] for r in after['old_recovery']), 'deterministic recovery failure not retained')
    require(disposition['task_id'] == TASK and disposition['run_id'] == RUN, 'wrong #8453 disposition identity')
    events = after['events8453']
    require(events and any(e['task_id'] == TASK for e in events), 'old event binding lost')
    latest = max(events, key=lambda e: (e['created_at'], e['event_id']))
    require(disposition['latest_event_id'] == latest['event_id'], 'unbound current #8453 disposition')
    if disposition['state'] == 'HELD':
        require(disposition['reason'] in {'DETERMINISTIC_FROZEN_INPUT', 'SIDE_EFFECTS_NOT_PROVEN', 'CURRENT_PR_NOT_VERIFIED', 'EXISTING_WORK_GATE'}, 'unexplained held disposition')
        require(latest['task_id'] == TASK and latest['state'] == 'RECOVERY_BLOCKED', 'held status not supported by current ledger')
    elif disposition['state'] == 'SUPERSEDED':
        require(latest['task_id'] != TASK and len(events) > 1, 'superseded disposition lacks new immutable event')
    else:
        raise ValueError('new #8453 execution needs separately reviewed current-PR/side-effect/recovery proof; never infer it')
    return {'ordinary_scans': [s['run_id'] for s in completed], 'new_published': [r['delivery_id'] for r in new if r['state'] == 'PUBLISHED'],
            'disposition8453': disposition}


def verify(proof=DATA / 'actual-proof.json'):
    data = read(proof)  # Deliberately fails until real origin evidence exists.
    candidate = read(DATA / 'candidate.json')
    require(data['candidate_sha256'] == sha(DATA / 'candidate.json')
            and candidate['source_inputs'] == input_files(), 'actual proof not bound to reviewed candidate')
    require(data['origin'] == ORIGIN, 'wrong operational owner')
    require(git('branch', '--show-current') == 'fix/pr-review-source-and-context'
            and git('rev-parse', 'HEAD') == data['commit'] and data['commit'] != BASE, 'reviewed local repair commit missing')
    require(not git('status', '--porcelain', '--untracked-files=all'), 'uncommitted repair delivery')
    for name, h in candidate['source_inputs'].items():
        import hashlib, subprocess
        raw = subprocess.check_output(['git', '-C', str(ROOT), 'show', data['commit'] + ':' + name])
        require(hashlib.sha256(raw).hexdigest() == h, 'commit differs from candidate: ' + name)
    activation = read(bound_file(data['activation']))
    require(activation['origin'] == ORIGIN and activation['candidate_sha256'] == data['candidate_sha256'], 'unbound activation')
    baseline = read(bound_file(activation['baseline']))
    placeholder = read(bound_file(activation['helper_mountpoint']))
    from cache_runner import source_for, TOOLS
    require(baseline['host_namespace']['tools_alias'] == source_for(baseline['specs']['runtime'], TOOLS), 'unbound physical helper namespace')
    require(placeholder['path'] == baseline['host_namespace']['tools'] + '/git-supervisor'
            and placeholder['metadata']['size'] == 0 and placeholder['metadata']['nlink'] == 1
            and placeholder['metadata']['uid'] == 995 and placeholder['metadata']['gid'] == 995
            and placeholder['metadata']['mode'] & 0o777 == 0o444
            and placeholder['sha256'] == __import__('hashlib').sha256(b'').hexdigest(),
            'unproved exact empty nested-bind mountpoint')
    desired = read(bound_file(activation['desired']))
    assert_delta(baseline['specs'], desired)
    native_path = bound_file(data['native'])
    require(activation['native_receipt'] == data['native'], 'activation uses different helper qualification')
    native = native_qualification(native_path.parent)
    profiles = read(bound_file(activation['role_helper_probe']))
    for role in ('java', 'runtime'):
        require(profiles[role]['role_image'] == baseline['specs'][role]['Image']
                and profiles[role]['role_user'] == baseline['specs'][role]['Config']['User']
                and profiles[role]['helper_sha256'] == native['binary_sha256']
                and profiles[role]['exit_code'] == 0 and profiles[role]['fixture_id'], 'role ABI/security-profile qualification missing')
    require(native['java_cleanup'] == {'os': 'Linux', 'tests': 30, 'succeeded': 30, 'failed': 0, 'skipped': 0, 'aborted': 0}, 'actual native Java qualification absent')
    require(native['bundle_sha256'] == candidate['native_bundle']['sha256'], 'native Java tests use different source/classes')
    before, after = read(bound_file(data['before'])), read(bound_file(data['after']))
    require(before['schema'] == baseline['schema'] and before['config'] == baseline['config']
            and before['helpers'] == baseline['helpers'] and before['mounted'] == baseline['mounted'], 'unbound baseline observations')
    require(before['service_ids'] == {r: s['Id'] for r, s in baseline['specs'].items()}, 'before service identity mismatch')
    for role in ('java', 'runtime'):
        expected = candidate['roles'][role]['artifact']['sha256']
        require(after['mounted'][role] == expected == activation['roles'][role]['jar_sha256'], 'actual mounted candidate mismatch')
        require(after['service_ids'][role] == activation['roles'][role]['id'], 'actual role instance mismatch')
        require(after['spec_hashes'][role] in expected_spec_hashes(desired[role]), 'current image/config/security/network/mount drift')
        helpers = dict(before['helpers'][role])
        helpers['git-supervisor'] = native['binary_sha256']
        helpers['git-maintenance.sh'] = sha(ROOT / 'scripts/review-source/git-maintenance.sh')
        require(after['helpers'][role] == helpers, 'helper/tool/loader/CA bytes changed beyond reviewed pair')
    for role in ('mysql', 'frontend'):
        require(after['service_ids'][role] == before['service_ids'][role], 'unrelated service restarted')
        require(after['spec_hashes'][role] == before['spec_hashes'][role], 'unrelated service specification changed')
    cache_path = bound_file(data['cache'])
    require(activation['cache_receipt'] == data['cache'], 'cache proof is not this activation receipt')
    cache = read(cache_path)
    require(cache['cache'] == '/private/state/source-cache/shenyu.git', 'wrong cache')
    from cache_runner import source_for
    require(baseline['host_namespace']['cache_alias'] == source_for(baseline['specs']['runtime'], cache['cache'])
            and before['host_namespace'] == baseline['host_namespace']
            and cache['physical_cache'] == baseline['host_namespace']['cache'], 'cache proof not bound to deployed mount')
    require(cache['boundary']['dev'] == baseline['host_namespace']['cache_identity']['dev']
            and cache['boundary']['inode'] == baseline['host_namespace']['cache_identity']['inode'], 'physical cache identity mismatch')
    require(cache['supervisor_sha256'] == native['binary_sha256'], 'cache cleanup used different helper')
    require(baseline['at_ns'] <= cache['completed_ns'] <= activation['at_ns'], 'cache proof outside cutover')
    require(set(cache['removed']) == set(cache['guards']) and 'stream-agent-maintenance-blocked' in cache['removed'], 'marker lifecycle not reconciled')
    require(before['cache_state']['guards']['stream-agent-maintenance-blocked']
            == cache['guards']['stream-agent-maintenance-blocked']['sha256'], 'original preflight marker history changed')
    for name, meta in cache['guards'].items():
        require(re.fullmatch(r'stream-agent-maintenance-(?:blocked|running)|shallow.lock', name), 'broad cleanup scope')
        require(sha(cache_path.parent / name) == meta['sha256'], 'original marker archive mismatch')
    require(len(cache['census']) >= 3 and cache['census'][0]['at_ns'] < cache['census'][1]['at_ns'], 'missing bounded process census')
    for census in cache['census']:
        require(census['inspected'] > 0 and census['pid_namespace'], 'blind census')
        require(all(p['state'] == 'Z' and p['start_ticks'] and p['ppid'] > 0 for p in census['relevant']), 'surviving/unknown source writer')
    require(cache['pins'] and cache['configuration']['entries'] > 0
            and all(v['object_count'] > 0 and re.fullmatch('[a-f0-9]{64}', v['output_sha256']) for v in cache['pins'].values()), 'cache/object/config boundaries unproved')
    require(cache['integrity']['argv'] == ['fsck', '--connectivity-only', '--no-dangling', '--no-reflogs']
            and re.fullmatch('[a-f0-9]{64}', cache['integrity']['output_sha256']), 'cache connectivity verification missing')
    require(set(cache['requested_pins']) == set(cache['pins']) | set(cache['missing_pins_not_fetched'])
            and not set(cache['pins']) & set(cache['missing_pins_not_fetched']), 'incomplete/ambiguous recovery pin inventory')
    state = after['cache_state']
    require(not state['guards'] and state['inode'] == cache['boundary']['inode']
            and state['dev'] == cache['boundary']['dev'] and state['at_ns'] > activation['at_ns'], 'cache re-quarantined/replaced or stale after-proof')
    result = validate_observations(before, after, activation, data['disposition8453'])
    import subprocess
    subprocess.run(['python3', str(FROZEN / 'check.py'), 'scope'], cwd=ROOT, check=True)
    print('ACTUAL_RESTORATION_VERIFIED ' + str(result))
    return result


if __name__ == '__main__':
    try:
        verify()
    except Exception as error:
        raise SystemExit('ACTUAL_REJECTED: ' + str(error))
