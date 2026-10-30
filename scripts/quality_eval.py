"""Bounded, credential-free RAG evaluation reports. No third-party dependencies."""
import hashlib
import json
import math
import os
import re
import subprocess
import time
import unicodedata
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

VERSION = "rag-quality-v1"
FILE_LIMIT = 8 * 1024 * 1024
RESPONSE_LIMIT = 1024 * 1024
ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,95}\Z")
TAGS = {"fact", "paraphrase", "cross-passage", "multi-turn", "unanswerable"}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def digest(value):
    raw = value if isinstance(value, bytes) else json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode()
    return hashlib.sha256(raw).hexdigest()


def read_bytes(path, limit=FILE_LIMIT):
    with Path(path).open("rb") as source:
        data = source.read(limit + 1)
    require(len(data) <= limit, "input file exceeds byte budget")
    return data


def load_json(path):
    return json.loads(read_bytes(path))


def read_rows(path):
    rows = [json.loads(line) for line in read_bytes(path).decode("utf-8").splitlines() if line.strip()]
    require(len(rows) <= 1000, "at most 1000 samples or observations are allowed")
    return rows


def normalized(value):
    return " ".join(unicodedata.normalize("NFKC", value).casefold().split())


def load_corpus(manifest_path):
    path = Path(manifest_path).resolve()
    manifest = load_json(path)
    require(manifest.get("version") == 1 and ID.fullmatch(manifest.get("id", "")), "invalid fixture manifest")
    documents = manifest.get("documents", [])
    require(1 <= len(documents) <= 32, "fixture count must be 1..32")
    corpus = {}
    for document in documents:
        name = document.get("id", "")
        require(ID.fullmatch(name) and name not in corpus, "duplicate or invalid fixture id")
        relative = Path(document.get("path", ""))
        require(not relative.is_absolute() and ".." not in relative.parts, "fixture path must stay inside manifest directory")
        candidate = path.parent / relative
        require(not candidate.is_symlink() and candidate.resolve().is_relative_to(path.parent), "fixture symlink/path escape")
        content = read_bytes(candidate, 256000).decode("utf-8")
        title = document.get("title", name)
        require(isinstance(title, str) and 1 <= len(title) <= 256 and 0 < len(content) <= 64000, "invalid fixture content/title")
        corpus[name] = {"title": title, "content": content, "sha256": digest(content.encode())}
    identity = {name: {"title": item["title"], "sha256": item["sha256"]} for name, item in corpus.items()}
    return manifest["id"], corpus, digest(identity)


def load_dataset(path, corpus, split):
    data = read_bytes(path)
    rows = read_rows(path)
    seen = set()
    for row in rows:
        name = row.get("id", "")
        require(ID.fullmatch(name) and name not in seen, "duplicate or invalid sample id")
        seen.add(name)
        require(row.get("split") in {"dev", "holdout"}, "sample split must be dev or holdout")
        tags = row.get("tags", [])
        require(isinstance(tags, list) and tags and set(tags) <= TAGS, "invalid sample tags")
        require(isinstance(row.get("query"), str) and 0 < len(row["query"]) <= 4000, "invalid sample query")
        require(type(row.get("should_reject")) is bool, "should_reject must be boolean")
        relevant = row.get("relevant_fixtures", [])
        require(isinstance(relevant, list) and len(set(relevant)) == len(relevant) and set(relevant) <= corpus.keys(), "invalid relevant fixtures")
        require(bool(relevant) != row["should_reject"], "answerable samples need labels; unanswerable samples cannot have labels")
        history = row.get("history", [])
        require(isinstance(history, list) and len(history) <= 20, "history budget exceeded")
        require(all(isinstance(m, dict) and m.get("role") in {"user", "assistant"} and isinstance(m.get("content"), str) and 0 < len(m["content"]) <= 4000 for m in history), "invalid history")
        evidence = row.get("evidence", [])
        require(isinstance(evidence, list) and len(evidence) <= 16 and bool(evidence) == bool(relevant), "invalid evidence labels")
        for anchor in evidence:
            require(anchor.get("fixture") in relevant and isinstance(anchor.get("text"), str) and len(anchor["text"]) > 0, "invalid evidence anchor")
            require(normalized(anchor["text"]) in normalized(corpus[anchor["fixture"]]["content"]), "evidence is absent from its fixture")
        require(len({(a["fixture"], normalized(a["text"])) for a in evidence}) == len(evidence), "duplicate evidence anchor")
    selected = [r for r in rows if split == "all" or r["split"] == split]
    require(selected, "selected split is empty")
    return selected, digest(data), seen


