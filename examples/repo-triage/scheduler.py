#!/usr/bin/env python3
"""Persistent, single-instance fixed-delay scheduler for the independent repository backend."""
import argparse
import collections
import contextlib
import fcntl
import json
import os
from pathlib import Path
import random
import re
import signal
import sqlite3
import subprocess
import sys
import threading
import time

import triage
import integration


def repository_window(value):
    repo, separator, limit = value.partition("=")
    if not separator or not limit.isascii() or not limit.isdigit() or not 1 <= int(limit) <= 100:
        raise argparse.ArgumentTypeError("Expected OWNER/REPOSITORY=COUNT, with COUNT between 1 and 100")
    try:
        return triage.repository(repo), int(limit)
    except ValueError as error:
        raise argparse.ArgumentTypeError(str(error)) from None


class Schedule:
    def __init__(self, database):
        path = Path(database).expanduser().absolute()
        path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        self.lock = os.open(str(path) + ".scheduler.lock", os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW, 0o600)
        try:
            fcntl.flock(self.lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            state = str(path) + ".schedule.sqlite"
            fd = os.open(state, os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600)
            os.fchmod(fd, 0o600)
            os.close(fd)
            self.db = sqlite3.connect(state)
            self.db.row_factory = sqlite3.Row
            self.db.execute("PRAGMA synchronous=FULL")
            self.db.execute("CREATE TABLE IF NOT EXISTS jobs(job TEXT PRIMARY KEY,next_run REAL NOT NULL,failures INTEGER NOT NULL,last_outcome TEXT NOT NULL)")
        except Exception:
            if hasattr(self, "db"):
                self.db.close()
            os.close(self.lock)
            raise

    def close(self):
        self.db.close()
        os.close(self.lock)

    def due(self, job, now):
        row = self.db.execute("SELECT * FROM jobs WHERE job=?", (job,)).fetchone()
        return row is None or row["next_run"] <= now

    def finish(self, job, interval, result, now, jitter=random.random):
        old = self.db.execute("SELECT failures FROM jobs WHERE job=?", (job,)).fetchone()
        failures = 0 if result["ok"] else min(30, (old[0] if old else 0) + 1)
        delay = interval
        if result.get('code') in ('CONTEXT_STORAGE_LIMITED','WORK_STORAGE_LIMITED','WORK_CAPACITY_LIMITED'):
            # Per-scope capacity pressure must not stall every repository for half an hour.
            failures = 0
            delay = max(interval, result.get('retry_after') or 0)
        if failures:
            delay = max(interval, min(1800, 30 * 2 ** min(failures - 1, 6)), result.get("retry_after") or 0)
            delay += min(30, delay * .1) * jitter()
        with self.db:
            self.db.execute("INSERT INTO jobs VALUES(?,?,?,?) ON CONFLICT(job) DO UPDATE SET next_run=excluded.next_run,failures=excluded.failures,last_outcome=excluded.last_outcome", (job, now + delay, failures, result.get('code','OK') if result["ok"] else result["code"]))
        return now + delay


def run_child(command, stop, timeout):
    # Short-lived children hold the inbox lock; the daemon never monopolizes operator access.
    child = subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.PIPE, start_new_session=True)
    deadline = time.monotonic() + timeout
    try:
        while True:
            if stop.is_set() or time.monotonic() >= deadline:
                with contextlib.suppress(ProcessLookupError):
                    os.killpg(child.pid, signal.SIGTERM)
                try:
                    child.communicate(timeout=3)
                except subprocess.TimeoutExpired:
                    with contextlib.suppress(ProcessLookupError):
                        os.killpg(child.pid, signal.SIGKILL)
                    child.communicate()
                return {"ok": False, "code": "STOPPED" if stop.is_set() else "JOB_TIMEOUT"}
            try:
                stdout, stderr = child.communicate(timeout=.25)
                break
            except subprocess.TimeoutExpired:
                continue
    finally:
        if child.poll() is None:
            with contextlib.suppress(ProcessLookupError):
                os.killpg(child.pid, signal.SIGKILL)
            child.wait()
    try:
        value = json.loads(stdout if child.returncode == 0 or child.returncode == 2 else stderr)
    except (ValueError, UnicodeError):
        # Keep finite traceback metadata only, never raw child output or model drafts.
        details={"child_exit_code":child.returncode}
        error_lines=re.findall(rb"(?:^|\n)([A-Za-z][A-Za-z0-9_]*(?:Error|Exception)):",stderr)
        if error_lines:details["exception"]=error_lines[-1].decode("ascii")
        sites=re.findall(rb'File "[^"\n]*/([A-Za-z0-9_.-]+\.py)", line ([0-9]+)',stderr)
        if sites:details["site"]=sites[-1][0].decode("ascii")+":"+sites[-1][1].decode("ascii")
        return {"ok": False, "code": "CHILD_FAILED","counts":details}
    dispatch_counts={}
    if isinstance(value,list):
        for item in value:
            if item.get('state')=='DISPATCH_STATUS':
                dispatch_counts={k:item['counts'][k] for k in ('reservations_null','dispatch_paused','reservations_null_oldest_age_seconds','reservations_reconciled') if k in item.get('counts',{})}
        value=[item for item in value if item.get('state')!='DISPATCH_STATUS']
    if child.returncode == 0:
        counts = dict(collections.Counter("ALREADY_PUBLISHED" if x.get("state")=="PUBLISHED" and x.get("replayed") else x.get("state", "UNKNOWN") for x in value)) if isinstance(value, list) else (value["usage_sync"] if "usage_sync" in value else {"new_events": value.get("new_events", 0)})
        return {"ok": True, "code": "OK", "counts": counts|dispatch_counts}
    errors = value if isinstance(value, list) else [value]
    item_errors=[x for x in errors if isinstance(x,dict) and x.get('state') in ('RETRY_REQUIRED','OPERATOR_REQUIRED')]
    if child.returncode==2 and isinstance(value,list) and item_errors and all(x.get('isolated') is True for x in item_errors):
        return {'ok':True,'code':'ITEMS_REQUIRE_ATTENTION','counts':dict(collections.Counter(x.get('state','UNKNOWN') for x in value))|dispatch_counts}
    retries = [x.get("retry_after") for x in errors if isinstance(x, dict)]
    retries = [x for x in retries if type(x) is int and 0 <= x <= 10 ** 12]
    codes = [x.get("error_code", x.get("error")) for x in errors if isinstance(x, dict)]
    code = next((x for x in codes if isinstance(x, str) and re.fullmatch(r"[A-Z_]{1,100}", x)), None)
    return {"ok": False, "code": code or ("ITEMS_REQUIRE_ATTENTION" if child.returncode == 2 else "REMOTE_REJECTED"), "retry_after": max(retries, default=0),'counts':dispatch_counts}


