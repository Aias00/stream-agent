#!/usr/bin/env python3
"""Origin-only guarded rollback to this invocation's fresh private baseline.
Preserve/re-establish quarantine first. Never auto-replay, force-stop or unseal.
"""
import argparse
import json
import pathlib
import subprocess
import time
import copy
from evidence import HERE, require, read, save
from origin_ops import origin_only, load_primitives, ROLES
from cache_runner import source_for, CACHE


def rollback(o, folder):
    baseline = read(folder / 'baseline.private.json')
    desired = read(folder / 'desired.private.json') if (folder / 'desired.private.json').exists() else baseline['specs']
    now = o.specs()
    def comparable(spec):
        normalized = copy.deepcopy(spec)
        normalized['Config']['Image'] = normalized['Image']
        if normalized['HostConfig'].get('OomKillDisable') is None:
            normalized['HostConfig']['OomKillDisable'] = False
        return o.spec_digest(normalized)
    for role in ROLES:
        require(any(comparable(now[role]) == comparable(specs[role])
                    for specs in (baseline['specs'], desired)), 'unrelated/newer deployment: do not roll back')
    require(o.b.history() == baseline['schema'], 'schema drift: no rollback')
    stage = o.b.VM + '/java-consumer-replacement/pr-review-rollback-' + str(time.time_ns())
    proof = baseline['host_namespace']
    require(proof['cache_alias'] == source_for(baseline['specs']['runtime'], CACHE)
            == source_for(baseline['specs']['java'], CACHE), 'cache ownership namespace changed')
    cache = proof['cache']
    namespace = json.dumps({'cache': cache, 'logical_cache': CACHE, 'proof': proof}).encode()
    o.h.reusable.e.vm_tree(stage, {'cache_guard.py': ((HERE / 'cache_guard.py').read_bytes(), False),
                                 'host_namespace.py': ((HERE / 'host_namespace.py').read_bytes(), False),
                                 'helper_mountpoint.py': ((HERE / 'helper_mountpoint.py').read_bytes(), False),
                                 'namespace.json': (namespace, False)}, uid=0, gid=0)
    with o.fence(300) as gate:
        require(gate.poll() is None and not any(o.activity().values()), 'not safely idle; never force stop')
        o.h.reusable.graceful_stop(*ROLES)
    command = ['colima', 'ssh', '--', 'sudo', '-n', 'python3',
        stage + '/cache_guard.py', '--cache', cache, '--namespace-map', stage + '/namespace.json',
        '--uid', '995', '--seal-only']
    require(all(__import__('re').fullmatch(r'[A-Za-z0-9/_.:-]+', part) for part in command), 'unsafe VM argument')
    sealed = json.loads(subprocess.check_output(command, timeout=30))
    mountpoint = folder / 'helper-mountpoint.private.json'
    if mountpoint.exists():
        o.h.reusable.e.vm_tree(stage + '/owned-mountpoint',
                {'proof.json': (mountpoint.read_bytes(), False)}, uid=0, gid=0)
        subprocess.run(['colima', 'ssh', '--', 'sudo', '-n', 'python3',
                stage + '/helper_mountpoint.py', '--remove-proof',
                stage + '/owned-mountpoint/proof.json'], check=True, timeout=30)
    ledgers, frozen = o.ledger_snapshot(), o.frozen_database()
    for role in ROLES:
        o.b.recreate(role, baseline['specs'][role])
    o.assert_ledgers(ledgers)
    o.assert_frozen(frozen)
    with o.fence(60):
        for role in ROLES:
            o.b.docker('start', 'sa-mm-' + role)
        o.b.health()
        require(all(o.mounted(r) == baseline['mounted'][r] for r in ROLES), 'rollback mount mismatch')
        require(o.b.history() == baseline['schema'], 'rollback schema mismatch')
        o.unchanged_specs(o.specs(), baseline['specs'])
        require(all(o.b.info(r)['Id'] == baseline['specs'][r]['Id'] for r in ('mysql', 'frontend')), 'unrelated service changed')
    save(folder / ('rollback-' + str(time.time_ns()) + '.json'), {'marker': sealed, 'mounted': baseline['mounted'], 'stage': stage})


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--origin-session', required=True)
    parser.add_argument('--evidence', type=pathlib.Path, required=True)
    args = parser.parse_args()
    origin_only(args.origin_session)
    o = load_primitives()
    lock = o.b.lock()
    rollback(o, args.evidence)
