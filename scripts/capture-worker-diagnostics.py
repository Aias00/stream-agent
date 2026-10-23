#!/usr/bin/env python3
"""Bounded, private diagnostics for an explicitly configured isolated fake deployment."""
import argparse
import configparser
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import time
import urllib.parse
import urllib.request


def private_file(name):
    path = Path(name)
    info = path.lstat()
    if not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or info.st_mode & 0o077 or info.st_size > 65536:
        raise ValueError('private_configuration_required')
    return path


def local_url(value):
    url = urllib.parse.urlsplit(value)
    if url.scheme not in ('http', 'https') or url.hostname not in ('127.0.0.1', 'localhost', '::1') or url.username or url.password or url.query or url.fragment:
        raise ValueError('loopback_url_required')
    return value


def read_url(url):
    # Do not follow a redirect from an isolated endpoint into another environment.
    class NoRedirect(urllib.request.HTTPRedirectHandler):
        def redirect_request(self, *args, **kwargs):
            return None
    with urllib.request.build_opener(NoRedirect).open(url, timeout=3) as response:
        data = response.read(4 * 1024 * 1024 + 1)
        if len(data) > 4 * 1024 * 1024:
            raise ValueError('response_budget_exceeded')
        return data.decode('utf-8')


def metrics(text):
    values = {}
    for line in text.splitlines():
        if line.startswith(('hikaricp_connections', 'hikaricp_connections_pending', 'hikaricp_connections_timeout_total',
                            'agent_worker_active ', 'agent_runtime_connections ', 'agent_worker_phase_seconds_count', 'agent_worker_phase_seconds_sum',
                            'process_cpu_usage ', 'jvm_threads_live_threads ', 'jvm_gc_pause_seconds_count', 'jvm_gc_pause_seconds_sum')):
            if '_bucket{' in line:
                continue
            name, value = line.rsplit(' ', 1)
            if value not in ('NaN', '+Inf', '-Inf'):
                values[name] = float(value)
    return values


def pressure(current, previous):
    waiting = any(v > 0 for k, v in current.items() if k.startswith('hikaricp_connections_pending{'))
    timeout = any(v > previous.get(k, v) for k, v in current.items() if k.startswith('hikaricp_connections_timeout_total{'))
    return waiting, timeout


