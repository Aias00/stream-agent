import copy
import importlib.util
import json
import os
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
sys.dont_write_bytecode = True
sys.path.insert(0, str(ROOT / "scripts"))
import quality_eval as q

ASSETS = ROOT / "examples/evaluation"


class QualityTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.name, cls.corpus, cls.hash = q.load_corpus(ASSETS / "fixtures.json")
        cls.samples, cls.dataset_hash, _ = q.load_dataset(ASSETS / "dataset-v1.jsonl", cls.corpus, "all")
        cls.observations = q.read_rows(ASSETS / "synthetic-observations.jsonl")
        cls.config = q.load_config(ASSETS / "run-config.json")

    def report(self, observations=None):
        metadata = {"manifest_id": self.name, "dataset_sha256": self.dataset_hash, "fixtures_sha256": self.hash,
                    "split": "all", "observation_source": "synthetic", "history_mode": "imported-observations"}
        with patch.object(q, "revision", return_value={"git_sha": "fixture", "dirty": False}):
            return q.report(self.samples, self.observations if observations is None else observations,
                            self.corpus, metadata, self.config, 4)

    def test_fixture_splits_and_cross_passage_anchors_have_independent_populations(self):
        self.assertEqual(20, len(self.samples))
        for split in ("dev", "holdout"):
            samples, _, _ = q.load_dataset(ASSETS / "dataset-v1.jsonl", self.corpus, split)
            self.assertEqual(10, len(samples))
            self.assertEqual(q.TAGS, {tag for sample in samples for tag in sample["tags"]})
        for sample in self.samples:
            if "cross-passage" in sample["tags"]:
                a, b = sample["evidence"]
                content = self.corpus[a["fixture"]]["content"]
                self.assertGreater(abs(content.index(a["text"]) - content.index(b["text"])), 700)

    def test_evidence_rank_is_the_best_hit_not_annotation_order(self):
        sample = next(s for s in self.samples if s["id"] == "cross-01")
        first, second = sample["evidence"]
        observation = {"status": "ok", "hits": [{"fixture": "tasks", "text": second["text"]}, {"fixture": "tasks", "text": "irrelevant"}, {"fixture": "tasks", "text": first["text"]}]}
        value = q.score_sample(sample, observation, self.corpus, 4)
        self.assertEqual(1, value["evidence_rr"])
        self.assertEqual(1, value["evidence_recall_at_k"])
        self.assertEqual(.25, value["precision_at_k"])
        self.assertEqual(1, value["recall_at_k"])

    def test_document_hit_does_not_imply_all_evidence_is_present(self):
        sample = next(s for s in self.samples if s["id"] == "cross-01")
        value = q.score_sample(sample, {"status": "ok", "hits": [{"fixture": "tasks", "text": sample["evidence"][0]["text"]}]}, self.corpus, 4)
        self.assertEqual(1, value["recall_at_k"])
        self.assertEqual(.5, value["evidence_recall_at_k"])

    def test_missing_and_failed_observations_are_incomplete_and_not_zero_quality(self):
        rows = copy.deepcopy(self.observations[1:])
        rows[0] = {"id": rows[0]["id"], "status": "error", "error_code": "TIMEOUT"}
        value = self.report(rows)
        self.assertEqual("incomplete", value["status"])
        self.assertEqual(2, value["summary"]["harness_errors"])
        self.assertEqual(14, value["summary"]["answerable_samples"])
        self.assertEqual(1, value["summary"]["retrieval"]["evidence_recall_at_k"])
        with self.assertRaisesRegex(ValueError, "incomplete"):
            q.compare(value, value)

    def test_retrieval_abstention_is_separate_from_generation_refusal_and_usage(self):
        value = self.report()
        self.assertEqual(0, value["summary"]["unanswerable_retrieval"]["false_retrieval_rate"])
        self.assertEqual(0, value["summary"]["generation_rejection"]["samples"])
        self.assertIsNone(value["summary"]["generation_rejection"]["f1"])
        self.assertIsNone(value["summary"]["usage"]["input_tokens"]["sum"])

    def test_rejection_matrix_uses_only_explicit_completed_generation(self):
        observations = copy.deepcopy(self.observations)
        selected = {"fact-01": (False, True), "fact-02": (False, False), "oos-01": (True, True), "oos-02": (True, False)}
        for row in observations:
            if row["id"] in selected:
                row["generation"] = {"status": "ok", "rejected": selected[row["id"]][1], "input_tokens": 20, "output_tokens": None}
        value = self.report(observations)["summary"]
        self.assertEqual({"samples": 4, "tp": 1, "fp": 1, "fn": 1, "tn": 1, "precision": .5, "recall": .5, "f1": .5}, value["generation_rejection"])
        self.assertEqual({"samples": 4, "sum": 80}, value["usage"]["input_tokens"])
        self.assertEqual(4, value["faithfulness_review"]["unreviewed"])

    def test_each_stage_has_its_own_nearest_rank_population(self):
        rows = copy.deepcopy(self.observations)
        for index, row in enumerate(rows):
            row["latency_ms"] = {"retrieval": index + 1}
        rows[0]["latency_ms"]["generation"] = 99
        value = self.report(rows)["summary"]["latency"]
        self.assertEqual({"samples": 20, "p50_ms": 10, "p95_ms": 19}, value["retrieval"])
        self.assertEqual({"samples": 1, "p50_ms": 99, "p95_ms": 99}, value["generation"])
        self.assertIsNone(value["total"]["p50_ms"])

    def test_compare_rejects_wrong_dataset_split_mode_or_measurement_population(self):
        left = self.report()
        for field, value in (("dataset_sha256", "other"), ("fixtures_sha256", "other"), ("split", "dev"), ("observation_source", "live-retrieval")):
            right = copy.deepcopy(left); right["metadata"][field] = value
            with self.subTest(field=field), self.assertRaises(ValueError):
                q.compare(left, right)
        right = copy.deepcopy(left); right["samples"][0]["generation"] = {"status": "ok", "rejected": False}
        with self.assertRaisesRegex(ValueError, "population"):
            q.compare(left, right)

    def test_compare_requires_declaring_config_changes_and_returns_signed_delta(self):
        left = self.report(); right = copy.deepcopy(left)
        right["declared_configuration"]["retrieval"]["min_coverage"] = .3
        right["summary"]["retrieval"]["evidence_recall_at_k"] = .8
        with self.assertRaisesRegex(ValueError, "retrieval"):
            q.compare(left, right)
        value = q.compare(left, right, ["retrieval"])
        self.assertEqual(["retrieval"], value["changed_dimensions"])
        self.assertAlmostEqual(-.2, value["candidate_minus_baseline"]["retrieval"]["evidence_recall_at_k"])

    def test_foreign_hits_duplicate_rows_and_nan_timings_are_rejected(self):
        rows = copy.deepcopy(self.observations)
        rows[0]["hits"][0]["fixture"] = "private-data"
        with self.assertRaises(ValueError): self.report(rows)
        with self.assertRaises(ValueError): self.report(self.observations + [self.observations[0]])
        rows = copy.deepcopy(self.observations); rows[0]["latency_ms"]["total"] = float("nan")
        with self.assertRaises(ValueError): self.report(rows)

    def test_fixture_path_escape_secret_config_and_missing_evidence_are_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "input.json"
            path.write_text(json.dumps({"version": 1, "id": "fixture", "documents": [{"id": "escape", "path": "../private.env"}]}))
            with self.assertRaises(ValueError): q.load_corpus(path)
            path.write_text(json.dumps({**self.config, "api_key": "must-not-be-exported"}))
            with self.assertRaises(ValueError): q.load_config(path)
            row = copy.deepcopy(self.samples[0]); row["evidence"][0]["text"] = "not in the corpus"
            path.write_text(json.dumps(row))
            with self.assertRaises(ValueError): q.load_dataset(path, self.corpus, "dev")

    def test_offline_cli_creates_reports_and_refuses_overwrite(self):
        with tempfile.TemporaryDirectory() as directory:
            prefix = str(Path(directory) / "baseline")
            command = [sys.executable, str(ROOT / "scripts/quality-evaluate.py"), "offline", "--dataset", str(ASSETS / "dataset-v1.jsonl"), "--fixtures", str(ASSETS / "fixtures.json"), "--config", str(ASSETS / "run-config.json"), "--results", str(ASSETS / "synthetic-observations.jsonl"), "--out", prefix]
            process = subprocess.run(command, capture_output=True, text=True)
            self.assertEqual(0, process.returncode, process.stderr)
            data = json.loads(Path(prefix + ".json").read_text())
            self.assertEqual("synthetic", data["metadata"]["observation_source"])
            self.assertEqual(10, data["summary"]["samples"])
            self.assertTrue(Path(prefix + ".md").exists())
            self.assertEqual(2, subprocess.run(command, capture_output=True).returncode)

    def test_online_cli_requires_explicit_execution_before_any_input_is_read(self):
        process = subprocess.run([sys.executable, str(ROOT / "scripts/quality-evaluate.py"), "search", "--dataset", "absent", "--fixtures", "absent", "--config", "absent", "--mapping", "absent", "--out", "absent"], capture_output=True, text=True)
        self.assertEqual(2, process.returncode)
        self.assertIn("--execute", process.stderr)

    def test_legacy_entrypoint_can_opt_into_suite_without_changing_default_arguments(self):
        process = subprocess.run([sys.executable, str(ROOT / "scripts/evaluate-rag.py"), "--suite", "--help"], capture_output=True, text=True)
        self.assertEqual(0, process.returncode)
        self.assertIn("prepare", process.stdout)


