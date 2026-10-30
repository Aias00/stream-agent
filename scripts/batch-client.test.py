"""Offline regression for the independent API task batch client; no service or model calls."""
import contextlib
import http.server
import importlib.util
import io
import json
import os
from pathlib import Path
import sqlite3
import tempfile
import threading
import time
import unittest
from unittest.mock import patch


spec = importlib.util.spec_from_file_location("batch_client", Path(__file__).resolve().parents[1] / "examples/api/batch-client.py")
client = importlib.util.module_from_spec(spec)
spec.loader.exec_module(client)
TASK1 = "00000000-0000-0000-0000-000000000001"
TASK2 = "00000000-0000-0000-0000-000000000002"


def task(task_id=TASK1, status="COMPLETED"):
    return {"id": task_id, "status": status, "capability_id": "draft", "capability_version": "1"}


def result(task_id=TASK1):
    return {"task_id": task_id, "validation": "VALIDATED", "schema_hash": "a" * 64,
            "capability_version": "1", "data": {"answer": "generated"}}


class Steps:
    def __init__(self, steps):
        self.steps = list(steps)
        self.calls = []

    def request(self, method, path, body, idem, deadline):
        self.calls.append((method, path, body, idem))
        if not self.steps:
            raise AssertionError("Unexpected request")
        expected, action = self.steps.pop(0)
        assert expected == method
        if isinstance(action, Exception):
            raise action
        return action(method, path, body, idem) if callable(action) else action


class BatchClientTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.path = Path(self.temp.name) / "batch.sqlite"
        self.items = [{"item_id": "menu-1", "input": {"prompt": "first"}}]
        self.headers = client.credentials("fixture-key", "tenant-1", "user-1")
        self.binding = client.binding("https://example.test", "draft", "1", self.headers, self.items)
        self.journal = client.Journal(self.path, self.binding, self.items)

    def tearDown(self):
        self.journal.close()
        self.temp.cleanup()

    def run_batch(self, transport, items=None, **options):
        return client.execute(items or self.items, self.journal, transport, "draft", "1", concurrency=1,
                              poll_interval=0, **options)

    def test_ambiguous_submission_commits_key_before_request_and_retries_same_intent(self):
        observed = []
        def accepted(*call):
            with sqlite3.connect(self.path) as db:
                state, idem = db.execute("SELECT status,idempotency_key FROM items").fetchone()
                self.assertEqual("SUBMITTING", state)
                self.assertEqual(call[3], idem)
                observed.append(idem)
            raise client.RequestFailure("TRANSPORT_UNCERTAIN", True)
        transport = Steps([("POST", accepted), ("POST", task()), ("GET", result())])
        with patch.object(client.time, "sleep"):
            report = self.run_batch(transport)
        self.assertTrue(report["complete"])
        self.assertEqual(1, report["succeeded"])
        self.assertEqual(observed[0], transport.calls[1][3])
        self.assertEqual(TASK1, self.journal.get("menu-1")["task_id"])
        self.assertEqual([], transport.steps)

    def test_resume_after_uncertain_submit_preserves_idempotency_and_private_binding(self):
        failure = client.RequestFailure("TRANSPORT_UNCERTAIN", True)
        failed = Steps([("POST", failure)] * 3)
        with patch.object(client.time, "sleep"):
            report = self.run_batch(failed)
        self.assertFalse(report["complete"])
        idem = failed.calls[0][3]
        self.journal.close()
        self.journal = client.Journal(self.path, self.binding, self.items)
        resumed = Steps([("POST", task()), ("GET", result())])
        self.run_batch(resumed)
        self.assertEqual(idem, resumed.calls[0][3])
        self.assertEqual(0o600, self.path.stat().st_mode & 0o777)
        self.assertEqual(0o600, Path(str(self.path) + ".lock").stat().st_mode & 0o777)
        self.assertNotIn(b"fixture-key", self.path.read_bytes())
        self.assertNotIn(b"user-1", self.path.read_bytes())

    def test_completed_and_failed_items_are_not_reexecuted_on_resume(self):
        self.journal.close()
        self.items.append({"item_id": "menu-2", "input": {"prompt": "second"}})
        self.path = Path(self.temp.name) / "partial.sqlite"
        self.binding = client.binding("https://example.test", "draft", "1", self.headers, self.items)
        self.journal = client.Journal(self.path, self.binding, self.items)
        transport = Steps([("POST", task()), ("GET", result()), ("POST", task(TASK2, "FAILED"))])
        report = self.run_batch(transport)
        self.assertEqual(["COMPLETED", "FAILED"], [item["status"] for item in report["items"]])
        self.assertTrue(report["complete"])
        self.assertEqual(1, report["succeeded"])
        self.assertEqual(report, self.run_batch(Steps([])))

    def test_known_completed_task_only_fetches_missing_result_on_resume(self):
        report = self.run_batch(Steps([("POST", task()), ("GET", client.RequestFailure("HTTP_403"))]))
        self.assertFalse(report["complete"])
        self.assertEqual("COMPLETED", report["items"][0]["status"])
        resumed = Steps([("GET", result())])
        self.assertEqual(1, self.run_batch(resumed)["succeeded"])
        self.assertEqual("/api/v1/tasks/" + TASK1 + "/result", resumed.calls[0][1])

    def test_binding_rejects_changed_identity_input_origin_or_capability(self):
        self.journal.close()
        for field, value in [("identity_sha256", "new-key-or-tenant"), ("origin", "https://other.test"),
                             ("capability", "other"), ("version", "2"), ("input_sha256", "changed")]:
            with self.subTest(field=field), self.assertRaisesRegex(ValueError, "different"):
                client.Journal(self.path, {**self.binding, field: value}, self.items)
        self.journal = client.Journal(self.path, self.binding, self.items)

    def test_second_process_style_open_is_locked_and_symlinks_and_public_files_rejected(self):
        with self.assertRaisesRegex(ValueError, "already in use"):
            client.Journal(self.path, self.binding, self.items)
        link = Path(self.temp.name) / "linked.sqlite"
        link.symlink_to(self.path)
        with self.assertRaises(OSError):
            client.Journal(link, self.binding, self.items)
        self.journal.close()
        self.path.chmod(0o644)
        with self.assertRaisesRegex(ValueError, "0600"):
            client.Journal(self.path, self.binding, self.items)
        self.path.chmod(0o600)
        self.journal = client.Journal(self.path, self.binding, self.items)

    def test_response_binding_rejects_foreign_result_and_task(self):
        report = self.run_batch(Steps([("POST", task()), ("GET", result(TASK2))]))
        self.assertEqual("RESULT_BINDING_MISMATCH", report["items"][0]["error"])
        self.assertIsNone(report["items"][0]["result"])
        self.journal.update("menu-1", status="RUNNING")
        report = self.run_batch(Steps([("GET", task(TASK2))]))
        self.assertEqual("TASK_BINDING_MISMATCH", report["items"][0]["error"])
        self.assertEqual(TASK1, report["items"][0]["task_id"])
        for malformed in (None, [], {}, 3):
            with self.subTest(status=malformed), self.assertRaises(client.RequestFailure):
                client.checked_task({**task(), "status": malformed}, "draft", "1")

    def test_deadline_retains_known_running_task_and_never_cancels_or_resubmits(self):
        self.journal.update("menu-1", task_id=TASK1, status="RUNNING")
        class Running:
            calls = []
            def request(self, method, path, body, idem, deadline):
                self.calls.append(method)
                time.sleep(0.01)
                if time.monotonic() >= deadline:
                    raise client.RequestFailure("CLIENT_DEADLINE")
                return task(status="RUNNING")
        transport = Running()
        report = self.run_batch(transport, timeout=0.025)
        self.assertFalse(report["complete"])
        self.assertEqual("RUNNING", report["items"][0]["status"])
        self.assertEqual("CLIENT_DEADLINE", report["items"][0]["error"])
        self.assertEqual({"GET"}, set(transport.calls))

    def test_parallelism_has_a_hard_local_limit(self):
        self.journal.close()
        items = [{"item_id": str(i), "input": {"index": i}} for i in range(12)]
        self.path = Path(self.temp.name) / "concurrent.sqlite"
        self.journal = client.Journal(self.path, client.binding("https://example.test", "draft", "1", self.headers, items), items)
        class Concurrent:
            active = 0
            maximum = 0
            lock = threading.Lock()
            def request(self, method, path, body, idem, deadline):
                with self.lock:
                    self.active += 1
                    self.maximum = max(self.active, self.maximum)
                time.sleep(0.01)
                with self.lock:
                    self.active -= 1
                return task(str(client.uuid.UUID(int=body["input"]["index"] + 1)), "FAILED")
        transport = Concurrent()
        report = client.execute(items, self.journal, transport, "draft", "1", concurrency=3, poll_interval=0)
        self.assertTrue(report["complete"])
        self.assertEqual(3, transport.maximum)

    def test_input_validation_limits_and_no_execute_mode_never_writes_journal(self):
        path = Path(self.temp.name) / "input.json"
        cases = ['{"items":[],"unknown":1}', '{"items":[]}', '{"items":[],"items":[]}',
                 '{"items":[{"item_id":"x","input":{"n":NaN}}]}',
                 json.dumps({"items": self.items * 2}), json.dumps({"items": [{"item_id": "x", "input": []}]}),
                 json.dumps({"items": [{"item_id": "x", "input": {"text": "x" * 65536}}]}),
                 '{"items":[{"item_id":"x","input":{"text":"\\ud800"}}]}']
        for raw in cases:
            path.write_text(raw)
            with self.subTest(raw=raw[:50]), self.assertRaises(ValueError):
                client.load_items(path)
        path.write_text(json.dumps({"items": self.items}))
        new_path = Path(self.temp.name) / "not-created.sqlite"
        argv = ["batch-client.py", str(path), "--journal", str(new_path), "--capability", "draft", "--version", "1"]
        with patch.object(client.sys, "argv", argv), patch.dict(os.environ, {"AGENT_API_URL": "https://example.test", "AGENT_API_KEY": "test"}, clear=True), contextlib.redirect_stdout(io.StringIO()), patch.object(client, "Transport", side_effect=AssertionError("No network")):
            self.assertEqual(0, client.main())
        self.assertFalse(new_path.exists())

    def test_full_task_envelope_must_fit_server_budget(self):
        items = [{"item_id": "bounded", "input": {"text": "x" * (65536 - 11)}}]
        self.assertEqual(65536, len(client.canonical(items[0]["input"]).encode()))
        with self.assertRaisesRegex(ValueError, "Full task request"):
            client.binding("https://example.test", "draft", "1", self.headers, items)

    def test_v1_input_budget_counts_json_escapes_and_java_utf16_units(self):
        for text in ("x" * 3989, "中" * 3989, "😀" * 1994 + "a", "\n" * 1994 + "a", "\x00" * 664 + "a" * 5):
            with self.subTest(kind=text[:2]):
                value = {"text": text}
                self.assertEqual(4000, len(client.canonical(value).encode("utf-16-le")) // 2)
                client.bounded_input(value)
                with self.assertRaisesRegex(ValueError, "4000 UTF-16"):
                    client.bounded_input({"text": text + "a"})
        with self.assertRaisesRegex(ValueError, "4000 UTF-16"):
            client.binding("https://example.test", "draft", "1", self.headers,
                           [{"item_id": "x", "input": {"text": "x" * 5000}}])
        # A small float-formatting reserve is deliberately conservative across Python/Jackson.
        client.bounded_input({"numbers": [1e-20, 5e-324, 1.7976931348623157e308]})
        with self.assertRaisesRegex(ValueError, "4000 UTF-16"):
            client.bounded_input({"text": "x" * 3970, "n": 1.0})

    def test_v1_input_depth_and_number_length_follow_server_limits(self):
        value = 0
        for _ in range(24):
            value = {"x": value}
        client.bounded_input(value)
        with self.assertRaisesRegex(ValueError, "depth"):
            client.bounded_input({"x": value})
        path = Path(self.temp.name) / "deep.json"
        path.write_text(json.dumps({"items": [{"item_id": "nested", "input": value}]}))
        self.assertEqual(value, client.load_items(path)[0]["input"])
        client.bounded_input({"n": int("1" * 1000)})
        with self.assertRaisesRegex(ValueError, "number"):
            client.bounded_input({"n": int("1" * 1001)})

    def test_capability_and_version_use_distinct_server_limits(self):
        client.binding("https://example.test", "c" * 100, "v" * 32, self.headers, self.items)
        for capability, version in (("c" * 101, "1"), ("draft", "v" * 33), ("a/b", "1"), ("draft", "1/2")):
            with self.subTest(capability=capability, version=version), self.assertRaisesRegex(ValueError, "capability"):
                client.binding("https://example.test", capability, version, self.headers, self.items)

    def test_origin_and_business_identity_validation(self):
        self.assertEqual("https://example.test", client.origin("https://EXAMPLE.test:443/"))
        self.assertEqual("http://[::1]:8080", client.origin("http://[::1]:8080", True))
        for value in ("http://example.test", "http://127.0.0.1", "https://a:b@example.test", "https://example.test/p", "https://example.test?q=x", "https://example.test:0", "https://example.test\n"):
            with self.subTest(value=value), self.assertRaises(ValueError):
                client.origin(value)
        for tenant, subject in (("one", ""), ("", "one"), ("has space", "user"), ("tenant", "user\n")):
            with self.assertRaises(ValueError):
                client.credentials("key", tenant, subject)

    def test_exchange_deadline_interrupts_a_detached_response_socket(self):
        stopped = threading.Event()
        class Socket:
            def shutdown(self, how):
                stopped.set()
            def close(self):
                pass
        class Response:
            status = 200
            closed = False
            def getheader(self, name, default=None):
                return "application/json" if name == "Content-Type" else default
            def read1(self, count):
                stopped.wait(1)
                raise OSError("fixture socket closed")
            def close(self):
                self.closed = True
        response = Response()
        class Connection:
            sock = None
            closed = False
            def connect(self):
                self.sock = Socket()
            def request(self, *args):
                pass
            def getresponse(self):
                self.sock = None  # http.client can detach a Connection: close response.
                return response
            def close(self):
                self.closed = True
        connection = Connection()
        transport = client.Transport("http://127.0.0.1", self.headers)
        start = time.monotonic()
        with patch.object(client.http.client, "HTTPConnection", return_value=connection), self.assertRaises(client.RequestFailure):
            transport.request("GET", "/fixture", None, None, start + 0.03)
        self.assertTrue(stopped.is_set())
        self.assertLess(time.monotonic() - start, 0.8)
        self.assertTrue(response.closed)
        self.assertTrue(connection.closed)


class TransportTest(unittest.TestCase):
    def setUp(self):
        self.requests = []
        self.status, self.body, self.extra_headers = 200, json.dumps(task()).encode(), {}
        owner = self
        class Handler(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                owner.requests.append((self.path, dict(self.headers)))
                self.send_response(owner.status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(owner.body)))
                for key, value in owner.extra_headers.items():
                    self.send_header(key, value)
                self.end_headers()
                self.wfile.write(owner.body)
            def log_message(self, *args):
                pass
        self.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.transport = client.Transport("http://127.0.0.1:" + str(self.server.server_port),
                                          client.credentials("fixture-key", "tenant-a", "subject-a"))

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join()

    def request(self):
        return self.transport.request("GET", "/api/v1/tasks/" + TASK1, None, None, time.monotonic() + 5)

    def test_business_headers_forwarded_and_redirects_never_followed(self):
        self.assertEqual(task(), self.request())
        headers = self.requests[0][1]
        self.assertEqual("tenant-a", headers["X-Agent-Tenant"])
        self.assertEqual("subject-a", headers["X-Agent-Subject"])
        self.assertEqual("fixture-key", headers["X-API-Key"])
        self.status = 302
        self.extra_headers = {"Location": "http://127.0.0.1:" + str(self.server.server_port) + "/leak"}
        with self.assertRaisesRegex(client.RequestFailure, "HTTP_302"):
            self.request()
        self.assertEqual(2, len(self.requests))
        self.assertFalse(any(path == "/leak" for path, _ in self.requests))

    def test_response_budget_and_invalid_json(self):
        self.body = b" " * (client.MAX_RESPONSE + 1)
        with self.assertRaisesRegex(client.RequestFailure, "RESPONSE_LIMIT"):
            self.request()
        self.body = b'{"id":1,"id":2}'
        with self.assertRaisesRegex(client.RequestFailure, "INVALID_RESPONSE_JSON"):
            self.request()
        self.body = b'{}'
        self.extra_headers = {"Content-Encoding": "gzip"}
        with self.assertRaisesRegex(client.RequestFailure, "UNSUPPORTED_CONTENT_ENCODING"):
            self.request()


if __name__ == "__main__":
    unittest.main()