def load_config(path):
    value = load_json(path)
    allowed = {"label", "model", "prompt_sha256", "capability_version", "retrieval"}
    require(isinstance(value, dict) and not value.keys() - allowed, "only non-secret declared run configuration fields are accepted")
    for key in ("label", "model", "capability_version"):
        require(isinstance(value.get(key), str) and ID.fullmatch(value[key]), "invalid configuration " + key)
    require(value.get("prompt_sha256") == "none" or re.fullmatch(r"[a-f0-9]{64}", value.get("prompt_sha256", "")), "invalid prompt hash")
    retrieval = value.get("retrieval", {})
    limits = {"min_score", "min_coverage", "relative_score", "max_per_document", "chunk_size", "chunk_overlap"}
    require(isinstance(retrieval, dict) and not retrieval.keys() - (limits | {"strategy"}), "invalid retrieval configuration fields")
    require(ID.fullmatch(retrieval.get("strategy", "")), "retrieval strategy is required")
    require(all(type(v) in (int, float) and math.isfinite(v) and v >= 0 for k, v in retrieval.items() if k in limits), "invalid retrieval configuration value")
    return value


def latency_stats(values):
    ordered = sorted(values)
    return {"samples": len(ordered), **{name: ordered[math.ceil(len(ordered) * q) - 1] if ordered else None for name, q in (("p50_ms", .5), ("p95_ms", .95))}}


def finite_number(value):
    return type(value) in (int, float) and math.isfinite(value) and 0 <= value <= 86400000


def score_sample(sample, observation, corpus, k):
    result = {"id": sample["id"], "tags": sample["tags"], "should_reject": sample["should_reject"], "history_messages": len(sample.get("history", []))}
    if observation is None or observation.get("status") == "error":
        code = "MISSING_OBSERVATION" if observation is None else observation.get("error_code", "HARNESS_ERROR")
        require(re.fullmatch(r"[A-Z][A-Z0-9_]{0,63}", code), "error_code must be a fixed non-secret code")
        return {**result, "status": "error", "error_code": code}
    require(observation.get("status") == "ok", "observation status must be ok or error")
    hits = observation.get("hits")
    require(isinstance(hits, list) and len(hits) <= k, "observed hit count exceeds requested k")
    for hit in hits:
        require(isinstance(hit, dict) and hit.get("fixture") in corpus and isinstance(hit.get("text"), str) and len(hit["text"]) <= 64000, "invalid hit or foreign fixture")
    timing = observation.get("latency_ms", {})
    require(isinstance(timing, dict) and not timing.keys() - {"total", "rewrite", "retrieval", "generation"}, "invalid latency stage")
    require(all(finite_number(v) for v in timing.values()), "latency must be finite and nonnegative")
    ranked = list(dict.fromkeys(hit["fixture"] for hit in hits))
    relevant = set(sample["relevant_fixtures"])
    correct = sum(item in relevant for item in ranked)
    ranks = []
    for anchor in sample["evidence"]:
        ranks.append(next((i + 1 for i, hit in enumerate(hits) if hit["fixture"] == anchor["fixture"] and normalized(anchor["text"]) in normalized(hit["text"])), None))
    covered = sum(rank is not None for rank in ranks)
    result.update(status="ok", retrieved_fixtures=ranked, retrieved_chunks=len(hits), retrieval_abstained=not hits, latency_ms=timing)
    if relevant:
        result.update(precision_at_k=correct / k, recall_at_k=correct / len(relevant), document_rr=next((1 / (i + 1) for i, item in enumerate(ranked) if item in relevant), 0),
                      evidence_recall_at_k=covered / len(ranks), evidence_rr=1 / min(r for r in ranks if r is not None) if covered else 0, evidence_hit=covered > 0)
    generation = observation.get("generation", {"status": "not_run"})
    require(isinstance(generation, dict) and generation.get("status") in {"ok", "error", "not_run"}, "invalid generation observation")
    result["generation"] = {"status": generation["status"]}
    if generation["status"] == "ok":
        require(type(generation.get("rejected")) is bool, "successful generation needs an explicit rejection decision")
        faithfulness = generation.get("faithfulness", "unreviewed")
        require(faithfulness in {"pass", "fail", "unsure", "unreviewed"}, "invalid faithfulness review")
        result["generation"].update(rejected=generation["rejected"], faithfulness=faithfulness)
        for field in ("input_tokens", "output_tokens"):
            count = generation.get(field)
            require(count is None or type(count) is int and 0 <= count <= 1000000000, "invalid token usage")
            result["generation"][field] = count
    return result


