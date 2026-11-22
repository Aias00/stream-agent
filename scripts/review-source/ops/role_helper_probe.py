#!/usr/bin/env python3
"""Origin-only exact helper smoke in disposable containers with each role profile.
No production cache/config/network/socket mount enters this fixture.
"""
import copy
import hashlib
import pathlib
import subprocess
import time
from evidence import require, save, sha, digest
from cache_runner import source_for, TOOLS


def fixture_spec(spec, stage, role):
    host = copy.deepcopy(spec['HostConfig'])
    host['Binds'] = [stage + '/helpers:/review/helpers:ro', stage + '/probe-' + role + ':/review/cache:rw',
                     source_for(spec, TOOLS + '/tools') + ':' + TOOLS + '/tools:ro']
    host['NetworkMode'] = 'none'
    host['PortBindings'] = {}
    host['RestartPolicy'] = {'Name': 'no', 'MaximumRetryCount': 0}
    host['ReadonlyRootfs'] = True
    args = ['5000', '/review/cache', '--', TOOLS + '/tools/lib/ld-linux-aarch64.so.1',
            '--library-path', TOOLS + '/tools/lib/aarch64-linux-gnu', TOOLS + '/tools/usr/bin/git', '--version']
    return {'Image': spec['Image'], 'User': spec['Config']['User'],
            'Env': ['PATH=/usr/bin:/bin', 'LC_ALL=C', 'GIT_CONFIG_NOSYSTEM=1', 'GIT_CONFIG_GLOBAL=/dev/null'],
            'Entrypoint': ['/review/helpers/git-supervisor'], 'Cmd': args,
            'WorkingDir': '/review/cache', 'OpenStdin': True, 'StdinOnce': True,
            'AttachStdin': True, 'AttachStdout': True, 'AttachStderr': True,
            'Labels': {'stream-agent.pr-review-repair.fixture': role}, 'HostConfig': host}


def probe(o, specs, stage, folder, helper_hash):
    receipts = {}
    for role in ('java', 'runtime'):
        o.h.reusable.e.vm_tree(stage + '/probe-' + role, {'.owned': (b'isolated helper probe\n', False)})
        name = 'sa-pr-review-helper-' + role + '-' + str(time.time_ns())
        request = fixture_spec(specs[role], stage, role)
        ident = o.b.api('POST', '/containers/create?name=' + name, request)['Id']
        out, err = folder / (role + '-helper.out'), folder / (role + '-helper.err')
        with out.open('wb') as stdout, err.open('wb') as stderr:
            child = subprocess.Popen(['docker', 'start', '-a', '-i', name], stdin=subprocess.PIPE,
                                     stdout=stdout, stderr=stderr)
            try:
                child.wait(timeout=15)
            finally:
                child.stdin.close()
        actual = __import__('json').loads(o.b.docker('inspect', name))[0]
        require(actual['Id'] == ident and not actual['State']['Running'] and actual['State']['ExitCode'] == 0,
                'owned helper fixture did not quiesce')
        require(child.returncode == 0 and err.read_bytes() == b'REVIEW_SOURCE_QUIESCENT_V1 0\n'
                and out.read_bytes().startswith(b'git version '), 'role-profile helper/Git protocol failed')
        receipts[role] = {'fixture_id': ident, 'role_image': specs[role]['Image'], 'role_user': specs[role]['Config']['User'],
                          'host_profile_sha256': digest(request['HostConfig']), 'helper_sha256': helper_hash,
                          'stdout_sha256': sha(out), 'stderr_sha256': sha(err), 'exit_code': actual['State']['ExitCode']}
        o.b.docker('rm', name)  # Exact exited fixture created by this invocation; never --force/prune.
    save(folder / 'role-helper-probe.json', receipts)
    return receipts
