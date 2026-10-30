#!/usr/bin/env python3
"""Subscribe to one existing task; never submit or regenerate work.

The SQLite consumer example is intended for one process and one persistent file.
Multiple workers must share/co-ordinate business storage or use independent
consumers. The preflight checkpoint check is not an ownership lease.
"""
import argparse
import json
import os
import re
import sqlite3
import sys
import time
import urllib.error
import urllib.parse
import urllib.request


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def event_frames(response, deadline=None):
    """Parse SSE comments, field prefixes and multiline data with bounded buffers."""
    event, event_id, data, size = "message", None, [], 0
    first = True
    while True:
        if deadline is not None and time.monotonic() >= deadline:
            raise RuntimeError("Client deadline exceeded; task continues on the server")
        raw = response.readline(131073)
        if not raw:
            return  # An incomplete event is not delivered or acknowledged.
        if len(raw) > 131072:
            raise RuntimeError("SSE line exceeds client limit")
        line = raw.decode("utf-8").rstrip("\r\n")
        if first:
            line = line.removeprefix("\ufeff")
            first = False
        if line == "":
            if data:
                yield event, event_id, "\n".join(data)
            event, event_id, data, size = "message", None, [], 0
            continue
        if line.startswith(":"):
            continue
        field, separator, value = line.partition(":")
        if separator and value.startswith(" "):
            value = value[1:]
        if field == "event":
            event = value
        elif field == "id" and "\0" not in value:
            event_id = value
        elif field == "data":
            size += len(raw)
            if size > 262144:
                raise RuntimeError("SSE event exceeds client limit")
            data.append(value)


class EventInbox:
    """Example business transaction: store the event and deduplication cursor together.

    Replace this transaction with the real business update plus its deduplication
    record. Printing or forwarding an event is not durable business processing.
    An inbox commit is NOT a Food menu update: if acknowledging after ingestion,
    your durable inbox and reliable worker own all subsequent business delivery.
    """
    def __init__(self, path, binding):
        try:
            fd = os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
            os.close(fd)
        except FileExistsError:
            pass
        self.db = sqlite3.connect(path)
        try:
            self.db.execute("PRAGMA journal_mode=WAL")
            self.db.execute("PRAGMA synchronous=FULL")
            with self.db:
                self.db.execute("CREATE TABLE IF NOT EXISTS metadata (key TEXT PRIMARY KEY,value TEXT NOT NULL)")
                self.db.execute("CREATE TABLE IF NOT EXISTS events (sequence INTEGER PRIMARY KEY,event_id TEXT UNIQUE NOT NULL,event_type TEXT NOT NULL,payload TEXT NOT NULL)")
                expected = json.dumps(binding, sort_keys=True)
                row = self.db.execute("SELECT value FROM metadata WHERE key='binding'").fetchone()
                if row and row[0] != expected:
                    raise RuntimeError("State file belongs to another endpoint/task/protocol/consumer/preview mode")
                self.db.execute("INSERT OR IGNORE INTO metadata VALUES ('binding',?)", (expected,))
                self.db.execute("INSERT OR IGNORE INTO metadata VALUES ('cursor','0')")
        except Exception:
            self.db.close()
            raise

    @property
    def cursor(self):
        return int(self.db.execute("SELECT value FROM metadata WHERE key='cursor'").fetchone()[0])

    def apply(self, sequence, event_id, event, value):
        with self.db:
            if sequence <= self.cursor:
                return False
            self.db.execute("INSERT INTO events VALUES (?,?,?,?)", (sequence, event_id, event, json.dumps(value, ensure_ascii=False)))
            self.db.execute("UPDATE metadata SET value=? WHERE key='cursor'", (str(sequence),))
        return True

    def close(self):
        self.db.close()


def sequence(task_id, value):
    if not isinstance(value, str) or not re.fullmatch(re.escape(task_id) + r":[1-9][0-9]{0,18}", value):
        raise RuntimeError("Invalid or foreign SSE event ID")
    number = int(value.rsplit(":", 1)[1])
    if number > 9223372036854775807:
        raise RuntimeError("SSE sequence exceeds client limit")
    return number