def aggregate(rows):
    valid = [r for r in rows if r["status"] == "ok"]
    relevant = [r for r in valid if not r["should_reject"]]
    oos = [r for r in valid if r["should_reject"]]
    metrics = {key: sum(r[key] for r in relevant) / len(relevant) if relevant else None for key in ("precision_at_k", "recall_at_k", "document_rr", "evidence_recall_at_k", "evidence_rr", "evidence_hit")}
    generated = [r for r in valid if r["generation"]["status"] == "ok"]
    tp = sum(r["should_reject"] and r["generation"]["rejected"] for r in generated)
    fp = sum(not r["should_reject"] and r["generation"]["rejected"] for r in generated)
    fn = sum(r["should_reject"] and not r["generation"]["rejected"] for r in generated)
    tn = len(generated) - tp - fp - fn
    rejection = {"samples": len(generated), "tp": tp, "fp": fp, "fn": fn, "tn": tn,
                 "precision": tp / (tp + fp) if tp + fp else None, "recall": tp / (tp + fn) if tp + fn else None,
                 "f1": 2 * tp / (2 * tp + fp + fn) if 2 * tp + fp + fn else None}
    latency = {stage: latency_stats([r["latency_ms"][stage] for r in valid if stage in r["latency_ms"]]) for stage in ("total", "rewrite", "retrieval", "generation")}
    return {"samples": len(rows), "valid_retrieval_samples": len(valid), "harness_errors": len(rows) - len(valid), "answerable_samples": len(relevant),
            "retrieval": metrics, "unanswerable_retrieval": {"samples": len(oos), "false_retrieval_rate": sum(not r["retrieval_abstained"] for r in oos) / len(oos) if oos else None},
            "generation_rejection": rejection, "generation_errors": sum(r["generation"]["status"] == "error" for r in valid),
            "faithfulness_review": {name: sum(r["generation"]["faithfulness"] == name for r in generated) for name in ("pass", "fail", "unsure", "unreviewed")},
            "usage": {field: {"samples": sum(r["generation"].get(field) is not None for r in generated), "sum": sum(r["generation"][field] for r in generated if r["generation"].get(field) is not None) if any(r["generation"].get(field) is not None for r in generated) else None} for field in ("input_tokens", "output_tokens")},
            "latency": latency}


def revision():
    root = Path(__file__).resolve().parents[1]
    try:
        sha = subprocess.run(["git", "rev-parse", "HEAD"], cwd=root, capture_output=True, text=True, check=True).stdout.strip()
        dirty = bool(subprocess.run(["git", "status", "--porcelain"], cwd=root, capture_output=True, check=True).stdout)
        return {"git_sha": sha, "dirty": dirty}
    except (OSError, subprocess.CalledProcessError):
        return {"git_sha": "unknown", "dirty": None}


def report(samples, observations, corpus, metadata, config, k):
    by_id = {}
    for row in observations:
        require(isinstance(row, dict) and row.get("id") not in by_id, "duplicate observation")
        by_id[row.get("id")] = row
    require(set(by_id) <= {s["id"] for s in samples}, "observation not present in selected split")
    rows = [score_sample(sample, by_id.get(sample["id"]), corpus, k) for sample in samples]
    summary = aggregate(rows)
    status = "incomplete" if summary["harness_errors"] or summary["generation_errors"] else "complete"
    return {"schema_version": 1, "evaluator_version": VERSION, "status": status, "created_at": datetime.now(timezone.utc).isoformat(),
            "metadata": metadata, "source": revision(), "declared_configuration": config, "configuration_attestation": "operator-supplied-not-runtime-verified", "k": k,
            "summary": summary, "groups": {tag: aggregate([r for r in rows if tag in r["tags"]]) for tag in sorted({tag for r in rows for tag in r["tags"]})},
            "samples": rows, "bad_cases": [r["id"] for r in rows if r["status"] == "error" or (not r["should_reject"] and r["evidence_recall_at_k"] < 1) or (r["should_reject"] and not r["retrieval_abstained"])],
            "limitations": ["Search mode sends query only; history labels do not prove multi-turn generation quality.", "An empty retrieval is not a generated refusal. Generation metrics require explicit imported observations.", "Faithfulness is an imported human review, never inferred from source labels.", "Latency uses nearest-rank percentiles on each stage's own observed samples; percentiles cannot be added.", "Missing usage remains missing; token sums only cover observed usage. No monetary cost is inferred."]}


