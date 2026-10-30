#!/usr/bin/env python3
"""Bounded, read-only macOS volume probes; evidence represents this observer only."""
import argparse
import datetime as dt
import errno
import fcntl
import inspect
import json
import math
import os
import re
import resource
import selectors
import signal
import stat
import subprocess
import sys
import time
import uuid

DEFAULT_STATE = os.path.expanduser("~/Library/Application Support/stream-agent/volume-access-observer")
DEFAULT_TARGETS = ["/Volumes/data/stream-agent/README.md", "/Volumes/data/interview/README.md"]
CONTEXT_NOTICE = "Results describe only this observer and its probe child, not other applications or sessions."
MIB = 1024 * 1024
UNREAPED = []


def probe_target(target):
    """Inspect the specified file and its parent; never retain names or file bytes."""
    import errno, os, stat
    result = {"target": target, "operations": {}}
    def attempt(name, fn):
        try:
            value = fn()
            result["operations"][name] = {"ok": True}
            if isinstance(value, dict): result["operations"][name].update(value)
            return value
        except OSError as exc:
            result["operations"][name] = {"ok": False, "errno": exc.errno,
                                          "error": errno.errorcode.get(exc.errno, "OSERROR")}
    def metadata():
        s = os.stat(target)
        return {"mode": stat.S_IMODE(s.st_mode), "uid": s.st_uid, "gid": s.st_gid,
                "device": s.st_dev, "flags": getattr(s, "st_flags", 0),
                "is_directory": stat.S_ISDIR(s.st_mode)}
    meta = attempt("stat", metadata)
    directory = target if meta and meta["is_directory"] else os.path.dirname(target)
    saved = os.open("/", os.O_RDONLY | os.O_DIRECTORY)
    try:
        attempt("chdir", lambda: os.chdir(directory))
    finally:
        attempt("restore", lambda: os.fchdir(saved))
        os.close(saved)
    def enumerate_one():
        with os.scandir(directory) as entries:
            next(entries, None)
    attempt("scandir", enumerate_one)
    fd = attempt("open", lambda: os.open(target, os.O_RDONLY | os.O_NONBLOCK))
    if isinstance(fd, int):
        try:
            if stat.S_ISREG(os.fstat(fd).st_mode):
                attempt("read", lambda: os.read(fd, 1) and None)
            else:
                result["operations"]["read"] = {"ok": True, "skipped": "not a regular file"}
        finally:
            os.close(fd)
    return result


# Cache source at startup: ongoing probes never need to reopen the source volume.
PROBE_SOURCE = "import os,json,sys\n" + inspect.getsource(probe_target) + "\n" + (
    "print(json.dumps({'targets':[probe_target(p) for p in json.loads(sys.argv[1])],"
    "'pid':os.getpid(),'ppid':os.getppid()}))\n")


def bounded_command(argv, timeout=10, limit=MIB):
    """Bound runtime and captured bytes, including subprocess descendants."""
    UNREAPED[:] = [child for child in UNREAPED if child.poll() is None]
    if len(UNREAPED) >= 4:
        raise OSError(errno.EBUSY, "previous diagnostic children have not exited")
    started = time.monotonic()
    proc = subprocess.Popen(argv, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, start_new_session=True, cwd="/")
    output, timed_out, truncated = bytearray(), False, False
    selector = selectors.DefaultSelector()
    try:
        selector.register(proc.stdout, selectors.EVENT_READ)
        while selector.get_map():
            remaining = timeout - (time.monotonic() - started)
            if remaining <= 0:
                timed_out = True
                break
            for key, _ in selector.select(min(remaining, 0.1)):
                chunk = os.read(key.fileobj.fileno(), min(65536, limit - len(output) + 1))
                if not chunk:
                    selector.unregister(key.fileobj)
                else:
                    available = limit - len(output)
                    output.extend(chunk[:available])
                    if len(chunk) > available:
                        truncated = True
                        break
            if truncated: break
        if not timed_out and not truncated:
            try: proc.wait(timeout=max(0, timeout - (time.monotonic() - started)))
            except subprocess.TimeoutExpired: timed_out = True
    finally:
        try: os.killpg(proc.pid, signal.SIGKILL)
        except ProcessLookupError: pass
        try: proc.wait(timeout=0.2)
        except subprocess.TimeoutExpired: UNREAPED.append(proc)
        selector.close()
        proc.stdout.close()
    return {"returncode": proc.returncode, "output": output.decode("utf-8", "replace"),
            "timed_out": timed_out, "truncated": truncated, "pid": proc.pid}