def acknowledge(opener, endpoint, path, key, event_id, deadline):
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        raise RuntimeError("Client deadline exceeded before ACK; replay is safe")
    request = urllib.request.Request(endpoint + path, method="POST",
        headers={"X-API-Key": key, "Content-Type": "application/json", "Accept": "application/json"},
        data=json.dumps({"event_id": event_id}).encode("utf-8"))
    try:
        with opener.open(request, timeout=min(45, remaining)) as response:
            data = response.read(16385)
            if len(data) > 16384 or response.headers.get_content_type() != "application/json":
                raise RuntimeError("Invalid ACK response")
            result = json.loads(data)
            if not isinstance(result, dict) or not re.fullmatch(r"[0-9]+", str(result.get("last_ack_seq", ""))):
                raise RuntimeError("Invalid ACK response")
            if int(result["last_ack_seq"]) < int(event_id.rsplit(":", 1)[1]):
                raise RuntimeError("ACK response did not confirm the processed event")
    except urllib.error.HTTPError as error:
        if error.code in (429, 503):
            raise  # Retry through the same bounded reconnect loop, never rerun business work.
        status = error.code
        error.close()
        raise RuntimeError(f"ACK endpoint returned HTTP {status}") from None


def check_checkpoint(opener, endpoint, path, key, local_cursor, deadline):
    request = urllib.request.Request(endpoint + path, headers={"X-API-Key": key, "Accept": "application/json"})
    try:
        with opener.open(request, timeout=min(45, max(.1, deadline - time.monotonic()))) as response:
            raw = response.read(16385)
            if len(raw) > 16384 or response.headers.get_content_type() != "application/json":
                raise RuntimeError("Invalid consumer checkpoint response")
            checkpoint = json.loads(raw)
            value = checkpoint.get("last_ack_seq") if isinstance(checkpoint, dict) else None
            if not isinstance(value, str) or not re.fullmatch(r"[0-9]+", value):
                raise RuntimeError("Invalid consumer checkpoint response")
            if int(value) > local_cursor:
                raise RuntimeError("Server ACK is ahead of local business state; restore the checkpoint before consuming")
    except urllib.error.HTTPError as error:
        if error.code != 404:
            raise
        try:
            problem = json.loads(error.read(16385))
        finally:
            error.close()
        if not isinstance(problem, dict) or problem.get("code") != "CONSUMER_NOT_FOUND":
            raise RuntimeError("Task or consumer is not accessible") from None


