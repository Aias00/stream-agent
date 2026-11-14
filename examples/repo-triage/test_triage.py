import contextlib
import importlib.util
import json
from pathlib import Path
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

spec = importlib.util.spec_from_file_location("triage", Path(__file__).with_name("triage.py"))
m = importlib.util.module_from_spec(spec)
spec.loader.exec_module(m)


def snapshot(number=12):
    return {"repository": "example/project", "number": number, "kind": "ISSUE", "title": "Missing reproduction", "body": "Need version", "state": "open"}


class StateTest(unittest.TestCase):
    def test_explicit_reanalysis_is_durable_idempotent_and_does_not_forge_repository_changes(self):
        with tempfile.TemporaryDirectory() as directory, contextlib.closing(m.Store(Path(directory) / "inbox.sqlite")) as store:
            original = snapshot()
            store.enqueue(original)
            command = store.reanalyze("example/project", 12, "source-review-1", "Review with frozen source evidence")
            self.assertFalse(command["replayed"])
            self.assertFalse(store.enqueue(original), "Manual analysis must not change the GitHub dedup baseline")
            payload = store.db.execute("SELECT payload FROM events WHERE source='OPERATOR'").fetchone()[0]
            self.assertIn("not a new repository fact", m.task_text(json.loads(payload)))
            store.enqueue(original | {"body": "new upstream content"})
            self.assertTrue(store.reanalyze("example/project", 12, "source-review-1", "Review with frozen source evidence")["replayed"])
            self.assertEqual(payload, store.db.execute("SELECT payload FROM events WHERE source='OPERATOR'").fetchone()[0])
            self.assertEqual(3, store.db.execute("SELECT count(*) FROM events").fetchone()[0])
            with self.assertRaises(ValueError):
                store.reanalyze("example/project", 12, "source-review-1", "Changed intent")

    def test_issue_context_preserves_captured_discussion_and_replays_receipt(self):
        calls=[]
        class Api:
            def request(self,method,path,body=None,idem=None):
                calls.append((path,body))
                return {"resource_id":"issue","revision":1,"sha256":"f"*64}
        with tempfile.TemporaryDirectory() as directory, contextlib.closing(m.Store(Path(directory)/"db")) as store:
            evidence=snapshot()|{"kind":"ISSUE","body":"Evidence "*300,"coverage":["Only captured comments are included."]}
            row={"repo":"example/project","kind":"ISSUE","event_key":"issue-event","payload":m.encoded(evidence)}
            processor=m.Processor(store,Api(),version="11")
            refs=processor.source_refs(row)
            self.assertEqual(refs,processor.source_refs(row))
            self.assertEqual(1,len(calls))
            self.assertEqual(evidence,json.loads(calls[0][1]["text"]))

    def test_platform_source_references_preserve_pr_versions_and_immutable_operation_keys(self):
        calls = []
        class Api:
            def request(self, method, path, body=None, idem=None):
                calls.append((path, body, idem))
                return {"context_ref": {"resource_id": body["version"][:8] + "-0000-0000-0000-000000000000", "revision": 1, "sha256": "f" * 64}, "deleted": False}
        with tempfile.TemporaryDirectory() as directory, contextlib.closing(m.Store(Path(directory) / "inbox.sqlite")) as store:
            payload = snapshot() | {"kind": "PR", "base_sha": "a" * 40, "head_sha": "b" * 40,
                                    "files": [{"path": "new.py", "status": "added", "patch": "+new"}, {"path": "old.py", "status": "removed", "patch": "-old"}]}
            row = {"repo": "example/project", "payload": m.encoded(payload), "event_key": "event"}
            self.assertEqual([], m.Processor(store, Api()).source_refs(row))
            processor = m.Processor(store, Api(), resource_sources={"example/project": "code"})
            refs = processor.source_refs(row)
            self.assertEqual(2, len(refs))
            self.assertEqual(["old.py"], calls[0][1]["paths"])
            self.assertEqual(["new.py"], calls[1][1]["paths"])
            self.assertEqual("a" * 40, calls[0][1]["version"])
            self.assertEqual("b" * 40, calls[1][1]["version"])
            self.assertEqual(refs, processor.source_refs(row))
            self.assertEqual(2, len(calls), "Replay uses persisted receipts without new API writes")
            with self.assertRaises(ValueError):
                processor.source_refs(row | {"payload": m.encoded(payload | {"head_sha": "main"})})

    def test_restart_dedup_revert_and_human_answer_do_not_create_poll_loop(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "state.sqlite"
            with contextlib.closing(m.Store(path)) as store:
                a = snapshot()
                self.assertTrue(store.enqueue(a))
                self.assertFalse(store.enqueue(a))
                b = a | {"body": "changed"}
                self.assertTrue(store.enqueue(b))
                self.assertTrue(store.enqueue(a))  # Reverted content is a new business event.
                store.enqueue(a | {"human_answer": "v2"}, "human-operation", "input-id")
                self.assertFalse(store.enqueue(a))
                store.bind({"origin": "https://agent.test", "tenant": "team", "subject": "bot"})
            with contextlib.closing(m.Store(path)) as restored:
                self.assertEqual(4, restored.db.execute("SELECT COUNT(*) FROM events").fetchone()[0])
                with self.assertRaisesRegex(ValueError, "another API"):
                    restored.bind({"origin": "https://foreign.test"})
                with self.assertRaises(BlockingIOError):
                    m.Store(path)

    def test_result_and_escaped_unicode_budget(self):
        value = m.validate_snapshot(snapshot() | {"body": '\\"😀' * 4000})
        text = m.task_text(value)
        self.assertLessEqual(len(m.encoded({"text": text}).encode("utf-16-le")) // 2, 3800)
        self.assertIn("example/project", text)
        with self.assertRaises(ValueError):
            m.validate_result({"decision": "RECOMMENDATION"})
        valid = {"summary": "Need a version", "category": "BUG", "priority": "P2", "decision": "NEEDS_INPUT", "question": "", "reply_draft": "", "next_steps": [], "evidence": []}
        with self.assertRaisesRegex(ValueError, "requires a question"):
            m.validate_result(valid)
        self.assertEqual("NEEDS_INPUT", m.validate_result(valid | {"question": "Which version?"})["decision"])

    def test_malformed_snapshot_evidence_is_rejected_before_it_can_block_processing(self):
        for field, value in [("files", "not a list"), ("comments", ["not an object"]), ("coverage", [42]), ("body", {"text": "wrong shape"})]:
            with self.subTest(field=field), self.assertRaises(ValueError):
                m.validate_snapshot(snapshot() | {field: value})

    def test_lost_report_response_reuses_exact_durable_request(self):
        calls = []
        class Api:
            def request(self, method, path, body=None, idem=None):
                calls.append((path, body, idem))
                if len(calls) == 1:
                    raise RuntimeError("response lost after commit")
                return {"report_id": "same"}
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "state.sqlite"
            with contextlib.closing(m.Store(path)) as store:
                with self.assertRaises(RuntimeError):
                    m.Processor(store, Api()).mutation("key", "/work/reports", {"expected_revision": 3, "summary": "ready"})
            with contextlib.closing(m.Store(path)) as store:
                self.assertEqual({"report_id": "same"}, m.Processor(store, Api()).mutation("key", "/work/reports", {"expected_revision": 99, "summary": "ready"}))
                self.assertEqual(calls[0], calls[1])
                with self.assertRaises(ValueError):
                    m.Processor(store, Api()).mutation("key", "/work/reports", {"expected_revision": 99, "summary": "changed"})

    def test_known_cas_rejection_refreshes_only_revision_and_does_not_cache_success(self):
        class Api:
            def request(self, method, path, body=None, idem=None):
                if method == "GET":
                    return {"revision": 7}
                raise m.RemoteError(409, "WORK_REVISION_CONFLICT")
        with tempfile.TemporaryDirectory() as directory, contextlib.closing(m.Store(Path(directory) / "state.sqlite")) as store:
            with self.assertRaises(m.RemoteError):
                m.Processor(store, Api()).mutation("key", "/api/v1/work-items/work/reports", {"expected_revision": 2, "summary": "ready"})
            row = store.db.execute("SELECT * FROM operations").fetchone()
            self.assertEqual(7, json.loads(row["body"])["expected_revision"])
            self.assertIsNone(row["receipt"])


class GitHubTest(unittest.TestCase):
    def test_recent_window_stops_before_fetching_extra_evidence_and_marks_scope(self):
        calls, snapshots = [], []
        class Http:
            def request(self, method, path):
                calls.append(path)
                return [{"number": n} for n in range(1, 101)]
        class GitHub(m.GitHub):
            def snapshot(self, repo, issue):
                snapshots.append(issue["number"])
                return {"number": issue["number"], "coverage": []}
        rows = list(GitHub(Http()).collect("apache/shenyu", "all", 1, 5))
        self.assertEqual([1, 2, 3, 4, 5], snapshots)
        self.assertEqual(1, len(calls))
        self.assertIn("per_page=5&",calls[0])
        self.assertEqual(5, len(rows))
        self.assertTrue(all("not full repository history" in row["coverage"][0] for row in rows))

    def test_recent_window_validates_bounds_and_handles_small_repository(self):
        class Http:
            def request(self, method, path):
                return []
        github = m.GitHub(Http())
        self.assertEqual([], list(github.collect("apache/shenyu", latest_items=5)))
        for value in (0, 101, True, "5"):
            with self.subTest(value=value), self.assertRaises(ValueError):
                list(github.collect("apache/shenyu", latest_items=value))

    def test_real_http_collection_is_get_only_and_distinguishes_prs_and_incomplete_checks(self):
        calls = []
        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args): pass
            def do_GET(self):
                calls.append(self.path)
                path = self.path.split("?")[0]
                if path.endswith("/issues"):
                    value = [{"number": 12, "title": "Issue", "body": "Question", "state": "open"}, {"number": 34, "title": "PR", "body": "Change", "state": "open", "pull_request": {"url": "https://hostile.invalid/ignore"}}]
                elif path.endswith("/pulls/34"):
                    value = {"head": {"sha": "a" * 40}, "base": {"sha": "b" * 40}}
                elif path.endswith("/files"):
                    value = [{"filename": "src/main.py", "patch": "+bounded()"}]
                elif path.endswith("/check-runs"):
                    self.send_response(403);self.end_headers();self.wfile.write(b'{}');return
                else:
                    value = []
                data = json.dumps(value).encode();self.send_response(200);self.send_header("Content-Length", str(len(data)));self.end_headers();self.wfile.write(data)
        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True);thread.start()
        try:
            gh = m.GitHub(m.Http(f"http://127.0.0.1:{server.server_port}", {"Authorization": "Bearer fixture"}))
            rows = list(gh.collect("example/project"))
            self.assertEqual(["ISSUE", "PR"], [x["kind"] for x in rows])
            self.assertEqual("src/main.py", rows[1]["files"][0]["path"])
            self.assertTrue(any("permission denied" in x for x in rows[1]["coverage"]))
            self.assertTrue(all(x.startswith("/repos/example/project/") for x in calls))
        finally:
            server.shutdown();server.server_close();thread.join()

    def test_head_change_refuses_stale_snapshot(self):
        class Api:
            heads = 0
            def request(self, method, path):
                if path.endswith("/pulls/34"):
                    self.heads += 1
                    return {"head": {"sha": ("a" if self.heads == 1 else "b") * 40}}
                if "/check-runs" in path:
                    return {"check_runs": []}
                return []
        with self.assertRaisesRegex(RuntimeError, "COLLECTION_HEAD_MOVED"):
            m.GitHub(Api()).snapshot("example/project", {"number": 34, "title": "PR", "state": "open", "pull_request": {}})

    def test_page_budget_is_not_reported_as_complete(self):
        class Github(m.GitHub):
            def get(self, path): return [{"number": n} for n in range(100)]
            def snapshot(self, repo, issue): return issue
        rows = Github(None).collect("example/project", max_pages=1)
        self.assertEqual(100, sum(1 for _ in (next(rows) for _ in range(100))))
        with self.assertRaisesRegex(RuntimeError, "COLLECTION_PAGE_LIMIT"):
            next(rows)

    def test_rate_limit_preserves_retry_after_for_operator_backoff(self):
        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args): pass
            def do_GET(self):
                self.send_response(429);self.send_header("Retry-After", "2");self.end_headers();self.wfile.write(b'{"code":"BUSINESS_SUBJECT_RATE_LIMITED"}')
        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True);thread.start()
        try:
            with self.assertRaises(m.RemoteError) as raised:
                m.Http(f"http://127.0.0.1:{server.server_port}", {}).request("GET", "/limited")
            self.assertEqual(2, raised.exception.retry_after)
            self.assertIn("retry after 2 seconds", str(raised.exception))
        finally:
            server.shutdown();server.server_close();thread.join()

    def test_redirect_does_not_forward_credentials(self):
        received = []
        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args): pass
            def do_GET(self):
                if self.path == "/redirect":
                    self.send_response(302);self.send_header("Location", "/target");self.end_headers()
                else:
                    received.append(self.headers.get("Authorization"));self.send_response(200);self.end_headers();self.wfile.write(b'{}')
        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True);thread.start()
        try:
            with self.assertRaises(m.RemoteError):
                m.Http(f"http://127.0.0.1:{server.server_port}", {"Authorization": "Bearer secret"}).request("GET", "/redirect")
            self.assertEqual([], received)
        finally:
            server.shutdown();server.server_close();thread.join()


if __name__ == "__main__":
    unittest.main()