def run_probe(targets, timeout=5):
    try:
        worker = bounded_command([sys.executable, "-I", "-c", PROBE_SOURCE, json.dumps(targets)],
                                 timeout, 64 * 1024)
    except OSError as exc:
        return {"targets": [], "worker": {"returncode": None},
                "error": "probe launch failed: " + errno.errorcode.get(exc.errno, "OSERROR")}
    try:
        value = json.loads(worker.pop("output"))
        if worker["timed_out"] or worker["truncated"] or worker["returncode"] != 0:
            raise ValueError("incomplete probe")
        worker["pid"], worker["ppid"] = value["pid"], value["ppid"]
        return {"targets": value["targets"], "worker": worker}
    except (ValueError, KeyError, TypeError):
        worker.pop("output", None)
        return {"targets": [], "worker": worker, "error": "probe did not complete"}


def classify_probe(probe):
    worker = probe.get("worker", {})
    if worker.get("timed_out") or worker.get("truncated") or worker.get("returncode", 0) != 0:
        return "error"
    operations = [op for target in probe.get("targets", [])
                  for op in target.get("operations", {}).values()]
    if any(not op.get("ok") and op.get("errno") in (errno.EPERM, errno.EACCES) for op in operations):
        return "denied"
    if probe.get("error") or not operations or any(not op.get("ok") for op in operations):
        return "error"
    return "ok"


def transition(previous_status, current_status):
    return "recovered" if previous_status in ("denied", "error") and current_status == "ok" else current_status


def incident_due(previous_state, current_status, now_monotonic, boot_time, cooldown=900):
    if current_status not in ("denied", "error"): return False
    if previous_state.get("status") in ("ok", "recovered"): return True
    last = previous_state.get("last_incident_monotonic")
    return (last is None or previous_state.get("boot_time") != boot_time or
            now_monotonic < last or now_monotonic - last >= cooldown)


def system_device():
    return os.stat("/System/Volumes/Data" if sys.platform == "darwin" else "/").st_dev


def open_state_dir(path, create=True):
    """Walk with dir_fd + O_NOFOLLOW: no symlink component is ever followed."""
    path = os.path.abspath(os.path.expanduser(path))
    expected = system_device()
    fd = os.open("/", os.O_RDONLY | os.O_DIRECTORY)
    try:
        for component in path.strip("/").split("/"):
            if not component: continue
            try: next_fd = os.open(component, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=fd)
            except FileNotFoundError:
                if not create: raise
                if os.fstat(fd).st_dev != expected: raise ValueError("state directory must be on the system data volume")
                os.mkdir(component, 0o700, dir_fd=fd)
                next_fd = os.open(component, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=fd)
            os.close(fd)
            fd = next_fd
        info = os.fstat(fd)
        if info.st_dev != expected: raise ValueError("state directory must be on the system data volume")
        if info.st_uid != os.geteuid(): raise ValueError("state directory must belong to the current user")
        if path in ("/", os.path.expanduser("~")): raise ValueError("use a dedicated state directory")
        if create: os.fchmod(fd, 0o700)
        return fd
    except BaseException:
        os.close(fd)
        raise