class Capture:
    def __init__(self, config, root):
        self.config, self.root = config, root
        self.database = config['database']
        if not re.fullmatch(r'agent_test_[A-Za-z0-9_]{1,100}', self.database):
            raise ValueError('isolated_test_database_required')
        client = private_file(config['mysqlDefaultsFile'])
        parsed = configparser.ConfigParser(interpolation=None)
        parsed.read(client)
        host = parsed['client'].get('host', '').strip(chr(34) + chr(39))
        if host not in ('127.0.0.1', 'localhost', '::1'):
            raise ValueError('loopback_mysql_required')
        self.mysql = [config['mysqlBinary'], '--defaults-file=' + str(client.resolve()), '--protocol=TCP', '--batch', '--raw', '--database=' + self.database]
        self.nodes = config['nodes']
        if not isinstance(self.nodes, list) or not 1 <= len(self.nodes) <= 16:
            raise ValueError('invalid_node_count')
        for node in self.nodes:
            local_url(node['metricsUrl'])
            if node['role'] == 'worker' and not (Path(node['javaHome']) / 'bin/jcmd').is_file():
                raise ValueError('worker_jcmd_required')
            if node['role'] not in ('worker', 'runtime', 'gateway') or type(node['pid']) is not int or node['pid'] <= 0:
                raise ValueError('invalid_node')
            # The attach operation must address this user's explicitly supplied Java processes.
            result = subprocess.run(['ps', '-o', 'uid=,comm=', '-p', str(node['pid'])], capture_output=True, text=True, timeout=3)
            parts = result.stdout.strip().split(None, 1)
            if len(parts) != 2 or int(parts[0]) != os.getuid() or Path(parts[1]).name != 'java':
                raise ValueError('owned_java_process_required')
        probe = json.loads(read_url(local_url(config['probeOrigin']).rstrip('/') + '/api/config'))
        if probe.get('mode') != 'fake' or probe.get('auth_required') is not True:
            raise ValueError('authenticated_fake_deployment_required')

    def sql(self, query):
        started = time.monotonic()
        at = time.time()
        result = subprocess.run(self.mysql + ['-e', query], capture_output=True, text=True, timeout=5)
        # Never retain stderr, command arguments, raw SQL text or connection configuration.
        return {'at': at, 'durationSeconds': time.monotonic() - started, 'ok': result.returncode == 0, 'returnCode': result.returncode, 'rows': result.stdout[:1024 * 1024] if result.returncode == 0 else ''}

    def snapshot(self, number, reason):
        directory = self.root / ('snapshot-' + str(number))
        directory.mkdir(mode=0o700)
        started = time.monotonic()
        data = {'at': time.time(), 'reason': reason, 'threads': []}
        queries = {
            'transactions': "SELECT trx_id,trx_state,trx_started,trx_wait_started,trx_mysql_thread_id,trx_rows_locked,trx_rows_modified FROM information_schema.innodb_trx WHERE trx_mysql_thread_id IN (SELECT ID FROM information_schema.processlist WHERE DB='" + self.database + "') LIMIT 100",
            'locks': "SELECT ENGINE_TRANSACTION_ID,THREAD_ID,OBJECT_NAME,INDEX_NAME,LOCK_TYPE,LOCK_MODE,LOCK_STATUS FROM performance_schema.data_locks WHERE OBJECT_SCHEMA='" + self.database + "' LIMIT 100",
            'sessions': "SELECT ID,COMMAND,TIME,STATE FROM information_schema.processlist WHERE DB='" + self.database + "' LIMIT 100",
            'digests': "SELECT CASE WHEN DIGEST_TEXT LIKE '%agent_org_%' THEN 'organization' WHEN DIGEST_TEXT LIKE '%agent_session%' THEN 'session' WHEN DIGEST_TEXT LIKE '%agent_event%' THEN 'output' WHEN DIGEST_TEXT LIKE '%agent_run%' THEN 'run' ELSE 'other' END statement_group,DIGEST,COUNT_STAR,SUM_TIMER_WAIT,SUM_LOCK_TIME,SUM_ROWS_EXAMINED,SUM_ROWS_SENT FROM performance_schema.events_statements_summary_by_digest WHERE SCHEMA_NAME='" + self.database + "' ORDER BY SUM_TIMER_WAIT DESC LIMIT 40",
        }
        for key, query in queries.items():
            try:
                data[key] = self.sql(query)
            except Exception as failure:
                data[key] = {'ok': False, 'errorClass': type(failure).__name__}
        for index, node in enumerate(self.nodes):
            if node['role'] != 'worker':
                continue
            path = (directory / ('worker-' + str(index) + '-threads.json')).resolve()
            try:
                jcmd = str(Path(node['javaHome']) / 'bin/jcmd')
                result = subprocess.run([jcmd, str(node['pid']), 'Thread.dump_to_file', '-format=json', str(path)], capture_output=True, timeout=8)
                truncated = path.exists() and path.stat().st_size > 8 * 1024 * 1024
                if truncated:
                    with path.open('r+b') as output:
                        output.truncate(8 * 1024 * 1024)
                data['threads'].append({'node': index, 'ok': result.returncode == 0, 'truncated': truncated})
            except Exception as failure:
                data['threads'].append({'node': index, 'ok': False, 'errorClass': type(failure).__name__})
        data['durationSeconds'] = time.monotonic() - started
        data['complete'] = all(data[k]['ok'] for k in queries) and all(t['ok'] and not t['truncated'] for t in data['threads'])
        (directory / 'snapshot.json').write_text(json.dumps(data, indent=2) + '\n')
        return data['complete']


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--config', required=True)
    parser.add_argument('--output', required=True, help='New private evidence directory')
    parser.add_argument('--duration-seconds', type=int, default=3600)
    parser.add_argument('--interval-seconds', type=int, default=2)
    parser.add_argument('--max-snapshots', type=int, default=6)
    args = parser.parse_args()
    if not 1 <= args.duration_seconds <= 7200 or not 1 <= args.interval_seconds <= 60 or not 1 <= args.max_snapshots <= 12:
        parser.error('invalid_capture_bounds')
    os.umask(0o077)
    root = Path(args.output)
    root.mkdir(mode=0o700, exist_ok=False)
    summary = {'samples': 0, 'sampleErrors': 0, 'snapshots': 0, 'captureErrors': 0, 'complete': False}
    try:
        config = json.loads(private_file(args.config).read_text())
        capture = Capture(config, root)
        previous, consecutive = {}, 0
        end = time.monotonic() + args.duration_seconds
        last_snapshot = -float('inf')
        with (root / 'samples.jsonl').open('w') as output:
            while time.monotonic() < end:
                started = time.monotonic()
                row = {'at': time.time(), 'nodes': []}
                waiting = timed_out = False
                for index, node in enumerate(capture.nodes):
                    try:
                        values = metrics(read_url(node['metricsUrl']))
                        if not any(k.startswith('hikaricp_connections_pending{') for k in values):
                            raise ValueError('required_pool_metrics_missing')
                        if node['role'] == 'worker' and not any(k.startswith('agent_worker_phase_seconds_count{') for k in values):
                            raise ValueError('required_phase_metrics_missing')
                        pending, expired = pressure(values, previous.get(index, {}))
                        previous[index] = values
                        waiting |= pending
                        timed_out |= expired
                        row['nodes'].append({'index': index, 'role': node['role'], 'metrics': values})
                    except Exception as failure:
                        summary['sampleErrors'] += 1
                        row['nodes'].append({'index': index, 'errorClass': type(failure).__name__})
                try:
                    pids = ','.join(str(n['pid']) for n in capture.nodes)
                    row['host'] = {'loadAverage': os.getloadavg(), 'processResources': subprocess.check_output(['ps', '-o', 'pid=,rss=,pcpu=', '-p', pids], text=True, timeout=3)}
                except Exception as failure:
                    row['host'] = {'errorClass': type(failure).__name__}
                consecutive = consecutive + 1 if waiting else 0
                summary['samples'] += 1
                output.write(json.dumps(row) + '\n')
                output.flush()
                if output.tell() > 256 * 1024 * 1024:
                    raise ValueError('sampling_storage_budget_exceeded')
                if summary['snapshots'] < args.max_snapshots and (timed_out or consecutive >= 3 or summary['samples'] == 1) and (timed_out or time.monotonic() - last_snapshot >= 60):
                    reason = 'baseline' if summary['samples'] == 1 else 'connection_timeout' if timed_out else 'sustained_wait'
                    captured = capture.snapshot(summary['snapshots'], reason)
                    summary['captureErrors'] += int(not captured)
                    summary['snapshots'] += 1
                    if reason != 'baseline':
                        last_snapshot = time.monotonic()
                time.sleep(max(0, min(args.interval_seconds - (time.monotonic() - started), end - time.monotonic())))
        summary['complete'] = True
        return 0 if not summary['sampleErrors'] and not summary['captureErrors'] else 1
    except Exception as failure:
        summary['errorClass'] = type(failure).__name__
        return 1
    finally:
        (root / 'summary.json').write_text(json.dumps(summary, indent=2) + '\n')


if __name__ == '__main__':
    raise SystemExit(main())