def markdown(value):
    lines = ["# RAG quality evaluation", "", "Status: `" + value["status"] + "`; evaluator: `" + VERSION + "`.", "", "```json", json.dumps({"metadata": value["metadata"], "source": value["source"], "declared_configuration": value["declared_configuration"], "summary": value["summary"]}, ensure_ascii=False, indent=2), "```", "", "Bad cases: " + (", ".join(value["bad_cases"]) or "none"), ""]
    lines.extend("- " + item for item in value["limitations"])
    return "\n".join(lines) + "\n"


def save_report(prefix, value):
    path = Path(prefix)
    require(not any(Path(str(path) + suffix).exists() for suffix in (".json", ".md")), "report prefix already exists")
    path.parent.mkdir(parents=True, exist_ok=True)
    for suffix, text in ((".json", json.dumps(value, ensure_ascii=False, indent=2) + "\n"), (".md", markdown(value))):
        with Path(str(path) + suffix).open("x", encoding="utf-8") as target:
            target.write(text)


def compare(left, right, allow_changes=()):
    for key in ("schema_version", "evaluator_version", "k"):
        require(left.get(key) == right.get(key), "incompatible report " + key)
    require(left.get("evaluator_version") == VERSION, "unsupported evaluator version")
    for key in ("dataset_sha256", "fixtures_sha256", "split", "observation_source", "history_mode"):
        require(left["metadata"].get(key) == right["metadata"].get(key), "incompatible report " + key)
    require(left["status"] == right["status"] == "complete", "incomplete runs cannot be compared as baselines")
    require({r["id"] for r in left["samples"]} == {r["id"] for r in right["samples"]}, "sample population differs")
    def population(value):
        return {row["id"]: {"generation": row["generation"]["status"], "timing": sorted(row["latency_ms"]),
                            "reviewed": row["generation"].get("faithfulness", "unreviewed") != "unreviewed",
                            "usage": [key for key in ("input_tokens", "output_tokens") if row["generation"].get(key) is not None]} for row in value["samples"]}
    require(population(left) == population(right), "measurement population differs")
    allowed = {"model", "prompt_sha256", "capability_version", "retrieval", "source"}
    require(set(allow_changes) <= allowed, "invalid comparison change allowance")
    changed = []
    for key in sorted(allowed - {"source"}):
        if left["declared_configuration"].get(key) != right["declared_configuration"].get(key):
            require(key in allow_changes, "declare comparison change: " + key)
            changed.append(key)
    if left["source"] != right["source"]:
        require("source" in allow_changes, "declare comparison change: source")
        changed.append("source")
    def delta(a, b):
        if isinstance(a, dict) and isinstance(b, dict):
            return {key: delta(a[key], b[key]) for key in a.keys() & b.keys()}
        return b - a if type(a) in (int, float) and type(b) in (int, float) else None
    return {"evaluator_version": VERSION, "changed_dimensions": changed, "candidate_minus_baseline": delta(left["summary"], right["summary"]), "interpretation": "Observed difference only; no statistical significance or automatic publication approval."}


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, request, fp, code, msg, headers, newurl):
        raise ValueError("redirects are not allowed for credential-bearing evaluation requests")


