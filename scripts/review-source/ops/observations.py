#!/usr/bin/env python3
"""Origin-only curated read projections. Never export prompts, bodies, credentials or raw DB."""
import argparse
import json
import pathlib
import re
import time
from evidence import require, read, save, sha, pin, HERE
from origin_ops import origin_only, load_primitives, capture, ORIGIN

TASK = 'bf5f18f5-b5fd-4bf3-a2a3-82ed31929cd0'
RUN = 'a9d7cc8d-1d99-4ed5-b2ee-105cee8b495a'


def rows(o, table, columns, where='1=1', limit=2000):
    require(re.fullmatch('[a-z_]+', table) and all(re.fullmatch('[a-z_]+', c) for c in columns), 'SQL identifier')
    projection = ','.join("'" + c + "',`" + c + '`' for c in columns)
    text = o.b.sql('SELECT JSON_OBJECT(' + projection + ') FROM stream_agent.' + table
                   + ' WHERE ' + where + ' LIMIT ' + str(limit + 1))
    result = [json.loads(line) for line in text.splitlines() if line]
    require(len(result) <= limit, 'observation bound exhausted')
    return result


def history(o):
    result = {}
    for table, predicate in [('agent_api_task', "task_id='" + TASK + "'"),
                             ('agent_run', "run_id='" + RUN + "'"),
                             ('agent_run_recovery_decision', "run_id='" + RUN + "'"),
                             ('agent_api_task_context', "task_id='" + TASK + "'")]:
        columns = o.original_columns(table)
        require(columns and all(re.fullmatch('[a-z][a-z0-9_]*', c) for c in columns), 'history column')
        expression = 'JSON_ARRAY(' + ','.join('IF(`' + c + '` IS NULL,NULL,HEX(CAST(`' + c + '` AS BINARY)))' for c in columns) + ')'
        hashes = o.b.sql('SELECT SHA2(CAST(' + expression + ' AS CHAR CHARACTER SET utf8mb4),256) FROM stream_agent.'
                         + table + ' WHERE ' + predicate + ' ORDER BY 1').splitlines()
        require(hashes and all(re.fullmatch('[a-f0-9]{64}', h) for h in hashes), 'missing original failure history')
        result[table] = hashes
    return result


def observe(o):
    captured = capture(o)
    specs = captured.pop('specs')
    captured['service_ids'] = {r: s['Id'] for r, s in specs.items()}
    captured['spec_hashes'] = {r: o.spec_digest(s) for r, s in specs.items()}
    captured['history8453'] = history(o)
    captured['old_task'] = rows(o, 'agent_api_task', ['task_id', 'run_id', 'result_status', 'error_code'], "task_id='" + TASK + "'", 1)
    captured['old_run'] = rows(o, 'agent_run', ['run_id', 'status'], "run_id='" + RUN + "'", 1)
    captured['old_recovery'] = rows(o, 'agent_run_recovery_decision',
            ['run_id', 'original_code', 'cause_class', 'action', 'retry_eligible', 'terminal'], "run_id='" + RUN + "'", 10)
    captured['events8453'] = rows(o, 'agent_review_event', ['event_id', 'state', 'task_id', 'head_sha', 'base_sha', 'created_at', 'updated_at'],
                                  "repository='apache/shenyu' AND item_number=8453", 100)
    captured['scans'] = rows(o, 'agent_application_schedule_run',
            ['run_id', 'job_key', 'status', 'code', 'created_at', 'finished_at'],
            "job_key='reviews:apache/shenyu' AND created_at>" + str(int(time.time() * 1000) - 48 * 3600000), 100)
    captured['deliveries'] = rows(o, 'agent_review_delivery',
            ['delivery_id', 'repository', 'item_number', 'event_id', 'head_sha', 'action', 'state', 'review_id', 'updated_at'],
            "repository='apache/shenyu'", 2000)
    captured['followups'] = rows(o, 'agent_review_followup', ['event_id', 'state', 'checked_at', 'due_at'], '1=1', 2000)
    captured['repositories'] = rows(o, 'agent_review_repository',
            ['repository', 'capability_id', 'capability_version', 'publication', 'enabled'], '1=1', 100)
    captured['holds'] = rows(o, 'agent_review_delivery_hold', ['delivery_id'], '1=1', 2000)
    code = """import pathlib,os,json,hashlib,time,stat
p=pathlib.Path('/private/state/source-cache/shenyu.git')
guards={}
for n in ['stream-agent-maintenance-blocked','stream-agent-maintenance-running','shallow.lock']:
 if not os.path.lexists(p/n): continue
 f=os.open(p/n,os.O_RDONLY|os.O_NOFOLLOW)
 try:
  s=os.fstat(f)
  if not stat.S_ISREG(s.st_mode) or s.st_size>65536: raise RuntimeError('unsafe guard observation')
  body=os.read(f,65537)
  t=os.stat(p/n,follow_symlinks=False)
  if (s.st_dev,s.st_ino,s.st_size,s.st_mtime_ns,s.st_ctime_ns)!=(t.st_dev,t.st_ino,t.st_size,t.st_mtime_ns,t.st_ctime_ns): raise RuntimeError('guard changed')
  guards[n]=hashlib.sha256(body).hexdigest()
 finally: os.close(f)
print(json.dumps({'dev':p.stat().st_dev,'inode':p.stat().st_ino,'at_ns':time.time_ns(),'guards':guards}))
"""
    captured['cache_state'] = json.loads(o.b.docker('run', '--rm', '--pull=never', '--network', 'none', '--read-only',
            '--volumes-from', 'sa-mm-runtime:ro', '--entrypoint', 'python3', o.b.PYTHON, '-c', code))
    return captured


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--origin-session', required=True)
    parser.add_argument('--output', type=pathlib.Path, required=True)
    args = parser.parse_args()
    origin_only(args.origin_session)
    o = load_primitives()
    lock = o.b.lock()
    require(not args.output.exists(), 'observation is immutable')
    result = observe(o)
    save(args.output, result)
    args.output.chmod(0o600)
