#!/usr/bin/env python3
"""Origin-only Linux cache operation. Offline fixture tests may call its primitives.

Run in the cache/PID namespace after both source roles are gracefully stopped,
with the host operations lock retained by origin_ops.py. No stale PID is killed.
"""
import argparse
import contextlib
import fcntl
import hashlib
import json
import os
import pathlib
import platform
import re
import stat
import subprocess
import tempfile
import time

GUARDS = ('stream-agent-maintenance-blocked', 'stream-agent-maintenance-running', 'shallow.lock')
CACHE = '/private/state/source-cache/shenyu.git'


def require(value, reason):
    if not value:
        raise RuntimeError(reason)


def metadata(path):
    st = os.lstat(path)
    require(stat.S_ISREG(st.st_mode) and st.st_nlink == 1, 'nonregular/hardlinked guard')
    require(st.st_size <= 65536, 'guard exceeds archive bound')
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW)
    try:
        body = os.read(fd, 65537)
        def identity(value):
            return (value.st_dev, value.st_ino, value.st_mode, value.st_uid, value.st_gid,
                    value.st_size, value.st_mtime_ns, value.st_ctime_ns, value.st_nlink)
        require(identity(os.fstat(fd)) == identity(st) and identity(os.lstat(path)) == identity(st),
                'guard changed while reading')
    finally:
        os.close(fd)
    return {'dev': st.st_dev, 'inode': st.st_ino, 'uid': st.st_uid, 'gid': st.st_gid,
            'mode': st.st_mode, 'size': st.st_size, 'mtime_ns': st.st_mtime_ns,
            'ctime_ns': st.st_ctime_ns, 'sha256': hashlib.sha256(body).hexdigest()}, body


