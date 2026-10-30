#!/usr/bin/env python3
"""Resumable, bounded batches of independent standard API v1 tasks (Python 3.10+, POSIX)."""
import argparse
import concurrent.futures
import fcntl
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import socket
import sqlite3
import ssl
import stat
import sys
import threading
import time
import urllib.parse
import uuid

MAX_INPUT = 2 * 1024 * 1024
MAX_RESPONSE = 256 * 1024
TERMINAL = frozenset(("COMPLETED", "FAILED", "CANCELLED", "EXPIRED"))
REMOTE_STATES = TERMINAL | {"QUEUED", "RUNNING"}
NAME = re.compile(r"[A-Za-z0-9_.-]{1,64}\Z")
CAPABILITY = re.compile(r"[A-Za-z0-9_.-]{1,100}\Z")
VERSION = re.compile(r"[A-Za-z0-9_.-]{1,32}\Z")
BUSINESS_ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9._:@/-]{0,127}\Z")


def canonical(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"), allow_nan=False)


def digest(value):
    return hashlib.sha256(canonical(value).encode("utf-8")).hexdigest()


def decode(raw):
    def pairs(entries):
        result = {}
        for key, value in entries:
            if key in result:
                raise ValueError("Duplicate JSON property")
            result[key] = value
        return result
    try:
        value = json.loads(raw, object_pairs_hook=pairs,
                           parse_constant=lambda _: (_ for _ in ()).throw(ValueError("Invalid JSON number")))
        def bounded(node, depth=0):
            if depth > 32:
                raise ValueError("JSON nesting limit exceeded")
            if isinstance(node, dict):
                for key, child in node.items():
                    key.encode("utf-8")
                    bounded(child, depth + 1)
            elif isinstance(node, list):
                for child in node:
                    bounded(child, depth + 1)
            elif isinstance(node, str):
                node.encode("utf-8")
        bounded(value)
        canonical(value)  # Reject non-finite overflowed numbers and unpaired surrogate code points.
        return value
    except (ValueError, UnicodeError, RecursionError) as error:
        raise ValueError("Invalid or excessively nested JSON") from error


def load_items(path):
    with open(path, "rb") as source:
        raw = source.read(MAX_INPUT + 1)
    if len(raw) > MAX_INPUT:
        raise ValueError("Input exceeds 2 MiB")
    value = decode(raw)
    if not isinstance(value, dict) or set(value) != {"items"} or not isinstance(value["items"], list):
        raise ValueError("Input must contain only an items array")
    items = value["items"]
    if not 1 <= len(items) <= 128:
        raise ValueError("Provide 1 to 128 items")
    seen = set()
    for item in items:
        if not isinstance(item, dict) or set(item) != {"item_id", "input"}:
            raise ValueError("Each item requires only item_id and input")
        identifier = item["item_id"]
        if not isinstance(identifier, str) or not NAME.fullmatch(identifier) or identifier in seen:
            raise ValueError("Item IDs must be unique ASCII names of 1 to 64 characters")
        bounded_input(item["input"])
        seen.add(identifier)
    return items


def bounded_input(value):
    """Conservative preflight for ApiTasks.boundedInput; the published schema remains authoritative."""
    if not isinstance(value, dict):
        raise ValueError("Each input must be an object")
    floats = 0
    def check(node, depth=0):
        nonlocal floats
        if depth > 24:
            raise ValueError("Each input must have nesting depth at most 24")
        if isinstance(node, dict):
            for child in node.values():
                check(child, depth + 1)
        elif isinstance(node, list):
            for child in node:
                check(child, depth + 1)
        elif type(node) is float:
            floats += 1
        elif type(node) is int and len(str(node)) > 1000:
            raise ValueError("Input number exceeds server parser budget")
    check(value)
    encoded = canonical(value)
    # Java String.length counts UTF-16 units, including JSON quotes and escape sequences.
    # Float formatting differs between Python and Jackson: reserve bounded extra space per float.
    allowance = 24 * floats
    if len(encoded.encode("utf-16-le")) // 2 + allowance > 4000 or len(encoded.encode("utf-8")) + allowance > 16000:
        raise ValueError("API v1 input exceeds its 4000 UTF-16 character or 16000 byte serialized budget")


def origin(value, allow_loopback=False):
    if not value or any(ord(char) <= 32 or ord(char) >= 127 for char in value):
        raise ValueError("Use an ASCII HTTPS origin")
    parsed = urllib.parse.urlsplit(value)
    local = parsed.scheme == "http" and parsed.hostname in ("127.0.0.1", "localhost", "::1")
    if (parsed.scheme != "https" and not (allow_loopback and local)) or not parsed.hostname:
        raise ValueError("HTTPS required; loopback HTTP needs --allow-loopback")
    if parsed.username is not None or parsed.password is not None or parsed.query or parsed.fragment or parsed.path not in ("", "/"):
        raise ValueError("Use an origin without credentials, path, query or fragment")
    host = parsed.hostname.lower()
    if "%" in host or "\\" in host:
        raise ValueError("Invalid origin host")
    port = parsed.port if parsed.port is not None else (443 if parsed.scheme == "https" else 80)
    if not 1 <= port <= 65535:
        raise ValueError("Invalid origin port")
    authority = "[" + host + "]" if ":" in host else host
    if port != (443 if parsed.scheme == "https" else 80):
        authority += ":" + str(port)
    return parsed.scheme + "://" + authority


def credentials(key, tenant, subject):
    if not key or len(key) > 4096 or any(ord(c) < 33 or ord(c) > 126 for c in key):
        raise ValueError("Set AGENT_API_KEY to a valid API key")
    if bool(tenant) != bool(subject) or any(not BUSINESS_ID.fullmatch(v) for v in (tenant, subject) if v):
        raise ValueError("Set valid AGENT_API_TENANT and AGENT_API_SUBJECT together, or leave both empty")
    headers = {"X-API-Key": key, "Accept": "application/json"}
    if tenant:
        headers.update({"X-Agent-Tenant": tenant, "X-Agent-Subject": subject})
    return headers


def binding(endpoint, capability, version, headers, items):
    if not CAPABILITY.fullmatch(capability) or not VERSION.fullmatch(version):
        raise ValueError("Invalid capability ID or version")
    for item in items:
        if len(canonical(task_body(item, capability, version)).encode()) > 64 * 1024:
            raise ValueError("Full task request including capability and version must fit within 64 KiB")
        bounded_input(item["input"])
    return {"format": 1, "protocol": 1, "origin": endpoint, "capability": capability,
            "version": version, "identity_sha256": digest(headers), "input_sha256": digest(items)}


def task_body(item, capability, version):
    return {"capability_id": capability, "capability_version": version, "input": item["input"]}


def private_file(path):
    fd = os.open(path, os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600)
    attributes = os.fstat(fd)
    if not stat.S_ISREG(attributes.st_mode) or attributes.st_uid != os.getuid() or attributes.st_mode & 0o077 or attributes.st_nlink != 1:
        os.close(fd)
        raise ValueError("Journal and lock must be private regular files owned by this user (0600)")
    return fd


class Journal:
    """One local process owns a journal; every mutation is a committed SQLite transaction."""
    def __init__(self, path, expected, items):
        path = Path(path).absolute()
        parent = path.parent.resolve(strict=True)
        attributes = parent.stat()
        if attributes.st_uid != os.getuid() or attributes.st_mode & 0o022:
            raise ValueError("Journal parent must be owned by this user and not writable by other users")
        self.path = parent / path.name
        self.lock_fd = private_file(str(self.path) + ".lock")
        self.db = None
        self.mutex = threading.Lock()
        try:
            try:
                fcntl.flock(self.lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                raise ValueError("Journal is already in use by another process") from None
            fd = private_file(self.path)
            os.close(fd)
            # SQLite may inspect existing sidecars before changing its journaling mode.
            for suffix in ("-journal", "-wal", "-shm"):
                sidecar = Path(str(self.path) + suffix)
                if sidecar.exists() or sidecar.is_symlink():
                    sidecar_fd = private_file(sidecar)
                    os.close(sidecar_fd)
            self.db = sqlite3.connect(self.path, check_same_thread=False)
            self.db.row_factory = sqlite3.Row
            self.db.execute("PRAGMA journal_mode=DELETE")
            self.db.execute("PRAGMA synchronous=FULL")
            with self.db:
                self.db.execute("CREATE TABLE IF NOT EXISTS metadata (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
                self.db.execute("CREATE TABLE IF NOT EXISTS items (item_id TEXT PRIMARY KEY, input_hash TEXT NOT NULL, "
                                "idempotency_key TEXT NOT NULL UNIQUE, task_id TEXT UNIQUE, status TEXT NOT NULL, "
                                "result_json TEXT, last_error TEXT)")
                old = self.db.execute("SELECT value FROM metadata WHERE key='binding'").fetchone()
                if old:
                    if old[0] != canonical(expected):
                        raise ValueError("Journal belongs to different input, origin, capability version or identity")
                    rows = self.db.execute("SELECT item_id,input_hash FROM items").fetchall()
                    if {row["item_id"]: row["input_hash"] for row in rows} != {v["item_id"]: digest(v["input"]) for v in items}:
                        raise ValueError("Journal item mapping is incomplete or incompatible")
                else:
                    if self.db.execute("SELECT COUNT(*) FROM items").fetchone()[0]:
                        raise ValueError("Journal is missing its binding")
                    batch = uuid.uuid4().hex
                    self.db.execute("INSERT INTO metadata VALUES ('binding',?)", (canonical(expected),))
                    self.db.execute("INSERT INTO metadata VALUES ('batch_id',?)", (batch,))
                    for item in items:
                        idem = "batch:" + batch + ":" + hashlib.sha256(item["item_id"].encode()).hexdigest()[:32]
                        self.db.execute("INSERT INTO items(item_id,input_hash,idempotency_key,status) VALUES (?,?,?,'NEW')",
                                        (item["item_id"], digest(item["input"]), idem))
        except BaseException:
            self.close()
            raise

    def get(self, item_id):
        with self.mutex:
            return dict(self.db.execute("SELECT * FROM items WHERE item_id=?", (item_id,)).fetchone())

    def update(self, item_id, **changes):
        if not changes or set(changes) - {"task_id", "status", "result_json", "last_error"}:
            raise ValueError("Invalid journal transition")
        with self.mutex, self.db:
            self.db.execute("UPDATE items SET " + ",".join(name + "=?" for name in changes) + " WHERE item_id=?",
                            (*changes.values(), item_id))

    def report(self, items):
        result = []
        for item in items:
            row = self.get(item["item_id"])
            result.append({"item_id": row["item_id"], "task_id": row["task_id"], "status": row["status"],
                           "result": None if row["result_json"] is None else decode(row["result_json"]),
                           "error": row["last_error"]})
        return {"complete": all(v["status"] in TERMINAL and (v["status"] != "COMPLETED" or v["result"] is not None) for v in result),
                "succeeded": sum(v["result"] is not None for v in result), "items": result}

    def close(self):
        if self.db is not None:
            self.db.close()
            self.db = None
        if self.lock_fd is not None:
            os.close(self.lock_fd)
            self.lock_fd = None


class RequestFailure(RuntimeError):
    def __init__(self, code, retryable=False):
        super().__init__(code)
        self.retryable = retryable


class Transport:
    def __init__(self, endpoint, headers):
        self.origin = urllib.parse.urlsplit(endpoint)
        self.headers = dict(headers)

    def request(self, method, path, body, idem, deadline):
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise RequestFailure("CLIENT_DEADLINE")
        timeout = min(20, remaining)
        if self.origin.scheme == "https":
            connection = http.client.HTTPSConnection(self.origin.hostname, self.origin.port,
                                                     timeout=timeout, context=ssl.create_default_context())
        else:
            connection = http.client.HTTPConnection(self.origin.hostname, self.origin.port, timeout=timeout)
        socket_ref = [None]
        expired = threading.Event()
        response = None
        # A whole-exchange timer also bounds a peer trickling headers/body to evade a socket read timeout.
        def abort():
            expired.set()
            sock = socket_ref[0] or connection.sock
            if sock:
                try:
                    sock.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass
                sock.close()
        timer = threading.Timer(timeout, abort)
        timer.daemon = True
        timer.start()
        try:
            connection.connect()
            socket_ref[0] = connection.sock
            if expired.is_set() or time.monotonic() >= deadline:
                raise RequestFailure("CLIENT_DEADLINE")
            headers = dict(self.headers)
            payload = None if body is None else canonical(body).encode()
            if payload is not None:
                headers["Content-Type"] = "application/json"
            if idem:
                headers["Idempotency-Key"] = idem
            connection.request(method, path, payload, headers)
            response = connection.getresponse()
            if not 200 <= response.status < 300:
                # In particular, never follow a redirect or print an untrusted error response.
                raise RequestFailure("HTTP_" + str(response.status), response.status in (429, 502, 503, 504))
            if response.getheader("Content-Type", "").split(";")[0].strip().lower() != "application/json":
                raise RequestFailure("INVALID_CONTENT_TYPE")
            if response.getheader("Content-Encoding", "identity").lower() != "identity":
                raise RequestFailure("UNSUPPORTED_CONTENT_ENCODING")
            length = response.getheader("Content-Length")
            if length is not None and (not length.isdecimal() or int(length) > MAX_RESPONSE):
                raise RequestFailure("RESPONSE_LIMIT")
            data = bytearray()
            while True:
                if time.monotonic() >= deadline:
                    raise RequestFailure("CLIENT_DEADLINE")
                chunk = response.read1(min(16384, MAX_RESPONSE + 1 - len(data)))
                if not chunk:
                    break
                data.extend(chunk)
                if len(data) > MAX_RESPONSE:
                    raise RequestFailure("RESPONSE_LIMIT")
            if length is not None and len(data) != int(length):
                raise RequestFailure("TRANSPORT_UNCERTAIN", True)
            return decode(bytes(data))
        except RequestFailure:
            raise
        except (OSError, http.client.HTTPException):
            raise RequestFailure("TRANSPORT_UNCERTAIN", True) from None
        except (ValueError, UnicodeError):
            raise RequestFailure("INVALID_RESPONSE_JSON") from None
        finally:
            timer.cancel()
            if response is not None:
                response.close()
            connection.close()


def request(transport, method, path, deadline, body=None, idem=None):
    for attempt in range(3):
        try:
            return transport.request(method, path, body, idem, deadline)
        except RequestFailure as failure:
            if not failure.retryable or attempt == 2:
                raise
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise RequestFailure("CLIENT_DEADLINE") from None
            time.sleep(min(0.25 * (2 ** attempt), remaining))


def checked_task(value, capability, version, previous=None):
    if not isinstance(value, dict):
        raise RequestFailure("INVALID_TASK_RESPONSE")
    task_id = value.get("id")
    try:
        if not isinstance(task_id, str) or str(uuid.UUID(task_id)) != task_id:
            raise ValueError()
    except ValueError:
        raise RequestFailure("INVALID_TASK_RESPONSE") from None
    if (previous is not None and task_id != previous) or not isinstance(value.get("status"), str) or value["status"] not in REMOTE_STATES or value.get("capability_id") != capability or value.get("capability_version") != version:
        raise RequestFailure("TASK_BINDING_MISMATCH")
    return task_id, value["status"]


def checked_result(value, task_id, version):
    if (not isinstance(value, dict) or value.get("task_id") != task_id or value.get("capability_version") != version
            or value.get("validation") != "VALIDATED" or not isinstance(value.get("schema_hash"), str)
            or not re.fullmatch(r"[a-f0-9]{64}", value["schema_hash"]) or not isinstance(value.get("data"), dict)):
        raise RequestFailure("RESULT_BINDING_MISMATCH")
    return canonical(value)


def run_item(item, journal, transport, capability, version, deadline, poll_interval):
    item_id = item["item_id"]
    row = journal.get(item_id)
    if row["status"] in TERMINAL and (row["status"] != "COMPLETED" or row["result_json"] is not None):
        return
    try:
        if time.monotonic() >= deadline:
            raise RequestFailure("CLIENT_DEADLINE")
        if row["task_id"] is None:
            # Commit BEFORE sending: crashes or a lost response reuse exactly this idempotency key.
            journal.update(item_id, status="SUBMITTING", last_error=None)
            task = request(transport, "POST", "/api/v1/tasks", deadline,
                           task_body(item, capability, version), row["idempotency_key"])
            task_id, status = checked_task(task, capability, version)
            journal.update(item_id, task_id=task_id, status=status, last_error=None)
        else:
            task_id, status = row["task_id"], row["status"]
        path = "/api/v1/tasks/" + task_id
        while status not in TERMINAL:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise RequestFailure("CLIENT_DEADLINE")
            time.sleep(min(poll_interval, remaining))
            task = request(transport, "GET", path, deadline)
            _, status = checked_task(task, capability, version, task_id)
            journal.update(item_id, status=status, last_error=None)
        if status == "COMPLETED":
            result = request(transport, "GET", path + "/result", deadline)
            journal.update(item_id, result_json=checked_result(result, task_id, version), last_error=None)
        else:
            # Terminal failure is durable; resuming does not execute the business intent again.
            journal.update(item_id, last_error="TASK_" + status)
    except RequestFailure as failure:
        journal.update(item_id, last_error=str(failure))


def execute(items, journal, transport, capability, version, concurrency=4, timeout=300, poll_interval=1):
    if not 1 <= concurrency <= 8 or not 0 < timeout <= 3600 or not 0 <= poll_interval <= 30:
        raise ValueError("Invalid concurrency, timeout or poll interval")
    deadline = time.monotonic() + timeout
    with concurrent.futures.ThreadPoolExecutor(max_workers=concurrency) as pool:
        futures = [pool.submit(run_item, item, journal, transport, capability, version, deadline, poll_interval) for item in items]
        for future in futures:
            future.result()
    return journal.report(items)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input", help='JSON file: {"items":[{"item_id":"stable-id","input":{}}]}')
    parser.add_argument("--journal", required=True, help="Private durable SQLite file; reuse on resume")
    parser.add_argument("--capability", required=True)
    parser.add_argument("--version", required=True)
    parser.add_argument("--concurrency", type=int, choices=range(1, 9), default=4)
    parser.add_argument("--timeout", type=int, default=300, help="Whole invocation budget, 1..3600 seconds")
    parser.add_argument("--execute", action="store_true", help="Explicitly authorize submitting tasks; absent means validate only")
    parser.add_argument("--allow-loopback", action="store_true", help="Allow HTTP only on loopback for local development")
    args = parser.parse_args()
    if not 1 <= args.timeout <= 3600:
        parser.error("timeout must be 1..3600 seconds")
    items = load_items(args.input)
    endpoint = origin(os.environ.get("AGENT_API_URL", ""), args.allow_loopback)
    headers = credentials(os.environ.get("AGENT_API_KEY", ""), os.environ.get("AGENT_API_TENANT", ""), os.environ.get("AGENT_API_SUBJECT", ""))
    expected = binding(endpoint, args.capability, args.version, headers, items)
    if not args.execute:
        print(canonical({"validated_items": len(items), "execution": False, "journal_written": False}))
        return 0
    journal = Journal(args.journal, expected, items)
    try:
        report = execute(items, journal, Transport(endpoint, headers), args.capability, args.version, args.concurrency, args.timeout)
        print(json.dumps(report, ensure_ascii=False, indent=2))
        return 0 if report["succeeded"] == len(items) else 2
    finally:
        journal.close()


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (ValueError, OSError, sqlite3.Error):
        # Do not echo credentials, raw remote errors or business data in exceptions.
        print("Batch client failed; check input, private journal ownership and configuration. Existing journal is preserved.", file=sys.stderr)
        sys.exit(1)