def consume(args, endpoint, key, inbox=None):
    if args.protocol == "3" and args.preview:
        raise RuntimeError("V3 parent events contain progress only; subscribe to a child task for text previews")
    if args.consumer and inbox is None:
        raise RuntimeError("Reliable consumption requires a durable business inbox")
    last_id = args.last_event_id
    # A receive cursor is not a business ACK. Reliable mode only deduplicates
    # against the local transaction; the server independently owns its ACK.
    processed = inbox.cursor if inbox else (sequence(args.task_id, last_id) if last_id else 0)
    query = {"preview": str(args.preview).lower()}
    if args.consumer:
        query["consumer"] = args.consumer
    root = f"/api/v{args.protocol}/tasks/{args.task_id}"
    path = root + "/events?" + urllib.parse.urlencode(query)
    ack_path = root + "/consumers/" + args.consumer + "/ack" if args.consumer else None
    opener = urllib.request.build_opener(NoRedirect())
    deadline = time.monotonic() + args.timeout
    checkpoint_checked = not args.consumer
    terminal_types = {"task.completed", "task.failed", "task.cancelled", "task.expired"}
    terminal_states = {"COMPLETED", "FAILED", "CANCELLED", "EXPIRED"}
    for attempt in range(args.reconnects + 1):
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise RuntimeError("Client deadline exceeded; task continues on the server")
        headers = {"X-API-Key": key, "Accept": "text/event-stream"}
        if last_id:
            headers["Last-Event-ID"] = last_id
        request = urllib.request.Request(endpoint + path, headers=headers)
        delay = min(8, 2 ** attempt)
        try:
            if not checkpoint_checked:
                check_checkpoint(opener, endpoint, ack_path.removesuffix("/ack"), key, processed, deadline)
                checkpoint_checked = True
            with opener.open(request, timeout=min(45, remaining)) as response:
                if response.headers.get_content_type() != "text/event-stream":
                    raise RuntimeError("Endpoint did not return text/event-stream")
                for event, event_id, raw in event_frames(response, deadline):
                    if time.monotonic() >= deadline:
                        raise RuntimeError("Client deadline exceeded; task continues on the server")
                    value = json.loads(raw)
                    if not isinstance(value, dict):
                        raise RuntimeError("SSE data must be a JSON object")
                    if value.get("task_id", args.task_id) != args.task_id:
                        raise RuntimeError("SSE event belongs to a different task")
                    payload = value
                    if args.protocol == "3" and event_id:
                        if (value.get("protocol_version") != "3" or value.get("event_id") != event_id
                                or value.get("task_id") != args.task_id or value.get("type") != event
                                or value.get("sequence") != event_id.rsplit(":", 1)[-1]
                                or not isinstance(value.get("data"), dict)):
                            raise RuntimeError("Invalid parent event envelope; no ACK was sent")
                        payload = value["data"]
                    if event == "task.snapshot" and not event_id and (not isinstance(value.get("task"), dict) or value["task"].get("id") != args.task_id):
                        raise RuntimeError("SSE snapshot belongs to a different task")
                    current = sequence(args.task_id, event_id) if event_id else None
                    fresh = current is None or current > processed
                    if current is not None and inbox:
                        try:
                            fresh = inbox.apply(current, event_id, event, value)
                        except (sqlite3.Error, OSError) as error:
                            raise RuntimeError("Business transaction failed; event was not acknowledged") from error
                    if fresh and (event != "task.preview" or args.preview):
                        try:
                            print(json.dumps({"event": event, "id": event_id, "data": value}, ensure_ascii=False), flush=True)
                        except OSError as error:
                            raise RuntimeError("Event output failed; no ACK was sent") from error
                    if current is not None:
                        processed, last_id = max(processed, current), event_id
                        if ack_path:
                            # Also ACK duplicates: a previous response may have been lost.
                            acknowledge(opener, endpoint, ack_path, key, event_id, deadline)
                    snapshot = payload.get("task", payload)
                    status = snapshot.get("status") if isinstance(snapshot, dict) else None
                    if event in terminal_types or event == "task.snapshot" and status in terminal_states:
                        return
                    if event == "stream.error":
                        if value.get("retryable") is not True:
                            raise RuntimeError("Stream stopped: " + str(value.get("code", "STREAM_ERROR")))
                        break
        except urllib.error.HTTPError as error:
            status, retry = error.code, error.headers.get("Retry-After", "")
            error.close()
            if status not in (429, 503):
                raise RuntimeError(f"SSE endpoint returned HTTP {status}") from None
            if retry.isdigit():
                delay = max(delay, min(30, int(retry)))
        except (urllib.error.URLError, TimeoutError, ConnectionError, OSError):
            pass
        if attempt == args.reconnects:
            raise RuntimeError("Reconnect budget exhausted; retain the local state and reuse the same consumer")
        time.sleep(min(delay, max(0, deadline - time.monotonic())))


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("task_id", help="Existing task UUID returned by POST /api/v1/tasks, /api/v2/tasks or /api/v3/tasks")
    parser.add_argument("--protocol", choices=["1", "2", "3"], default="1")
    parser.add_argument("--consumer", help="Durable consumer ID; reconnect from the server's committed business ACK")
    parser.add_argument("--state-file", help="SQLite business inbox and cursor; required with --consumer, keep this file across restarts")
    parser.add_argument("--preview", action="store_true", help="Receive unvalidated generation fragments")
    parser.add_argument("--last-event-id", help="Resume after a previously processed event ID")
    parser.add_argument("--timeout", type=int, default=360, help="Overall client deadline in seconds")
    parser.add_argument("--reconnects", type=int, default=5, help="Maximum reconnections after EOF or temporary errors")
    args = parser.parse_args(argv)
    task_pattern = r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
    if not re.fullmatch(task_pattern, args.task_id) or args.timeout < 1 or not 0 <= args.reconnects <= 20:
        parser.error("Use a task UUID, a positive timeout and 0–20 reconnections")
    if args.protocol == "3" and args.preview:
        parser.error("V3 parent streams do not contain text previews; use a child task event link")

    if args.consumer is not None and (not re.fullmatch(r"[a-z0-9][a-z0-9_-]{0,63}", args.consumer) or not args.state_file):
        parser.error("Reliable mode requires a lowercase consumer ID and --state-file for durable business processing")
    if args.last_event_id:
        sequence(args.task_id, args.last_event_id)
    endpoint = os.environ.get("AGENT_API_URL", "").rstrip("/")
    key = os.environ.get("AGENT_API_KEY", "")
    url = urllib.parse.urlsplit(endpoint)
    local = url.scheme == "http" and url.hostname in ("localhost", "127.0.0.1", "::1")
    if not key or not url.hostname or url.username or url.password or url.query or url.fragment or (url.scheme != "https" and not local):
        parser.error("Set AGENT_API_URL to an HTTPS origin (or loopback HTTP for development) and AGENT_API_KEY")
    if url.path not in ("", "/"):
        parser.error("Use an origin URL without a path")
    inbox = EventInbox(args.state_file, {"endpoint": endpoint, "task": args.task_id, "protocol": args.protocol,
        "consumer": args.consumer, "preview": args.preview}) if args.state_file else None
    try:
        consume(args, endpoint, key, inbox)
    finally:
        if inbox:
            inbox.close()


if __name__ == "__main__":
    try:
        main()
    except (RuntimeError, ValueError, OSError, sqlite3.Error) as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
