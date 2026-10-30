#!/usr/bin/env python3
"""Evaluate the running session-scoped retriever against independently labeled JSONL queries."""
import argparse
import json
import os
import urllib.request
import urllib.parse
import runpy
import sys
from pathlib import Path


def evaluate(hits, relevant, k):
    ranked = list(dict.fromkeys(hit["document_id"] for hit in hits))[:k]
    correct = sum(doc in relevant for doc in ranked)
    rr = next((1 / (i + 1) for i, doc in enumerate(ranked) if doc in relevant), 0)
    return correct / k, correct / len(relevant), rr


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("labels", help='JSONL: {"query":"...","relevant_document_ids":["..."]}')
    parser.add_argument("--url", default="http://127.0.0.1:18080")
    parser.add_argument("--k", type=int, default=4)
    args = parser.parse_args()
    if not 1 <= args.k <= 10:
        parser.error("k must be 1..10")
    session, token, stream = (os.environ[key] for key in ("RAG_SESSION_ID", "RAG_SESSION_TOKEN", "RAG_CLIENT_STREAM"))
    headers = {"Authorization": "Bearer " + token, "X-Client-Stream": stream, "Content-Type": "application/json"}
    endpoint = args.url.rstrip("/") + "/api/sessions/" + urllib.parse.quote(session, safe="") + "/knowledge/search"
    scores = []
    with open(args.labels, encoding="utf-8") as source:
        for line in source:
            if not line.strip():
                continue
            label = json.loads(line)
            relevant = set(label["relevant_document_ids"])
            if not relevant:
                raise ValueError("each query needs at least one independently labeled relevant document")
            request = urllib.request.Request(endpoint, json.dumps({"query": label["query"], "top_k": args.k}).encode(), headers)
            with urllib.request.urlopen(request, timeout=15) as response:
                hits = json.load(response)
            scores.append(evaluate(hits, relevant, args.k))
    if not scores:
        raise ValueError("empty evaluation set")
    print(json.dumps(dict(zip(("precision_at_k", "recall_at_k", "mrr"), (sum(values) / len(scores) for values in zip(*scores))), queries=len(scores), k=args.k), indent=2))


if __name__ == "__main__":
    # Existing labels/--url/--k calls keep their original output contract.
    # The explicit suite prefix opts into versioned fixtures and comparison reports.
    if sys.argv[1:2] == ["--suite"]:
        sys.argv = [str(Path(__file__).with_name("quality-evaluate.py")), *sys.argv[2:]]
        runpy.run_path(sys.argv[0], run_name="__main__")
    else:
        main()
