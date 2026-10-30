#!/usr/bin/env python3
"""Standard backend client; no business-specific logic or third-party dependencies."""
import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None  # Never forward credentials to another endpoint.


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input", help="JSON object file")
    parser.add_argument("--capability", required=True)
    parser.add_argument("--version", required=True)
    parser.add_argument("--idempotency-key", required=True,
                        help="Persist and reuse for retries of the same business intent")
    parser.add_argument("--timeout", type=int, default=180)
    args = parser.parse_args()
    endpoint = os.environ.get("AGENT_API_URL", "").rstrip("/")
    key = os.environ.get("AGENT_API_KEY", "")
    url = urllib.parse.urlsplit(endpoint)
    local = url.scheme == "http" and url.hostname in ("localhost", "127.0.0.1", "::1")
    if not key or not url.hostname or url.username or url.password or url.query or url.fragment or (url.scheme != "https" and not local):
        parser.error("Set AGENT_API_URL to an HTTPS origin (or loopback HTTP for development) and AGENT_API_KEY")
    if url.path not in ("", "/") or args.timeout < 1:
        parser.error("Use an origin without a path and a positive timeout")
    with open(args.input, encoding="utf-8") as source:
        input_value = json.load(source)
    if not isinstance(input_value, dict):
        parser.error("Input must be a JSON object")
    opener = urllib.request.build_opener(NoRedirect())
    deadline = time.monotonic() + args.timeout

    def request(method, path, body=None, idem=None):
        payload = None if body is None else json.dumps(body, ensure_ascii=False).encode()
        headers = {"X-API-Key": key, "Accept": "application/json"}
        if payload is not None:
            headers["Content-Type"] = "application/json"
        if idem:
            headers["Idempotency-Key"] = idem
        for attempt in range(5):
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise RuntimeError("Client deadline exceeded; retry with the same idempotency key")
            req = urllib.request.Request(endpoint + path, data=payload, headers=headers, method=method)
            try:
                with opener.open(req, timeout=min(20, remaining)) as response:
                    return json.load(response)
            except urllib.error.HTTPError as error:
                status, retry = error.code, error.headers.get("Retry-After", "")
                error.close()
                if status not in (429, 503) or attempt == 4:
                    raise RuntimeError(f"API returned HTTP {status}; inspect task state before resubmitting") from None
                delay = min(8, 2 ** attempt)
                if retry.isdigit():
                    delay = max(delay, min(30, int(retry)))
            except (urllib.error.URLError, TimeoutError):
                if attempt == 4:
                    raise RuntimeError("Transport failed; retry with the same idempotency key") from None
                delay = min(8, 2 ** attempt)
            time.sleep(min(delay, max(0, deadline - time.monotonic())))
        raise RuntimeError("Retry budget exhausted")

    task = request("POST", "/api/v1/tasks", {
        "capability_id": args.capability,
        "capability_version": args.version,
        "input": input_value,
    }, args.idempotency_key)
    task_path = "/api/v1/tasks/" + urllib.parse.quote(task["id"], safe="")
    print(f"task_id={task['id']}", file=sys.stderr)
    while task["status"] in ("QUEUED", "RUNNING"):
        time.sleep(min(3, max(0, deadline - time.monotonic())))
        task = request("GET", task_path)
    if task["status"] != "COMPLETED":
        raise RuntimeError(f"Task ended: {task['status']} ({task.get('error')})")
    result = request("GET", task_path + "/result")
    print(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    try:
        main()
    except (RuntimeError, ValueError, OSError) as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
