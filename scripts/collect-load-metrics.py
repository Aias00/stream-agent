#!/usr/bin/env python3
"""Capture bounded, per-instance Prometheus series for an isolated load fixture."""
import argparse
import concurrent.futures
import datetime
import json
import os
import signal
import threading
import time
import urllib.request
from urllib.parse import urlsplit

PREFIXES = ('agent_', 'hikaricp_', 'jvm_', 'process_', 'system_',
            'reactor_netty_', 'executor_', 'http_server_requests_')


def scrape(target):
    name, url = target
    began = time.monotonic()
    result = {'instance': name, 'at': datetime.datetime.now(datetime.timezone.utc).isoformat()}
    try:
        with urllib.request.urlopen(url, timeout=2) as response:
            raw = response.read(8 * 1024 * 1024 + 1)
        if len(raw) > 8 * 1024 * 1024:
            raise ValueError('metrics response exceeds limit')
        result['lines'] = [line for line in raw.decode().splitlines() if line.startswith(PREFIXES)]
    except Exception as error:
        # Exception text and URLs can contain credentials; retain only the category.
        result['error'] = type(error).__name__
    result['durationMs'] = (time.monotonic() - began) * 1000
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--target', action='append', required=True, help='unique role-index=http://127.0.0.1:port/actuator/prometheus')
    parser.add_argument('--output', required=True, help='new private JSONL file; existing files are never overwritten')
    parser.add_argument('--interval', type=float, default=5)
    parser.add_argument('--duration', type=float, default=3600)
    args = parser.parse_args()
    if not 2 <= args.interval <= 60 or not 1 <= args.duration <= 7200 or len(args.target) > 32:
        parser.error('interval must be 2–60s, duration 1–7200s, at most 32 targets')
    targets = []
    for item in args.target:
        name, separator, url = item.partition('=')
        parsed = urlsplit(url)
        if not separator or not name or parsed.scheme not in ('http', 'https') or not parsed.hostname or parsed.username or parsed.password or parsed.query or parsed.fragment:
            parser.error('targets require a name and HTTP(S) URL without credentials, query or fragment')
        targets.append((name, url))
    if len({name for name, _ in targets}) != len(targets):
        parser.error('instance names must be unique')
    stopped = threading.Event()
    for sig in (signal.SIGINT, signal.SIGTERM):
        signal.signal(sig, lambda *_: stopped.set())
    descriptor = os.open(args.output, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(descriptor, 'w') as output, concurrent.futures.ThreadPoolExecutor(max_workers=min(8, len(targets))) as pool:
        end = time.monotonic() + args.duration
        while not stopped.is_set() and time.monotonic() < end:
            began = time.monotonic()
            results = list(pool.map(scrape, targets))
            row = {'at': datetime.datetime.now(datetime.timezone.utc).isoformat(),
                   'durationMs': (time.monotonic() - began) * 1000,
                   'missingTargets': sum('error' in result for result in results), 'targets': results}
            output.write(json.dumps(row) + '\n')
            output.flush()
            stopped.wait(max(0, min(args.interval - (time.monotonic() - began), end - time.monotonic())))


if __name__ == '__main__':
    main()
