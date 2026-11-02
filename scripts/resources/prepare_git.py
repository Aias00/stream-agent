#!/usr/bin/env python3
"""Operator-only immutable Git cache preparation; never called by task/model input."""
import argparse
import contextlib
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import signal
import subprocess
import time
import urllib.parse


def remote_url(value):
    url = urllib.parse.urlsplit(value)
    if url.scheme != 'https' or not url.hostname or url.username or url.password or url.query or url.fragment or url.port not in (None, 443) or not url.path.strip('/') or any(ord(c) < 33 for c in value):
        raise ValueError('Expected a credential-free HTTPS repository URL')
    return value


def size(path):
    return sum(p.stat().st_size for p in path.rglob('*') if p.is_file() and not p.is_symlink())


def run(cache, args, timeout=120, max_bytes=1024**3):
    command = ['/usr/bin/git', '--no-replace-objects', '--git-dir=' + str(cache), '-c', 'core.hooksPath=/dev/null', '-c', 'gc.auto=0', '-c', 'maintenance.auto=false', '-c', 'http.followRedirects=false', *args]
    env = {'PATH': '/usr/bin:/bin', 'LC_ALL': 'C', 'GIT_CONFIG_NOSYSTEM': '1', 'GIT_CONFIG_GLOBAL': '/dev/null', 'GIT_TERMINAL_PROMPT': '0', 'GIT_NO_LAZY_FETCH': '1'}
    # Only operator transport proxy settings are inherited; never application/model/admin secrets.
    for name in ('HTTPS_PROXY', 'HTTP_PROXY', 'ALL_PROXY', 'NO_PROXY', 'https_proxy', 'http_proxy', 'all_proxy', 'no_proxy'):
        if name in os.environ: env[name] = os.environ[name]
    with subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, env=env, start_new_session=True) as process:
        deadline = time.monotonic() + timeout
        try:
            while process.poll() is None:
                if time.monotonic() >= deadline or size(cache) > max_bytes:
                    raise RuntimeError('Cache preparation timeout or storage budget exceeded; preserve cache for inspection')
                time.sleep(.1)
            output = process.stdout.read(8193)
            if process.returncode or len(output) > 8192:
                raise RuntimeError('Git preparation failed; no task or alternate version was created')
            return output.decode('utf-8').strip()
        finally:
            if process.poll() is None:
                with contextlib.suppress(ProcessLookupError): os.killpg(process.pid, signal.SIGTERM)
                try: process.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    with contextlib.suppress(ProcessLookupError): os.killpg(process.pid, signal.SIGKILL)
                    process.wait()


def prepare(cache, remote, revisions, timeout=120, max_bytes=1024**3):
    remote = remote_url(remote)
    if not revisions or len(revisions) > 64 or any(not re.fullmatch('[a-f0-9]{40}|[a-f0-9]{64}', v) for v in revisions):
        raise ValueError('Expected 1 to 64 full immutable commit IDs')
    cache = Path(cache).expanduser().absolute()
    if cache.is_symlink(): raise ValueError('Cache cannot be a symbolic link')
    cache.parent.mkdir(parents=True, mode=0o700, exist_ok=True)
    lock = os.open(str(cache) + '.prepare.lock', os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600)
    try:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        if not cache.exists():
            cache.mkdir(mode=0o700)
            run(cache, ['init', '--bare'], timeout, max_bytes)
        if not (cache / 'HEAD').is_file() or not (cache / 'objects').is_dir(): raise ValueError('Expected a bare Git cache')
        if run(cache, ['rev-parse', '--is-bare-repository'], timeout, max_bytes) != 'true': raise ValueError('Expected bare cache')
        origin = cache / 'resource-origin.sha256'
        fingerprint = hashlib.sha256(remote.encode()).hexdigest()
        if origin.is_symlink(): raise ValueError('Invalid cache ownership metadata')
        if origin.exists():
            if origin.read_text().strip() != fingerprint: raise ValueError('Cache belongs to another source')
        else:
            # Do not adopt an unowned cache containing other operators' data.
            if run(cache, ['for-each-ref', '--count=1', '--format=%(refname)'], timeout, max_bytes): raise ValueError('Refusing to adopt an existing populated cache without source ownership')
            fd = os.open(origin, os.O_CREAT | os.O_EXCL | os.O_WRONLY | os.O_NOFOLLOW, 0o600)
            with os.fdopen(fd, 'w') as output: output.write(fingerprint + '\n')
        refs = run(cache, ['for-each-ref', '--format=%(refname)', 'refs/resource-versions/'], timeout, max_bytes).splitlines()
        requested = set(revisions)
        if len(set(refs) | {'refs/resource-versions/' + v for v in requested}) > 64: raise ValueError('Pinned version capacity reached; do not delete live references to bypass it')
        prepared = []
        for revision in dict.fromkeys(revisions):
            pin = 'refs/resource-versions/' + revision
            try:
                present = run(cache, ['cat-file', '-t', revision], timeout, max_bytes) == 'commit'
            except RuntimeError: present = False
            if not present:
                run(cache, ['fetch', '--quiet', '--no-tags', '--depth=1', remote, revision + ':' + pin], timeout, max_bytes)
            if run(cache, ['cat-file', '-t', revision], timeout, max_bytes) != 'commit': raise ValueError('Version is not a commit')
            run(cache, ['update-ref', pin, revision], timeout, max_bytes)
            prepared.append(revision)
        used = size(cache)
        if used > max_bytes: raise RuntimeError('Cache storage budget exceeded; preserve existing versions for inspection')
        return {'status': 'READY', 'versions': prepared, 'cache_bytes': used, 'checkout_created': False}
    finally:
        os.close(lock)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--cache', required=True)
    parser.add_argument('--remote', required=True)
    parser.add_argument('--revision', action='append', required=True)
    parser.add_argument('--timeout', type=int, default=120)
    parser.add_argument('--max-mib', type=int, default=1024)
    args = parser.parse_args()
    if not 1 <= args.timeout <= 600 or not 1 <= args.max_mib <= 10240: parser.error('Invalid preparation budget')
    # Forward service termination through finally to our own Git process group.
    def stop(*_): raise KeyboardInterrupt()
    signal.signal(signal.SIGTERM, stop)
    try: print(json.dumps(prepare(args.cache, args.remote, args.revision, args.timeout, args.max_mib * 1024**2)))
    except (ValueError, RuntimeError, OSError, KeyboardInterrupt):
        print(json.dumps({'status': 'FAILED', 'message': 'Preparation rejected or unavailable; inspect source configuration and retain existing cache'}))
        return 1
    return 0


if __name__ == '__main__': raise SystemExit(main())
