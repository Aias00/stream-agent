#!/usr/bin/env python3
"""Run the macOS access observer from the system disk, without changing OS policy."""

import argparse
import contextlib
import datetime
import fcntl
import hashlib
import json
import math
import os
from pathlib import Path
import re
import shutil
import signal
import stat
import subprocess
import sys
import time
import uuid


DEFAULT_STATE = Path.home() / "Library/Application Support/stream-agent/volume-access-observer"
WORKER = "observe-volume-access.py"
CONTROLLER = "volume-access-observerctl.py"


def private_directory(path):
    path = Path(os.path.abspath(path))
    if path in (Path("/"), Path.home(), Path("/System/Volumes/Data")):
        raise ValueError("Use a dedicated observer state directory")
    for part in reversed((path, *path.parents)):
        if part.is_symlink():
            raise ValueError("Observer paths must not contain symbolic links")
    path.mkdir(mode=0o700, parents=True, exist_ok=True)
    if path.stat().st_uid != os.getuid():
        raise ValueError("Observer directory must belong to the current user")
    system_volume = Path("/System/Volumes/Data")
    if sys.platform != "darwin" or path.stat().st_dev != system_volume.stat().st_dev:
        raise ValueError("Observer state must be on the macOS system Data volume")
    os.chmod(path, 0o700)
    return path


def write_json(path, value):
    if path.is_symlink():
        raise ValueError("Refusing a symbolic-link state file")
    temporary = path.with_name(path.name + "." + uuid.uuid4().hex + ".tmp")
    fd = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
    try:
        with os.fdopen(fd, "w") as output:
            json.dump(value, output, ensure_ascii=False, indent=2)
            output.write("\n")
            output.flush()
            os.fsync(output.fileno())
        os.replace(temporary, path)
    finally:
        temporary.unlink(missing_ok=True)


def read_json(path):
    try:
        fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    except FileNotFoundError:
        return None
    with os.fdopen(fd) as source:
        info = os.fstat(source.fileno())
        if not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or info.st_nlink != 1:
            raise ValueError("Refusing an unsafe state file")
        raw = source.read(1024 * 1024 + 1)
    if len(raw) > 1024 * 1024:
        raise ValueError("Observer state exceeds the size limit")
    return json.loads(raw)


def process_start(pid):
    result = subprocess.run(["/bin/ps", "-p", str(pid), "-o", "lstart="],
                            capture_output=True, text=True, timeout=3)
    return result.stdout.strip() if result.returncode == 0 else None


def running(receipt, runtime):
    if not receipt or not isinstance(receipt.get("pid"), int) or receipt["pid"] <= 1:
        return False
    pid = receipt["pid"]
    if not receipt.get("started") or process_start(pid) != receipt["started"]:
        return False
    # Read the command only to validate our own process; never persist or print it.
    result = subprocess.run(["/bin/ps", "-p", str(pid), "-o", "command="],
                            capture_output=True, text=True, timeout=3)
    return result.returncode == 0 and str(runtime / WORKER) + " watch " in result.stdout


@contextlib.contextmanager
def controller_lock(state):
    fd = os.open(state / "controller.lock", os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW, 0o600)
    try:
        fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        yield
    finally:
        os.close(fd)


def prepare_runtime(state):
    executable_device = Path(sys.executable).resolve().stat().st_dev
    if executable_device not in {Path("/").stat().st_dev, Path("/System/Volumes/Data").stat().st_dev}:
        raise ValueError("Use a Python interpreter installed on the system disk")
    runtime = private_directory(state / "runtime")
    source = Path(__file__).resolve().parent
    hashes = {}
    for name in (WORKER, CONTROLLER):
        origin = source / name
        target = runtime / name
        if origin.is_symlink() or target.is_symlink():
            raise ValueError("Runtime scripts must be regular files")
        content = origin.read_bytes()
        if origin != target:
            temporary = runtime / (name + "." + uuid.uuid4().hex + ".tmp")
            fd = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o700)
            try:
                with os.fdopen(fd, "wb") as output:
                    output.write(content)
                os.replace(temporary, target)
            finally:
                temporary.unlink(missing_ok=True)
        os.chmod(target, 0o700)
        hashes[name] = hashlib.sha256(content).hexdigest()
    return runtime, hashes


def worker_arguments(runtime, mode, state, targets):
    command = [sys.executable, str(runtime / WORKER), mode, "--state-dir", str(state)]
    for target in targets:
        command.extend(["--target", target])
    return command


