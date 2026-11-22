#!/usr/bin/env python3
"""Construct exact isolated Linux cache diagnostics for the origin cutover.
No arbitrary command/runner or credential input is accepted.
"""
import base64
import hashlib
import json
import pathlib
import subprocess
from evidence import HERE, require, read, save

CACHE = '/private/state/source-cache/shenyu.git'
TOOLS = '/private/pr-recovery'


def source_for(spec, destination):
    mounts = [m for m in spec['Mounts'] if m['Type'] == 'bind'
              and (destination == m['Destination'] or destination.startswith(m['Destination'].rstrip('/') + '/'))]
    require(mounts, 'missing bind namespace')
    mount = max(mounts, key=lambda m: len(m['Destination']))
    return mount['Source'].rstrip('/') + destination.removeprefix(mount['Destination'])


def host_argv(cache_source, stage, archive, apply):
    command = ['colima', 'ssh', '--', 'sudo', '-n', 'python3', stage + '/cache-input/cache_guard.py',
               '--cache', cache_source, '--namespace-map', stage + '/cache-input/namespace.json',
               '--archive', archive + '/result', '--uid', '995', '--pins', stage + '/cache-input/pins.json',
               '--git-command', stage + '/cache-input/git.json', '--supervisor', stage + '/helpers/git-supervisor']
    if apply:
        command += ['--apply', '--expected', stage + '/cache-input-expected/expected.json']
    require(all(__import__('re').fullmatch(r'[A-Za-z0-9/_.:-]+', part) for part in command), 'unsafe VM argument')
    return command


def run_cache(o, baseline, stage, folder):
    specs = baseline['specs']
    require(all(not o.b.info(r)['State']['Running'] for r in ('java', 'runtime')), 'source roles not stopped')
    namespace = baseline['host_namespace']
    require(namespace['cache_alias'] == source_for(specs['runtime'], CACHE) == source_for(specs['java'], CACHE)
            and namespace['tools_alias'] == source_for(specs['runtime'], TOOLS) == source_for(specs['java'], TOOLS),
            'source roles do not share exact cache/tool namespace')
    cache, tools = namespace['cache'], namespace['tools']
    sql = "SELECT DISTINCT head_sha FROM stream_agent.agent_review_event e WHERE repository='apache/shenyu' AND import_id IS NULL AND task_id IS NULL AND NOT EXISTS (SELECT 1 FROM stream_agent.agent_review_event n WHERE n.scope_key=e.scope_key AND n.repository=e.repository AND n.item_number=e.item_number AND n.created_at>e.created_at) UNION SELECT DISTINCT base_sha FROM stream_agent.agent_review_event e WHERE repository='apache/shenyu' AND import_id IS NULL AND task_id IS NULL AND NOT EXISTS (SELECT 1 FROM stream_agent.agent_review_event n WHERE n.scope_key=e.scope_key AND n.repository=e.repository AND n.item_number=e.item_number AND n.created_at>e.created_at) LIMIT 33"
    sql = sql.replace("AND import_id IS NULL AND task_id IS NULL", "AND kind='PR' AND source='GITHUB' AND state IN ('PENDING','PREPARATION_HELD','DISPATCHING','RECOVERING') AND import_id IS NULL AND task_id IS NULL")
    pins = o.b.sql(sql).splitlines()
    require(1 <= len(pins) <= 32, 'pin census missing/exhausted; do not weaken validation')
    command = [tools + '/tools/lib/ld-linux-aarch64.so.1', '--library-path',
               tools + '/tools/lib/aarch64-linux-gnu', tools + '/tools/usr/bin/git']
    inputs = {'cache_guard.py': ((HERE / 'cache_guard.py').read_bytes(), False),
              'host_namespace.py': ((HERE / 'host_namespace.py').read_bytes(), False),
              'pins.json': (json.dumps(pins).encode(), False), 'git.json': (json.dumps(command).encode(), False),
              'namespace.json': (json.dumps({'cache': cache, 'tools': tools, 'logical_cache': CACHE,
                                             'proof': namespace}).encode(), False)}
    o.h.reusable.e.vm_tree(stage + '/cache-input', inputs, uid=0, gid=0)
    # Stage a separate 0700 evidence mount, never write into an old archive.
    receipts = []
    for applying in (False, True):
        name = 'cache-unseal' if applying else 'cache-diagnosis'
        archive = stage + '/' + name
        o.h.reusable.e.vm_tree(archive, {'.owned': (b'pr-review-repair\n', False)}, uid=0, gid=0)
        # Host root can census all /proc identities without adding container/service
        # capabilities. A container with a blind ptrace view must not certify safety.
        args = host_argv(cache, stage, archive, applying)
        result = json.loads(subprocess.check_output(args, timeout=180))
        require(result['cache'] == CACHE and result['pins'] and len(result['census']) >= 3, 'incomplete cache proof')
        receipts.append(result)
        local = folder / name
        local.mkdir(mode=0o700, exist_ok=False)
        # Export exact archived marker bytes only, not raw process/config/database data.
        code = "import pathlib,json,base64; p=pathlib.Path('/e/result'); names=" + repr(list(result['guards']) + list(result['diagnostics'])) + "; print(json.dumps({n:base64.b64encode((p/n).read_bytes()).decode() for n in names}))"
        encoded = json.loads(o.b.docker('run', '--rm', '--pull=never', '--network', 'none', '--read-only',
                    '-v', archive + ':/e:ro', '--entrypoint', 'python3', o.b.PYTHON, '-c', code))
        for guard, text in encoded.items():
            body = base64.b64decode(text, validate=True)
            require(hashlib.sha256(body).hexdigest() == {**result['guards'], **result['diagnostics']}[guard]['sha256'], 'marker archive export mismatch')
            (local / guard).write_bytes(body)
        save(local / 'cache-receipt.json', result)
        if not applying:
            o.h.reusable.e.vm_tree(stage + '/cache-input-expected',
                                  {'expected.json': (json.dumps(result).encode(), False)}, uid=0, gid=0)
    return receipts