def checked_file(dirfd, name):
    if not name or os.path.basename(name) != name: raise ValueError("invalid evidence filename")
    try: info = os.stat(name, dir_fd=dirfd, follow_symlinks=False)
    except FileNotFoundError: return None
    if not stat.S_ISREG(info.st_mode) or info.st_uid != os.geteuid() or info.st_nlink != 1:
        raise ValueError("unsafe evidence file: " + name)
    return info


def open_private(dirfd, name, flags):
    checked_file(dirfd, name)
    fd = os.open(name, flags | os.O_NOFOLLOW, 0o600, dir_fd=dirfd)
    info = os.fstat(fd)
    if not stat.S_ISREG(info.st_mode) or info.st_uid != os.geteuid() or info.st_nlink != 1:
        os.close(fd)
        raise ValueError("unsafe evidence file")
    os.fchmod(fd, 0o600)
    return fd


def write_json(dirfd, name, value):
    checked_file(dirfd, name)
    temporary = ".tmp-" + uuid.uuid4().hex
    fd = open_private(dirfd, temporary, os.O_WRONLY | os.O_CREAT | os.O_EXCL)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as stream:
            json.dump(value, stream, ensure_ascii=True, separators=(",", ":"))
            stream.write("\n")
        checked_file(dirfd, name)
        os.replace(temporary, name, src_dir_fd=dirfd, dst_dir_fd=dirfd)
    finally:
        try: os.unlink(temporary, dir_fd=dirfd)
        except FileNotFoundError: pass


def read_state(dirfd):
    try:
        checked_file(dirfd, "state.json")
        fd = os.open("state.json", os.O_RDONLY | os.O_NOFOLLOW, dir_fd=dirfd)
        with os.fdopen(fd, "r", encoding="utf-8") as stream:
            return json.loads(stream.read(256 * 1024))
    except FileNotFoundError: return {}


def append_sample(dirfd, value, max_bytes=5 * MIB):
    data = (json.dumps(value, ensure_ascii=True, separators=(",", ":")) + "\n").encode()
    if len(data) > max_bytes: raise ValueError("sample exceeds rotation limit")
    info = checked_file(dirfd, "samples.jsonl")
    if info and info.st_size + len(data) > max_bytes:
        for name in ("samples.jsonl.1", "samples.jsonl.2"): checked_file(dirfd, name)
        try: os.unlink("samples.jsonl.2", dir_fd=dirfd)
        except FileNotFoundError: pass
        if checked_file(dirfd, "samples.jsonl.1"):
            os.rename("samples.jsonl.1", "samples.jsonl.2", src_dir_fd=dirfd, dst_dir_fd=dirfd)
        os.rename("samples.jsonl", "samples.jsonl.1", src_dir_fd=dirfd, dst_dir_fd=dirfd)
    fd = open_private(dirfd, "samples.jsonl", os.O_WRONLY | os.O_CREAT | os.O_APPEND)
    with os.fdopen(fd, "ab") as stream: stream.write(data)


def prune_incidents(dirfd, keep=10):
    names = []
    for name in os.listdir(dirfd):
        if re.fullmatch(r"incident-\d{8}T\d{12}Z-[a-f0-9]{32}\.json", name):
            try:
                if checked_file(dirfd, name): names.append(name)
            except ValueError: continue
    for name in sorted(names)[:max(0, len(names) - keep)]: os.unlink(name, dir_fd=dirfd)