def execute(args):
    state = private_directory(args.state_dir)
    runtime = state / "runtime"
    with controller_lock(state):
        receipt = read_json(state / "process.json")
        active = running(receipt, runtime)
        if args.command == "status":
            observation = read_json(state / "state.json")
            observed_time = observation.get("monotonic") if observation else None
            age = time.monotonic() - observed_time if isinstance(observed_time, (int, float)) else None
            matching_pid = active and observation and observation.get("context", {}).get("pid") == receipt["pid"]
            fresh = bool(matching_pid and age is not None and 0 <= age <= max(120, receipt.get("interval_seconds", 60) * 2 + 35))
            return {"running": active, "pid": receipt.get("pid") if active else None,
                    "state_dir": str(state), "sample_fresh": fresh,
                    "last_sample_age_seconds": round(age, 2) if age is not None and age >= 0 else None,
                    "observation": observation}
        if args.command == "stop":
            if active:
                os.kill(receipt["pid"], signal.SIGTERM)
                deadline = time.monotonic() + 10
                while time.monotonic() < deadline and running(receipt, runtime):
                    time.sleep(0.2)
                if running(receipt, runtime):
                    raise RuntimeError("Observer has not stopped; no other process was signalled")
            (state / "process.json").unlink(missing_ok=True)
            return {"running": False, "state_dir": str(state)}
        if args.command == "start" and active:
            return {"running": True, "pid": receipt["pid"], "already_running": True,
                    "state_dir": str(state)}
        if active and args.command == "snapshot":
            if not (runtime / WORKER).is_file():
                raise ValueError("Running observer runtime is missing")
            hashes = receipt.get("scripts", {})
        else:
            runtime, hashes = prepare_runtime(state)
        if args.command == "snapshot":
            manual = private_directory(state / "manual")
            # Retain five independently scoped snapshots, with their worker's own limits.
            previous = sorted(p for p in manual.iterdir()
                              if p.is_dir() and not p.is_symlink()
                              and re.fullmatch(r"snapshot-\d{8}T\d{6}Z-[a-f0-9]{8}", p.name))
            for old in previous[:-4]:
                shutil.rmtree(old)
            stamp = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
            destination = manual / ("snapshot-" + stamp + "-" + uuid.uuid4().hex[:8])
            targets = args.target or (receipt.get("targets", []) if receipt else [])
            command = worker_arguments(runtime, "once", destination, targets)
            result = subprocess.run(command, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                                    timeout=60)
            return {"snapshot_dir": str(destination), "exit_code": result.returncode,
                    "observation": read_json(destination / "state.json")}
        command = worker_arguments(runtime, "watch", state, args.target)
        command.extend(["--interval", str(args.interval), "--duration", str(args.duration)])
        process = subprocess.Popen(command, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                                   stderr=subprocess.DEVNULL, cwd=str(state), start_new_session=True)
        try:
            receipt = {"pid": process.pid, "started": process_start(process.pid), "scripts": hashes,
                       "targets": args.target, "interval_seconds": args.interval,
                       "duration_seconds": args.duration,
                       "created_at": datetime.datetime.now(datetime.timezone.utc).isoformat(),
                       "state_dir": str(state), "autostart": False}
            if not receipt["started"] or process.poll() is not None:
                raise RuntimeError("Observer failed to start; run the snapshot command for diagnosis")
            write_json(state / "process.json", receipt)
            time.sleep(0.3)
            if process.poll() is not None:
                raise RuntimeError("Observer exited during startup; inspect state.json or run snapshot")
        except BaseException:
            if process.poll() is None:
                process.terminate()
            try:
                process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=3)
            # This lock excludes other controller starts; only remove our own receipt.
            try:
                stored = read_json(state / "process.json")
                if stored and stored.get("pid") == process.pid:
                    (state / "process.json").unlink()
            except (OSError, ValueError):
                pass
            raise
        return {"running": True, "pid": process.pid, "state_dir": str(state), "autostart": False}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("start", "status", "stop", "snapshot"))
    parser.add_argument("--state-dir", type=Path, default=DEFAULT_STATE)
    parser.add_argument("--target", action="append", default=[])
    parser.add_argument("--interval", type=float, default=60)
    parser.add_argument("--duration", type=float, default=0)
    args = parser.parse_args()
    if not math.isfinite(args.interval) or not math.isfinite(args.duration) or not 10 <= args.interval <= 86400 or args.duration < 0:
        parser.error("interval must be at least 10 seconds; duration must be non-negative")
    try:
        print(json.dumps(execute(args), ensure_ascii=False))
    except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as error:
        print(json.dumps({"error": type(error).__name__, "message": str(error)}), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
