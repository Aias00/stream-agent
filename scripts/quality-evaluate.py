#!/usr/bin/env python3
"""Evaluate versioned fixtures offline or through an explicitly selected test Session."""
import argparse
import json
import sys

sys.dont_write_bytecode = True
import quality_eval as quality


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    prepare = commands.add_parser("prepare", help="explicitly upload fixtures into an empty dedicated test Session")
    for name in ("offline", "search"):
        command = commands.add_parser(name)
        command.add_argument("--dataset", required=True)
        command.add_argument("--fixtures", required=True)
        command.add_argument("--config", required=True)
        command.add_argument("--split", choices=("dev", "holdout", "all"), default="dev")
        command.add_argument("--k", type=int, default=4)
        command.add_argument("--out", required=True, help="new report prefix; existing reports are never replaced")
        if name == "offline":
            command.add_argument("--results", required=True)
            command.add_argument("--observation-source", choices=("synthetic", "imported"), default="synthetic")
        else:
            command.add_argument("--mapping", required=True)
            command.add_argument("--url", default="http://127.0.0.1:18080")
            command.add_argument("--timeout", type=float, default=15)
            command.add_argument("--execute", action="store_true")
    prepare.add_argument("--fixtures", required=True)
    prepare.add_argument("--mapping", required=True)
    prepare.add_argument("--url", default="http://127.0.0.1:18080")
    prepare.add_argument("--timeout", type=float, default=15)
    prepare.add_argument("--execute", action="store_true")
    prepare.add_argument("--allow-fixture-write", action="store_true")
    compare = commands.add_parser("compare")
    compare.add_argument("baseline")
    compare.add_argument("candidate")
    compare.add_argument("--allow-change", action="append", choices=("model", "prompt_sha256", "capability_version", "retrieval", "source"), default=[])
    args = parser.parse_args(argv)
    if args.command == "compare":
        print(json.dumps(quality.compare(quality.load_json(args.baseline), quality.load_json(args.candidate), args.allow_change), ensure_ascii=False, indent=2))
        return 0
    if args.command in ("search", "prepare") and not args.execute:
        parser.error("network execution requires --execute and explicit test Session credentials")
    if args.command == "prepare" and not args.allow_fixture_write:
        parser.error("fixture import requires --allow-fixture-write")
    manifest_id, corpus, corpus_hash = quality.load_corpus(args.fixtures)
    if args.command == "prepare":
        quality.prepare(quality.SessionApi(args.url, args.timeout), corpus, corpus_hash, manifest_id, args.mapping)
        print("Fixture mapping saved; credentials were not written.")
        return 0
    quality.require(1 <= args.k <= 10, "k must be 1..10")
    samples, dataset_hash, all_ids = quality.load_dataset(args.dataset, corpus, args.split)
    config = quality.load_config(args.config)
    if args.command == "offline":
        observations = quality.read_rows(args.results)
        quality.require(all(r.get("id") in all_ids for r in observations), "unknown observation sample")
        ids = {sample["id"] for sample in samples}
        observations = [r for r in observations if r.get("id") in ids]
        source = args.observation_source
    else:
        observations = quality.search(quality.SessionApi(args.url, args.timeout), samples, corpus, corpus_hash, quality.load_json(args.mapping), args.k)
        source = "live-retrieval"
    metadata = {"manifest_id": manifest_id, "dataset_sha256": dataset_hash, "fixtures_sha256": corpus_hash, "split": args.split,
                "observation_source": source, "history_mode": "query-only" if args.command == "search" else "imported-observations"}
    result = quality.report(samples, observations, corpus, metadata, config, args.k)
    quality.save_report(args.out, result)
    print(json.dumps({"status": result["status"], "summary": result["summary"]}, ensure_ascii=False, indent=2))
    return 0 if result["status"] == "complete" else 2


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError, KeyError) as error:
        # File/API errors may contain credentials or private content. Details stay out of the CLI.
        print("Evaluation failed: invalid input, unavailable resource, or incompatible report (" + type(error).__name__ + ").", file=sys.stderr)
        sys.exit(2)