@contextlib.contextmanager
def locks(cache):
    held = []
    try:
        for name in ('stream-agent-fetch.lock', 'stream-agent-process.lock'):
            try:
                fd = os.open(cache / name, os.O_RDWR | os.O_NOFOLLOW)
            except FileNotFoundError:
                fd = os.open(cache / name, os.O_RDWR | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
                os.fchown(fd, cache.stat().st_uid, cache.stat().st_gid)
            held.append(fd)
            st = os.fstat(fd)
            require(stat.S_ISREG(st.st_mode) and st.st_nlink == 1
                    and st.st_uid == cache.stat().st_uid and not st.st_mode & stat.S_IWOTH, 'invalid lock file')
            fcntl.lockf(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        yield
    finally:
        for fd in reversed(held):
            os.close(fd)


def boundaries(cache, uid):
    require(cache.is_absolute() and str(cache) == os.path.normpath(cache), 'noncanonical cache')
    for path in (cache, *cache.parents):
        require(not path.is_symlink(), 'symlink ancestor')
    require((cache / 'HEAD').is_file() and (cache / 'objects').is_dir(), 'not a bare cache')
    for name in ('objects/info/alternates', 'objects/info/http-alternates'):
        require(not os.path.lexists(cache / name), 'external object boundary')
    head = (cache / 'HEAD').read_bytes()
    require(len(head) <= 4096 and re.fullmatch(rb'(?:ref: refs/[A-Za-z0-9/_.,-]+|[a-f0-9]{40}|[a-f0-9]{64})\n?', head), 'invalid HEAD boundary')
    count = 0
    for directory, dirs, files in os.walk(cache, followlinks=False):
        for name in dirs + files:
            count += 1
            require(count <= 200000, 'cache walk exhausted')
            st = os.lstat(pathlib.Path(directory) / name)
            require(st.st_uid == uid and (stat.S_ISDIR(st.st_mode) or stat.S_ISREG(st.st_mode)),
                    'cache ownership/type boundary')
            require(not st.st_mode & stat.S_IWOTH, 'world writable cache entry')
            path = pathlib.Path(directory) / name
            if stat.S_ISREG(st.st_mode) and path.is_relative_to(cache / 'refs'):
                require(st.st_size <= 128 and re.fullmatch(rb'(?:[a-f0-9]{40}|[a-f0-9]{64})\n?', path.read_bytes()), 'invalid ref or unresolved ref lock')
            if stat.S_ISREG(st.st_mode) and name == 'shallow':
                require(st.st_size <= 1024 * 1024 and all(re.fullmatch(rb'[a-f0-9]{40}|[a-f0-9]{64}', line)
                        for line in path.read_bytes().splitlines()), 'invalid shallow boundary')
            if name.endswith('.lock'):
                require(name in {'stream-agent-fetch.lock', 'stream-agent-process.lock', 'shallow.lock'}
                        or name.startswith('stream-agent-aborted-'), 'unresolved maintenance lock: keep sealed')
    require(cache.stat().st_uid == uid, 'cache owner changed')
    return {'entries': count, 'uid': uid, 'dev': cache.stat().st_dev, 'inode': cache.stat().st_ino}


def census(cache, proc=pathlib.Path('/proc')):
    """No environments or command lines are read/returned. Any blind spot fails closed."""
    relevant = []
    inspected = 0
    until = time.monotonic() + 10
    aliases = {str(cache), CACHE}
    identities = {(cache.stat().st_dev, cache.stat().st_ino)}
    for directory, dirs, files in os.walk(cache, followlinks=False):
        for name in dirs + files:
            st = os.stat(pathlib.Path(directory) / name, follow_symlinks=False)
            identities.add((st.st_dev, st.st_ino))
            require(len(identities) <= 200001, 'census inode bound exhausted')
    def inside(target):
        return any(target == root or target.startswith(root + '/') for root in aliases)
    for path in sorted(proc.iterdir()):
        require(time.monotonic() < until and inspected <= 32768, 'process census budget exhausted')
        if not path.name.isdigit() or int(path.name) == os.getpid():
            continue
        try:
            before = (path / 'stat').read_text()
            fields = before.rsplit(')', 1)[1].split()
            comm = before.split('(', 1)[1].rsplit(')', 1)[0]
            references = []
            if int(fields[6]) & 0x00200000:  # PF_KTHREAD: no userspace cwd/files/executable.
                inspected += 1
                continue
            if fields[0] == 'Z':
                inspected += 1
                if re.search(r'git|supervisor', comm):
                    relevant.append({'pid': int(path.name), 'start_ticks': fields[19],
                                     'state': 'Z', 'ppid': int(fields[1]),
                                     'pgid': int(fields[2]), 'sid': int(fields[3]),
                                     'uid': path.stat().st_uid, 'references': [],
                                     'source_executable': True})
                continue
            cwd = os.readlink(path / 'cwd')
            if inside(cwd) or (os.stat(path / 'cwd').st_dev, os.stat(path / 'cwd').st_ino) in identities:
                references.append('cwd')
            for fd in (path / 'fd').iterdir():
                require(time.monotonic() < until, 'fd census budget exhausted')
                try:
                    target = os.readlink(fd)
                    st = os.stat(fd)
                    if inside(target) or (st.st_dev, st.st_ino) in identities:
                        flags = (path / 'fdinfo' / fd.name).read_text()
                        mode = int(re.search(r'^flags:\s+([0-7]+)$', flags, re.M).group(1), 8) & 3
                        references.append('fd:' + str(mode))
                except FileNotFoundError:
                    continue
            with (path / 'maps').open() as stream:
                maps = stream.read(16 * 1024 * 1024 + 1)
            require(len(maps) < 16 * 1024 * 1024, 'mapping census exhausted')
            for line in maps.splitlines():
                columns = line.split(None, 5)
                major, minor = (int(n, 16) for n in columns[3].split(':'))
                if (os.makedev(major, minor), int(columns[4])) in identities or any(root in line for root in aliases):
                    references.append('mapped')
                    break
            after = (path / 'stat').read_text().rsplit(')', 1)[1].split()
            require(fields[19] == after[19], 'process identity changed')
            inspected += 1
            if references or re.search(r'git|supervisor', comm):
                row = {'pid': int(path.name), 'start_ticks': fields[19], 'state': fields[0],
                       'ppid': int(fields[1]), 'pgid': int(fields[2]), 'sid': int(fields[3]),
                       'uid': path.stat().st_uid, 'references': references,
                       'source_executable': bool(re.search(r'git|supervisor', comm))}
                relevant.append(row)
        except FileNotFoundError:
            # A genuinely exited process cannot remain a writer. PID reuse is not inferred.
            require(not path.exists(), 'process became uninspectable')
    require(inspected > 0, 'empty or blind PID namespace')
    for row in relevant:
        require(row['state'] == 'Z', 'live or unknown source/cache process')
        require((proc / str(row['ppid'])).exists(), 'zombie has unknown reaping owner')
    return {'pid_namespace': os.readlink('/proc/self/ns/pid'),
            'inspected': inspected, 'relevant': relevant, 'at_ns': time.time_ns()}


def configuration(raw):
    require(raw.endswith(b'\0'), 'unterminated Git config')
    fixed = {'core.bare': {'true'}, 'core.repositoryformatversion': {'0', '1'},
             'core.sharedrepository': {'0640'}, 'remote.origin.tagopt': {'--no-tags'},
             'gc.auto': {'0'}, 'maintenance.auto': {'false'}, 'fetch.prune': {'false'},
             'extensions.objectformat': {'sha1', 'sha256'},
             'remote.origin.url': {'https://github.com/apache/shenyu.git'},
             'remote.origin.fetch': {'+refs/*:refs/*', '+refs/heads/*:refs/remotes/origin/*'},
             'remote.origin.mirror': {'true'}}
    for key in ('core.filemode', 'core.logallrefupdates', 'core.ignorecase', 'core.precomposeunicode'):
        fixed[key] = {'true', 'false'}
    count = 0
    for row in raw[:-1].decode('utf-8').split('\0'):
        key, value = row.split('\n', 1)
        require(key in fixed and value in fixed[key], 'unsafe local Git configuration')
        count += 1
    return {'entries': count, 'sha256': hashlib.sha256(raw).hexdigest()}


def seal_only(cache, uid):
    boundaries(cache, uid)
    path = cache / GUARDS[0]
    try:
        fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
    except FileExistsError:
        return metadata(path)[0]  # Never overwrite or follow an existing marker.
    try:
        os.fchown(fd, cache.stat().st_uid, cache.stat().st_gid)
        os.write(fd, b'REVIEW_SOURCE_ROLLBACK_RECONCILIATION_REQUIRED\n')
        os.fsync(fd)
    finally:
        os.close(fd)
    fd = os.open(cache, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)
    return metadata(path)[0]


def offline_git(cache, supervisor, command, args, missing_ok=False):
    # A separate owned scratch directory permits the reviewed supervisor to prove
    # subprocess cleanup while the real cache remains guarded and locked.
    fixed = ['--no-replace-objects', '--git-dir=' + str(cache), '-c', 'core.hooksPath=/dev/null',
             '-c', 'credential.helper=', '-c', 'protocol.allow=never', '-c', 'protocol.https.allow=never',
             '-c', 'gc.auto=0', '-c', 'maintenance.auto=false', '-c', 'submodule.recurse=false']
    env = {'PATH': '/usr/bin:/bin', 'LC_ALL': 'C', 'GIT_CONFIG_NOSYSTEM': '1',
           'GIT_CONFIG_GLOBAL': '/dev/null', 'GIT_NO_LAZY_FETCH': '1', 'GIT_TERMINAL_PROMPT': '0'}
    with tempfile.TemporaryDirectory(prefix='review-cache-diagnosis-') as scratch:
        folder = pathlib.Path(scratch)
        with (folder / 'out').open('wb') as out, (folder / 'life').open('wb') as life:
            process = subprocess.Popen([str(supervisor), '5000', str(folder), '--', *command,
                                        *fixed, *args], stdin=subprocess.PIPE,
                                       stdout=out, stderr=life, env=env)
            try:
                process.wait(timeout=10)
            except BaseException:
                process.stdin.close()
                try:
                    process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    process.kill()  # Our direct Process only. This never certifies cache safety.
                    process.wait(timeout=2)
                raise
            finally:
                process.stdin.close()
        receipt = (folder / 'life').read_bytes()
        missing = missing_ok and receipt == b'REVIEW_SOURCE_QUIESCENT_V1 128\n'
        require(process.returncode == 0 and (receipt == b'REVIEW_SOURCE_QUIESCENT_V1 0\n' or missing),
                'offline Git cleanup/exit unconfirmed')
        require(not (folder / 'stream-agent-maintenance-running').exists()
                and not (folder / 'stream-agent-maintenance-blocked').exists(), 'offline helper guard')
        body = (folder / 'out').read_bytes()
        require(len(body) <= 8 * 1024 * 1024, 'offline output exhausted')
        census(cache)
        if missing:
            return None
        return body


def operate(cache, archive, uid, pins, supervisor, command, apply=False, expected=None):
    require(platform.system() == 'Linux', 'Linux namespace qualification required')
    require(1 <= len(pins) <= 32 and all(re.fullmatch(r'[a-f0-9]{40}|[a-f0-9]{64}', p) for p in pins),
            'bounded current immutable pins required')
    archive.mkdir(mode=0o700, parents=True, exist_ok=False)
    deadline = time.monotonic() + 85
    with locks(cache):
        boundary = boundaries(cache, uid)
        scans = [census(cache)]
        time.sleep(.1)
        scans.append(census(cache))
        guards = {}
        diagnostics = {}
        for path in sorted(cache.glob('stream-agent-aborted-*.lock')):
            info, body = metadata(path)
            (archive / path.name).write_bytes(body)
            diagnostics[path.name] = info
        for name in GUARDS:
            path = cache / name
            if os.path.lexists(path):
                info, body = metadata(path)
                (archive / name).write_bytes(body)
                guards[name] = info
        require('stream-agent-maintenance-blocked' in guards, 'no original guard to reconcile')
        if expected is not None:
            require(guards == expected, 'guard changed since reviewed diagnosis')
        def git(*args, missing_ok=False):
            require(time.monotonic() < deadline, 'cache diagnosis budget exhausted')
            body = offline_git(cache, supervisor, command, list(args), missing_ok=missing_ok)
            require(time.monotonic() < deadline, 'cache diagnosis budget exhausted')
            return body
        require(git('rev-parse', '--is-bare-repository').strip() == b'true', 'not bare')
        config = configuration(git('config', '--local', '--null', '--list'))
        # New frozen heads can arrive while the cache is quarantined. Their
        # absence is expected, and only normal authorized preparation may fetch
        # them after recovery. First prove the existing cache is connected; an
        # existing corrupt object must never be classified as an absent future pin.
        integrity_args = ['fsck', '--connectivity-only', '--no-dangling', '--no-reflogs']
        integrity = git(*integrity_args)
        objects = {}
        missing = []
        for revision in pins:
            if git('cat-file', '-e', revision + '^{commit}', missing_ok=True) is None:
                missing.append(revision)
                continue
            body = git('rev-list', '--objects', '--no-object-names', '--missing=print', '--max-count=1', revision)
            tokens = body.decode('ascii').splitlines()
            require(tokens and all(re.fullmatch(r'[a-f0-9]{40}|[a-f0-9]{64}', t) for t in tokens), 'missing object closure')
            objects[revision] = {'object_count': len(tokens), 'output_sha256': hashlib.sha256(body).hexdigest()}
        require(objects, 'no current cached immutable pin could be independently verified')
        scans.append(census(cache))
        require(boundaries(cache, uid) == boundary, 'cache boundary changed')
        for name, info in guards.items():
            require(metadata(cache / name)[0] == info, 'guard changed before unseal')
        removed = []
        if apply:
            require(expected is not None, 'apply requires exact reviewed guard metadata')
            require(time.monotonic() < deadline, 'unseal deadline exceeded')
            for name in GUARDS:
                if name in guards:
                    require(metadata(cache / name)[0] == guards[name], 'guard replaced')
                    os.unlink(cache / name)
                    removed.append(name)
            fd = os.open(cache, os.O_RDONLY | os.O_DIRECTORY)
            try:
                os.fsync(fd)
            finally:
                os.close(fd)
        result = {'cache': CACHE, 'physical_cache': str(cache), 'boundary': boundary, 'census': scans,
                  'guards': guards, 'diagnostics': diagnostics, 'removed': removed, 'pins': objects,
                  'requested_pins': pins, 'missing_pins_not_fetched': missing,
                  'integrity': {'argv': integrity_args, 'output_sha256': hashlib.sha256(integrity).hexdigest()},
                  'configuration': config,
                  'supervisor_sha256': hashlib.sha256(supervisor.read_bytes()).hexdigest(),
                  'completed_ns': time.time_ns()}
        (archive / 'cache-receipt.json').write_text(json.dumps(result, indent=2) + '\n')
        return result


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--cache', default=CACHE, type=pathlib.Path)
    parser.add_argument('--archive', type=pathlib.Path)
    parser.add_argument('--uid', type=int, required=True)
    parser.add_argument('--pins', type=pathlib.Path)
    parser.add_argument('--supervisor', type=pathlib.Path)
    parser.add_argument('--git-command', type=pathlib.Path)
    parser.add_argument('--seal-only', action='store_true')
    parser.add_argument('--apply', action='store_true')
    parser.add_argument('--expected', type=pathlib.Path)
    parser.add_argument('--namespace-map', type=pathlib.Path)
    args = parser.parse_args()
    if str(args.cache) != CACHE:
        require(args.namespace_map is not None, 'physical cache requires reviewed current mount map')
        namespace = json.loads(args.namespace_map.read_text())
        from host_namespace import validate
        proof = validate(namespace['proof'])
        require(namespace['logical_cache'] == CACHE and namespace['cache'] == str(args.cache)
                and proof['cache'] == str(args.cache), 'wrong cache namespace')
    if args.seal_only:
        require(not args.apply, 'cannot seal and unseal in one invocation')
        print(json.dumps(seal_only(args.cache, args.uid), sort_keys=True))
        raise SystemExit(0)
    require(all(x is not None for x in (args.archive, args.pins, args.supervisor, args.git_command)), 'bounded diagnosis inputs required')
    result = operate(args.cache, args.archive, args.uid, json.loads(args.pins.read_text()), args.supervisor,
                     json.loads(args.git_command.read_text()), args.apply,
                     json.loads(args.expected.read_text())['guards'] if args.expected else None)
    print(json.dumps(result, sort_keys=True))