class HttpApiTest(unittest.TestCase):
    def setUp(self):
        self.requests, self.documents = [], {}
        self.mode = "normal"
        owner = self
        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args): pass
            def do_GET(self):
                owner.requests.append(("GET", self.path))
                if owner.mode == "redirect":
                    self.send_response(302); self.send_header("Location", "/other"); self.end_headers(); return
                if owner.mode == "oversize":
                    self.send_response(200); self.send_header("Content-Type", "application/json"); self.end_headers()
                    try: self.wfile.write(b" " * (q.RESPONSE_LIMIT + 1))
                    except (BrokenPipeError, ConnectionResetError): pass
                    return
                if owner.mode == "slow":
                    self.send_response(200); self.send_header("Content-Type", "application/json"); self.end_headers()
                    try:
                        for _ in range(50): self.wfile.write(b" "); self.wfile.flush(); time.sleep(.03)
                    except (BrokenPipeError, ConnectionResetError): pass
                    return
                self.reply(list(owner.documents.values()))
            def do_POST(self):
                data = json.loads(self.rfile.read(int(self.headers.get("Content-Length", "0"))))
                owner.requests.append(("POST", self.path))
                owner.assertEqual("Bearer fixture-token", self.headers.get("Authorization"))
                owner.assertEqual("fixture-stream", self.headers.get("X-Client-Stream"))
                if self.path.endswith("/search"):
                    self.reply([{"document_id": "doc-1", "text": "fixture evidence"}])
                else:
                    document = {"document_id": "doc-1", "title": data["title"], "source": data["source"]}
                    owner.documents["doc-1"] = document; self.reply(document)
            def reply(self, data):
                body = json.dumps(data).encode()
                self.send_response(200); self.send_header("Content-Type", "application/json"); self.send_header("Content-Length", str(len(body))); self.end_headers(); self.wfile.write(body)
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True); self.thread.start()
        self.env = patch.dict(os.environ, {"RAG_SESSION_ID": "fixture-session", "RAG_SESSION_TOKEN": "fixture-token", "RAG_CLIENT_STREAM": "fixture-stream"}); self.env.start()
        self.api = q.SessionApi("http://127.0.0.1:" + str(self.server.server_port))
        self.corpus = {"fixture": {"title": "test", "content": "fixture evidence", "sha256": "unused"}}

    def tearDown(self):
        self.env.stop(); self.server.shutdown(); self.server.server_close(); self.thread.join(2)

    def test_real_session_protocol_fixture_import_and_search_binding(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "mapping.json"
            mapping = q.prepare(self.api, self.corpus, "corpus", "test", path)
            saved = path.read_text()
            self.assertNotIn("fixture-token", saved); self.assertNotIn("fixture-session", saved)
            self.assertTrue(mapping["complete"])
            samples = [{"id": "query", "query": "fixture", "history": [{"role": "user", "content": "not sent to search"}]}]
            rows = q.search(self.api, samples, self.corpus, "corpus", mapping, 4)
            self.assertEqual("ok", rows[0]["status"])
            self.assertEqual("fixture", rows[0]["hits"][0]["fixture"])
            self.assertEqual(3, len(self.requests))
            wrong = {**mapping, "session_sha256": "other"}
            with self.assertRaises(ValueError): q.search(self.api, samples, self.corpus, "corpus", wrong, 4)
            self.assertEqual(3, len(self.requests))

    def test_nonempty_session_is_never_modified_by_prepare(self):
        self.documents["private"] = {"document_id": "private"}
        with tempfile.TemporaryDirectory() as directory, self.assertRaisesRegex(ValueError, "empty"):
            q.prepare(self.api, self.corpus, "corpus", "test", Path(directory) / "mapping.json")
        self.assertEqual([("GET", "/api/sessions/fixture-session/knowledge")], self.requests)

    def test_foreign_search_document_is_error_not_false_quality_success(self):
        mapping = {"version": 1, "complete": True, "fixtures_sha256": "corpus", **self.api.binding, "documents": {"fixture": "different-doc"}}
        rows = q.search(self.api, [{"id": "q", "query": "x"}], self.corpus, "corpus", mapping, 4)
        self.assertEqual("error", rows[0]["status"])
        self.assertEqual("SEARCH_REQUEST_FAILED", rows[0]["error_code"])

    def test_remote_http_and_userinfo_are_refused_before_credentials_are_read(self):
        for url in ("http://example.com", "https://user:secret@example.com", "https://example.com?token=secret"):
            with self.subTest(url=url), self.assertRaises(ValueError): q.SessionApi(url)

    def test_legacy_label_command_keeps_its_metrics_and_session_credentials(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "labels.jsonl"
            path.write_text(json.dumps({"query": "fixture", "relevant_document_ids": ["doc-1"]}) + "\n")
            process = subprocess.run([sys.executable, str(ROOT / "scripts/evaluate-rag.py"), str(path), "--url", self.api.base, "--k", "4"], capture_output=True, text=True)
            self.assertEqual(0, process.returncode, process.stderr)
            self.assertEqual({"precision_at_k": .25, "recall_at_k": 1.0, "mrr": 1.0, "queries": 1, "k": 4}, json.loads(process.stdout))

    def test_redirect_does_not_forward_credentials_or_send_second_request(self):
        self.mode = "redirect"
        with self.assertRaisesRegex(ValueError, "redirect"):
            self.api.request()
        self.assertEqual(1, len(self.requests))

    def test_response_size_and_whole_response_deadline_are_enforced(self):
        self.mode = "oversize"
        with self.assertRaisesRegex(ValueError, "byte budget"):
            self.api.request()
        self.mode = "slow"; self.api.timeout = .15
        started = time.monotonic()
        with self.assertRaises((OSError, ValueError)):
            self.api.request()
        self.assertLess(time.monotonic() - started, .8)


if __name__ == "__main__":
    unittest.main()