class SessionApi:
    def __init__(self, base_url, timeout=15):
        parsed = urllib.parse.urlsplit(base_url)
        require(parsed.scheme == "https" or parsed.scheme == "http" and parsed.hostname in {"localhost", "127.0.0.1", "::1"}, "HTTP is allowed only on loopback; use HTTPS elsewhere")
        require(parsed.hostname and not parsed.username and not parsed.password and not parsed.query and not parsed.fragment, "invalid endpoint")
        require(0.1 <= timeout <= 60, "timeout must be 0.1..60 seconds")
        self.base = base_url.rstrip("/")
        self.session, token, stream = (os.environ[key] for key in ("RAG_SESSION_ID", "RAG_SESSION_TOKEN", "RAG_CLIENT_STREAM"))
        require(all(isinstance(v, str) and v and "\r" not in v and "\n" not in v for v in (self.session, token, stream)), "missing or invalid session credentials")
        self.binding = {"endpoint_sha256": digest(self.base.encode()), "session_sha256": digest(self.session.encode())}
        self.root = self.base + "/api/sessions/" + urllib.parse.quote(self.session, safe="") + "/knowledge"
        self.headers = {"Authorization": "Bearer " + token, "X-Client-Stream": stream, "Content-Type": "application/json"}
        self.opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())
        self.timeout = timeout

    def request(self, suffix="", body=None):
        started = time.monotonic()
        request = urllib.request.Request(self.root + suffix, data=json.dumps(body).encode() if body is not None else None, headers=self.headers)
        with self.opener.open(request, timeout=self.timeout) as response:
            require(response.headers.get_content_type() == "application/json", "expected JSON API response")
            chunks, size = [], 0
            while True:
                remaining = self.timeout - (time.monotonic() - started)
                require(remaining > 0, "response deadline exceeded")
                sock = getattr(getattr(getattr(response, "fp", None), "raw", None), "_sock", None)
                if sock is not None:
                    sock.settimeout(remaining)
                chunk = response.read1(min(65536, RESPONSE_LIMIT + 1 - size))
                if not chunk:
                    break
                chunks.append(chunk); size += len(chunk)
                require(size <= RESPONSE_LIMIT, "response byte budget exceeded")
        return json.loads(b"".join(chunks)), (time.monotonic() - started) * 1000


def prepare(api, corpus, corpus_hash, manifest_id, mapping_path):
    require(not Path(mapping_path).exists(), "mapping file already exists")
    existing, _ = api.request()
    require(isinstance(existing, list) and not existing, "fixture import requires an empty dedicated test Session")
    mapping = {"version": 1, "complete": False, "manifest_id": manifest_id, "fixtures_sha256": corpus_hash, **api.binding, "documents": {}}
    path = Path(mapping_path); path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("x", encoding="utf-8") as target:
        target.write(json.dumps(mapping, indent=2) + "\n")
    for name, value in corpus.items():
        stored, _ = api.request(body={"title": value["title"], "source": "eval://" + manifest_id + "/" + name, "content": value["content"]})
        require(isinstance(stored, dict) and isinstance(stored.get("document_id"), str) and ID.fullmatch(stored["document_id"]), "invalid ingest response")
        mapping["documents"][name] = stored["document_id"]
        path.write_text(json.dumps(mapping, indent=2) + "\n", encoding="utf-8")
    mapping["complete"] = True
    path.write_text(json.dumps(mapping, indent=2) + "\n", encoding="utf-8")
    return mapping


def search(api, samples, corpus, corpus_hash, mapping, k):
    require(mapping.get("version") == 1 and mapping.get("complete") is True and mapping.get("fixtures_sha256") == corpus_hash, "incomplete or incompatible fixture mapping")
    require(all(mapping.get(key) == value for key, value in api.binding.items()), "fixture mapping belongs to a different endpoint or Session")
    documents = mapping.get("documents", {})
    require(documents.keys() == corpus.keys() and len(set(documents.values())) == len(documents), "invalid fixture mapping")
    reverse = {value: key for key, value in documents.items()}
    observations = []
    for sample in samples:
        try:
            hits, elapsed = api.request("/search", {"query": sample["query"], "top_k": k})
            require(isinstance(hits, list) and len(hits) <= k, "invalid search response")
            require(all(isinstance(h, dict) and h.get("document_id") in reverse and isinstance(h.get("text"), str) for h in hits), "search returned non-fixture data")
            observations.append({"id": sample["id"], "status": "ok", "hits": [{"fixture": reverse[h["document_id"]], "text": h["text"]} for h in hits], "latency_ms": {"retrieval": elapsed, "total": elapsed}})
        except (OSError, ValueError, urllib.error.URLError):
            # Never put an HTTP body, URL, query, token or raw exception into report output.
            observations.append({"id": sample["id"], "status": "error", "error_code": "SEARCH_REQUEST_FAILED"})
    return observations