def tick(schedule, jobs, stop, timeout, runner=run_child, clock=time.time, log=print):
    failed = False
    for job, interval, command in jobs:
        if stop.is_set():
            break
        if not schedule.due(job, clock()):
            continue
        try:
            result = runner(command, stop, timeout)
        except OSError:
            result = {"ok": False, "code": "CHILD_START_FAILED"}
        next_run = schedule.finish(job, interval, result, clock())
        failed |= not result["ok"]
        log(triage.encoded({"job": job, "outcome": result["code"], "next_run": next_run, "counts": result.get("counts", {})}), flush=True)
    return 2 if failed else 0


def parse_arguments(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--db", default="data/repo-triage/inbox.sqlite")
    parser.add_argument("--env-file", help="Private adapter-env.json produced by bootstrap")
    parser.add_argument("--repo", action="append", type=triage.repository, required=True)
    parser.add_argument("--state", choices=("open", "closed", "all"), default="all")
    parser.add_argument("--new-issue-lookback-hours",type=int,choices=range(1,169),default=24,help="Initial all-author Issue discovery lookback; later polls resume a durable cursor")
    parser.add_argument("--collect-interval", type=int, default=3600)
    parser.add_argument("--review-interval", type=int, default=3600, help="Review receipt reconciliation interval; immediate publication after completion remains enabled")
    parser.add_argument("--process-interval", type=int, default=30)
    parser.add_argument("--job-timeout", type=int, default=120)
    parser.add_argument("--max-pages", type=int, choices=range(1, 101), default=10)
    parser.add_argument("--latest-items", type=int, choices=range(1, 101), help="Bound each repository to its latest updated items; not a lossless feed")
    parser.add_argument("--repo-latest-items", action="append", type=repository_window, default=[], help="Per-repository window, e.g. apache/shenyu=5; overrides --latest-items")
    parser.add_argument("--resource-source", action="append", type=triage.resource_source, default=[], help="Repository-to-platform-source binding, e.g. apache/shenyu=source-1")
    parser.add_argument("--capability", default="repo.triage")
    parser.add_argument("--version", default="10")
    parser.add_argument("--followup-ci-seconds", type=int, default=0, help="Opt-in persistent pending-CI followups; 0 disables, otherwise 60..86400 seconds, v4/v5/v6/v7 only")
    parser.add_argument("--platform-managed", action="store_true", help="Claim schedules from the platform; local intervals are ignored and there is no local fallback")
    parser.add_argument("--once", action="store_true", help="Run due jobs once, for cron/systemd timers")
    parser.add_argument("--publish-reviews", action="store_true", help="Publish validated PR results as GitHub COMMENT reviews (requires write permission)")
    parser.add_argument("--source-cache", action="append", type=lambda value: __import__("sources").binding(value), default=[])
    parser.add_argument("--coalesce-pending", action="store_true", help="Keep only latest unexecuted GitHub snapshot per item, retaining history")
    return parser.parse_args(argv)


def main():
    args = parse_arguments()
    parser = argparse.ArgumentParser(description=__doc__)
    windows = dict(args.repo_latest_items)
    if len(windows) != len(args.repo_latest_items) or not set(windows) <= set(args.repo):
        parser.error("Repository windows must be unique and refer to a configured --repo")
    if len(dict(args.resource_source)) != len(args.resource_source) or not set(dict(args.resource_source)) <= set(args.repo):
        parser.error("Resource sources must be unique and refer to a configured --repo")
    caches = dict(args.source_cache)
    if len(caches) != len(args.source_cache) or not set(caches) <= set(dict(args.resource_source)):
        parser.error("Source caches must be unique and refer to resource sources")
    triage.load_environment(args.env_file)
    if min(args.collect_interval, args.review_interval, args.process_interval, args.job_timeout) < 1:
        parser.error("Intervals and timeout must be positive seconds")
    if args.followup_ci_seconds and (not 60 <= args.followup_ci_seconds <= 86400 or not integration.profile(args.version)["evidence"]):
        parser.error("CI followups require v4/v5/v6/v7 and delay 60..86400 seconds")
    database = str(Path(args.db).expanduser().absolute())
    stop = threading.Event()
    for sig in (signal.SIGTERM, signal.SIGINT):
        signal.signal(sig, lambda *_: stop.set())
    try:
        schedule = Schedule(database)
    except BlockingIOError:
        print(triage.encoded({"outcome": "SCHEDULER_ALREADY_RUNNING"}), flush=True)
        return 0
    with contextlib.closing(schedule):
        # Validate local configuration before installing any recurring work; no HTTP call here.
        api = triage.api_from_env()
        schedule_api=None
        if args.platform_managed:
            schedule_key=os.environ.get("AGENT_SCHEDULE_API_KEY","")
            if not schedule_key:
                raise ValueError("AGENT_SCHEDULE_API_KEY is required for platform managed scheduling")
            schedule_api=triage.Http(api.origin,{**api.headers,"X-API-Key":schedule_key},timeout=10,keep_alive=api.keep_alive)
        if not re.fullmatch(r"[A-Za-z0-9_.-]{1,100}", args.capability) or not re.fullmatch(r"[A-Za-z0-9_.-]{1,32}", args.version):
            raise ValueError("Invalid capability/version")
        with contextlib.closing(triage.Store(database)) as inbox:
            inbox.bind({"origin": api.origin, "tenant": api.headers["X-Agent-Tenant"], "subject": api.headers["X-Agent-Subject"], "capability": args.capability, "version": args.version})
        base = [sys.executable, str(Path(__file__).with_name("triage.py")), "--db", database]
        jobs = []
        for repo in dict.fromkeys(args.repo):
            limit = windows.get(repo, args.latest_items)
            window = [] if limit is None else ["--latest-items", str(limit)]
            suffix = "" if limit is None else ":latest=" + str(limit)
            jobs.append(("collect:" + repo + ":" + args.state + suffix, args.collect_interval,
                         base + ["collect", "--repo", repo, "--state", args.state, "--max-pages", str(args.max_pages)] + window))
        source_flags = [argument for repo, source in args.resource_source for argument in ("--resource-source", repo + "=" + source)]
        cache_flags = [argument for repo, path in args.source_cache for argument in ("--source-cache", repo + "=" + path)]
        process_flags = (["--coalesce-pending"] if args.coalesce_pending else []) + (["--publish-reviews"] if args.publish_reviews else [])
        jobs.append(("process", args.process_interval, base + ["process", "--capability", args.capability, "--version", args.version] + source_flags + cache_flags + process_flags))
        if args.publish_reviews:
            for repo in dict.fromkeys(args.repo):
                jobs.append(("review:" + repo, args.review_interval,
                             [sys.executable, str(Path(__file__).with_name("reviews.py")), "--db", database, "--repo", repo]))
        for repo in dict.fromkeys(args.repo):
            jobs.append(("issues:new:"+repo,args.collect_interval,
                         base+["collect-new-issues","--repo",repo,"--max-pages",str(args.max_pages),"--lookback-hours",str(args.new_issue_lookback_hours)]))
        if args.followup_ci_seconds:
            jobs.append(("followups:ci", args.process_interval, base + ["followups", "--delay-seconds", str(args.followup_ci_seconds)]))
        jobs.append(("sources:sync", 900, base + ["sync-sources"]))
        jobs.append(("usage:sync", 60, base + ["sync-usage", "--limit", "32"]))
        while not stop.is_set():
            if args.platform_managed:
                import platform_schedule
                try:
                    outcome=platform_schedule.tick(schedule_api,jobs,stop,args.job_timeout,run_child)
                except (triage.RemoteError,triage.AdapterError,OSError) as error:
                    print(triage.encoded({'job':'platform-schedules','outcome':'PLATFORM_UNAVAILABLE','error_code':getattr(error,'code','IO_ERROR'),'http_status':getattr(error,'status',None),'transport_phase':getattr(error,'transport_phase',None)}),flush=True)
                    stop.wait(5)
                    outcome=2
            else:
                outcome = tick(schedule, jobs, stop, args.job_timeout)
            if args.once:
                return outcome
            if stop.is_set():
                break
            if args.platform_managed:
                continue
            # Fixed delay, persisted wall-clock deadlines: restart runs overdue jobs once, never catches up old ticks.
            now = time.time()
            next_run = min(schedule.db.execute("SELECT next_run FROM jobs WHERE job=?", (job,)).fetchone()[0] for job, _, _ in jobs)
            stop.wait(min(30, max(.1, next_run - now)))
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError, RuntimeError, sqlite3.Error) as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