def context(dirfd):
    result = {"pid": os.getpid(), "ppid": os.getppid(), "uid": os.getuid(), "euid": os.geteuid(),
              "rlimit_nofile": list(resource.getrlimit(resource.RLIMIT_NOFILE)), "notice": CONTEXT_NOTICE}
    space = os.fstatvfs(dirfd)
    result["available_bytes"] = space.f_bavail * space.f_frsize
    def metadata_command(argv, limit):
        try: value = bounded_command(argv, 2, limit)
        except OSError as exc:
            value = {"output": "", "returncode": None, "error": errno.errorcode.get(exc.errno, "OSERROR")}
        result.setdefault("metadata_commands", {})[os.path.basename(argv[0])] = {
            k: v for k, v in value.items() if k != "output"}
        return value
    values = metadata_command(["/usr/sbin/sysctl", "-n", "kern.boottime", "kern.num_files", "kern.maxfiles"], 4096)
    lines = values["output"].splitlines()
    match = re.search(r"sec\s*=\s*(\d+)", lines[0]) if lines else None
    result["boot_time"] = int(match.group(1)) if match else None
    result["kern_num_files"] = int(lines[1]) if len(lines) > 1 and lines[1].isdigit() else None
    result["kern_maxfiles"] = int(lines[2]) if len(lines) > 2 and lines[2].isdigit() else None
    listing = metadata_command(["/bin/ps", "-axo", "pid=,ppid=,uid=,comm="], 256 * 1024)
    processes = {}
    for line in listing["output"].splitlines():
        parts = line.split(None, 3)
        if len(parts) == 4 and all(v.isdigit() for v in parts[:3]):
            pid, ppid, uid = map(int, parts[:3])
            processes[pid] = {"pid": pid, "ppid": ppid, "uid": uid, "comm": parts[3]}
    result["ancestors"] = []
    pid, seen = os.getpid(), set()
    while pid in processes and pid not in seen and len(seen) < 32:
        seen.add(pid)
        result["ancestors"].append(processes[pid])
        pid = processes[pid]["ppid"]
    return result


def capture_incident(targets):
    volumes = sorted({"/".join(p.split("/")[:3]) if p.startswith("/Volumes/") else os.path.dirname(p)
                      for p in targets})
    paths = " OR ".join("eventMessage CONTAINS " + json.dumps(p) for p in volumes)
    kernel = 'process == "kernel" AND eventMessage CONTAINS[c] "System Policy" AND (' + paths + ')'
    tccd = ('process == "tccd" AND (' + paths +
            ' OR eventMessage CONTAINS[c] "codex" OR eventMessage CONTAINS[c] "herdr"'
            ' OR eventMessage CONTAINS[c] "sshd" OR eventMessage CONTAINS[c] "AUTHREQ"'
            ' OR eventMessage CONTAINS[c] "ReqResult" OR eventMessage CONTAINS[c] "REPLY"'
            ' OR eventMessage CONTAINS[c] "AttributionChain")')
    records = {}
    for name, window, predicate, limit in (("kernel", "2m", kernel, 64 * 1024),
                                          ("tccd", "30s", tccd, 128 * 1024)):
        records[name] = bounded_command(["/usr/bin/log", "show", "--last", window, "--style", "ndjson",
                                        "--info", "--debug", "--predicate", predicate], 5, limit)
        records[name]["window"] = window
    return records


def sample(dirfd, args, previous):
    stamp = dt.datetime.now(dt.timezone.utc)
    now = time.monotonic()
    details = context(dirfd)
    probe = run_probe(args.target, args.probe_timeout)
    health = classify_probe(probe)
    state = {"schema_version": 1, "sampled_at": stamp.isoformat(), "monotonic": now,
             "status": transition(previous.get("status"), health), "healthy": health == "ok",
             "boot_time": details["boot_time"], "context": details, "probe": probe}
    for key in ("last_incident_monotonic", "last_incident"):
        if key in previous: state[key] = previous[key]
    low_disk = details["available_bytes"] < 1024 * MIB
    state["low_disk"] = low_disk
    # Persist the failure before diagnostics: unavailable logs must not hide it.
    write_json(dirfd, "state.json", state)
    if not low_disk:
        if incident_due(previous, health, now, details["boot_time"]):
            name = "incident-" + stamp.strftime("%Y%m%dT%H%M%S%fZ") + "-" + uuid.uuid4().hex + ".json"
            state["last_incident_monotonic"] = now
            write_json(dirfd, "state.json", state)
            try:
                diagnostic = {"sample": state.copy(), "system_log": capture_incident(args.target)}
                logs = diagnostic["system_log"]
                for log in ([logs] if "output" in logs else [logs["tccd"], logs["kernel"]]):
                    while log["output"] and len(json.dumps(diagnostic, ensure_ascii=True).encode()) > MIB:
                        log["output"], log["truncated"] = log["output"][:len(log["output"]) // 2], True
                if len(json.dumps(diagnostic, ensure_ascii=True).encode()) > MIB:
                    raise ValueError("diagnostic metadata exceeds size limit")
                write_json(dirfd, name, diagnostic)
                state["last_incident"] = name
                prune_incidents(dirfd)
            except (OSError, ValueError) as exc:
                state["diagnostic_error"] = type(exc).__name__ + ": " + str(exc)[:256]
        append_sample(dirfd, state)
    else:
        state["diagnostic_skipped"] = "less than 1 GiB available; only small state retained"
    write_json(dirfd, "state.json", state)
    return state


def parse_args(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", nargs="?", choices=("once", "watch", "status"), default="once")
    parser.add_argument("--once", action="store_true", help="alias for the once command")
    parser.add_argument("--state-dir", default=DEFAULT_STATE)
    parser.add_argument("--target", action="append", help="known file to probe; repeatable")
    parser.add_argument("--interval", type=float, default=60)
    parser.add_argument("--duration", type=float, default=0, help="watch seconds; zero means unlimited")
    parser.add_argument("--probe-timeout", type=float, default=5)
    args = parser.parse_args(argv)
    if args.once and args.command != "once": parser.error("--once cannot be combined with watch/status")
    if (not all(math.isfinite(v) for v in (args.interval, args.probe_timeout, args.duration)) or
            not 1 <= args.interval <= 86400 or not 0 < args.probe_timeout <= 30 or args.duration < 0):
        parser.error("interval must be 1..86400, probe-timeout 0..30, duration >= 0")
    args.target = [os.path.abspath(os.path.expanduser(p)) for p in (args.target or DEFAULT_TARGETS)]
    if len(args.target) > 16 or any(len(p) > 4096 for p in args.target): parser.error("too many/long targets")
    return args


def main(argv=None):
    args = parse_args(argv)
    dirfd = lock = None
    def stop(_signum, _frame): raise KeyboardInterrupt
    old_term = signal.signal(signal.SIGTERM, stop)
    try:
        dirfd = open_state_dir(args.state_dir, create=args.command != "status")
        if args.command == "status":
            print(json.dumps(read_state(dirfd), ensure_ascii=True))
            return 0
        lock = open_private(dirfd, "watch.lock", os.O_WRONLY | os.O_CREAT)
        try: fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError: raise ValueError("another writer already owns this state directory")
        for name in os.listdir(dirfd):
            if re.fullmatch(r"\.tmp-[a-f0-9]{32}", name):
                try:
                    if checked_file(dirfd, name): os.unlink(name, dir_fd=dirfd)
                except ValueError: pass
        previous = read_state(dirfd)
        deadline = time.monotonic() + args.duration if args.duration else float("inf")
        while True:
            previous = sample(dirfd, args, previous)
            print(json.dumps({k: previous[k] for k in ("sampled_at", "status", "healthy", "low_disk")}), flush=True)
            if args.command == "once": return 0 if previous["healthy"] else 1
            remaining = deadline - time.monotonic()
            if remaining <= 0: return 0
            time.sleep(min(args.interval, remaining))
            if time.monotonic() >= deadline: return 0
    except KeyboardInterrupt: return 130
    except (OSError, ValueError) as exc:
        print(json.dumps({"error": str(exc)}), file=sys.stderr)
        return 2
    finally:
        signal.signal(signal.SIGTERM, old_term)
        if lock is not None: os.close(lock)
        if dirfd is not None: os.close(dirfd)


if __name__ == "__main__":
    raise SystemExit(main())
