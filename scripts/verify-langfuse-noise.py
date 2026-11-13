#!/usr/bin/env python3
"""Check Langfuse allowlisting/compaction and trace sampling with labelled synthetic spans.

Default: offline static simulation of the checked-in OTTL subset, NOT collector validation.
Runtime: --otlp-url URL plus --export-file FILE (collector JSON file exporter), or
--langfuse-url URL (LANGFUSE_AUTH required). Use an isolated collector with a short
LANGFUSE_DECISION_WAIT; --late-delay must exceed that wait plus its 1s evaluation tick.
No model/tool calls. No credentials or span bodies are printed.
"""
import argparse
import ast
from collections import defaultdict
from fractions import Fraction
import json
import os
from pathlib import Path
import re
import time
import urllib.parse
import urllib.request
import uuid

ROOT = Path(__file__).resolve().parents[1]
PROCESSORS = ["memory_limiter", "transform/langfuse_error_status", "filter/langfuse_allowlist", "tail_sampling/langfuse",
              "filter/langfuse_compact", "batch"]


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def processor(text, name):
    match = re.search(r"^  " + re.escape(name) + r":\n(.*?)(?=^  \S|^\S)", text, re.M | re.S)
    require(match is not None, "missing processor: " + name)
    return match.group(1)


def expressions(block):
    result = []
    for line in block.splitlines():
        if line.startswith("        - "):
            value = ast.literal_eval(line[10:])
            require(isinstance(value, str), "non-string OTTL condition")
            source = value.replace("resource.attributes", "resource").replace("status.code", "status")
            source = re.sub(r"\bnil\b", "None", source)
            tree = ast.parse(source, mode="eval")
            allowed = (ast.Expression, ast.BoolOp, ast.And, ast.Or, ast.UnaryOp, ast.Not,
                       ast.Compare, ast.Eq, ast.NotEq, ast.Name, ast.Load, ast.Constant,
                       ast.Subscript, ast.Call)
            for node in ast.walk(tree):
                require(isinstance(node, allowed), "unsupported OTTL subset; use collector validation")
                if isinstance(node, ast.Name):
                    require(node.id in {"resource", "attributes", "status", "name", "IsMatch", "STATUS_CODE_ERROR"},
                            "unsupported OTTL identifier")
                if isinstance(node, ast.Call):
                    require(isinstance(node.func, ast.Name) and node.func.id == "IsMatch"
                            and len(node.args) == 2 and not node.keywords, "unsupported OTTL call")
            result.append(compile(tree, "<OTTL static subset>", "eval"))
    require(result, "no OTTL conditions")
    return result


def env_number(block, field, variable, default):
    pattern = r"^\s+" + field + r": \$\{env:" + variable + r":-" + str(default) + r"\}$"
    require(re.search(pattern, block, re.M), "missing environment-backed " + field)
    return float(os.environ.get(variable, default))


def configuration():
    texts = [(ROOT / "deploy/observability" / name).read_text() for name in
             ("collector.langfuse.yml", "collector.langfuse-local.yml")]
    sections = []
    for text in texts:
        require("filter/langfuse_maintenance" not in text and "filter/langfuse_transport_noise" not in text,
                "obsolete blacklist present")
        require("processors: [" + ", ".join(PROCESSORS) + "]" in text, "incorrect Langfuse processor order")
        require('x-langfuse-ingestion-version: "4"' in text
                and 'Authorization: "Basic ${env:LANGFUSE_AUTH}"' in text
                and "storage: file_storage/exports" in text and "fsync: true" in text,
                "export authentication/persistent queue contract changed")
        require("limit_mib: 128" in processor(text, "memory_limiter")
                and "spike_limit_mib: 32" in processor(text, "memory_limiter"), "memory limiter changed")
        blocks = [processor(text, name) for name in PROCESSORS[1:-1]]
        require(all("error_mode: propagate" in blocks[i] for i in (0, 1, 3)), "filters must fail closed")
        sections.append(blocks)
    require(sections[0] == sections[1], "Langfuse processor configurations differ")
    normalization, allow, sampling, compact = sections[0]
    require('set(status.code, STATUS_CODE_ERROR) where resource.attributes["service.name"] == "stream-agent" and attributes["langfuse.observation.level"] == "ERROR"' in normalization,
            "missing explicit application error normalization")
    require("type: status_code" in sampling and "status_codes: [ERROR]" in sampling,
            "missing ERROR policy")
    require("type: latency" in sampling and "type: probabilistic" in sampling, "missing sampling policy")
    for field, value in [("num_traces", 512), ("expected_new_traces_per_sec", 1),
                         ("sampled_cache_size", 8192), ("non_sampled_cache_size", 32768)]:
        require(re.search(r"^\s+" + field + ": " + str(value) + "$", sampling, re.M), "unexpected " + field)
    require("decision_wait: ${env:LANGFUSE_DECISION_WAIT:-75m}" in sampling, "missing decision window")
    percentage = env_number(sampling, "sampling_percentage", "LANGFUSE_SAMPLE_PERCENTAGE", 20)
    slow_ms = env_number(sampling, "threshold_ms", "LANGFUSE_SLOW_TRACE_MS", 30000)
    require(0 <= percentage <= 100 and slow_ms > 0, "invalid sampling settings")
    # v0.123.0 probabilistic.go uses this salt when hash_salt is omitted.
    require("hash_salt:" not in sampling, "static hash needs updating for the configured salt")
    return expressions(allow), expressions(compact), percentage, slow_ms


def values(attributes):
    return {item["key"]: next(iter(item["value"].values())) for item in attributes}


def drops(conditions, service, span):
    context = {"resource": defaultdict(lambda: None, {"service.name": service}),
               "attributes": defaultdict(lambda: None, values(span["attributes"])),
               "name": span["name"], "status": span["status"]["code"], "STATUS_CODE_ERROR": 2,
               "IsMatch": lambda value, pattern: re.search(pattern, value) is not None}
    return any(eval(condition, {"__builtins__": {}}, context) for condition in conditions)


def probability(trace, percentage):
    # Exact FNV-1a over salt then 16 raw trace ID bytes, as in v0.123.0.
    hashed = 14695981039346656037
    for byte in b"default-hash-seed" + bytes.fromhex(trace):
        hashed = ((hashed ^ byte) * 1099511628211) & ((1 << 64) - 1)
    return hashed <= int(Fraction(percentage / 100) * ((1 << 64) - 1))


def attrs(items):
    return [{"key": key, "value": {"boolValue" if isinstance(value, bool) else "stringValue": value}}
            for key, value in items.items()]


def fixtures(percentage, slow_ms):
    now = time.time_ns()
    first, late, kept, rejected = [], [], set(), set()
    error_trace = uuid.uuid4().hex

    def span(name, trace=error_trace, service="stream-agent", tags=None, status=1, duration_ms=1):
        value = {"traceId": trace, "spanId": uuid.uuid4().hex[:16], "name": name, "kind": 1,
                 "startTimeUnixNano": str(now), "endTimeUnixNano": str(now + int(duration_ms * 1e6)),
                 "attributes": attrs({"test.synthetic": True, **(tags or {})}), "status": {"code": status}}
        return service, value

    def case(name, keep, **kwargs):
        item = span(name, **kwargs)
        first.append(item)
        (kept if keep else rejected).add(item[1]["spanId"])

    for name in ["task run-worker.poll", "task brand-new-maintenance", "worker.recovery.scan",
                 "http get /api/v1/tasks/{id}", "http head /health", "http options /api/v1/tasks",
                 "http post /api/v1/schedules/claim", "http post /api/v1/schedules/runs/{id}/heartbeat",
                 "http post /api/v1/schedules/runs/{id}/complete", "http post /api/v1/context-resources/{id}/release",
                 "http post /api/account/conversations/c/channels/h/devices/d/ack", "evalsha", "get", "set"]:
        case(name, False, tags={"outcome": "SUCCESS", "exception": "none"})
    case("http get /exception-without-error-status", False, tags={"exception": "IOException"})
    for service in ["worker", "web", "another-service", None]:
        case("agent.run", False, service=service, tags={"api.task_id": "synthetic"}, status=2)
    for name in ["agent.stage.llm", "agent.stage.memory", "agent.stage.rag", "agent.stage.context",
                 "agent.stage.new", "agent.task.queue", "agent.task.output", "agent.task.complete"]:
        case(name, False, tags={"api.task_id": "synthetic"})
        case(name, True, status=2)
    for name in ["agent.run", "agent.model.request", "agent.model.turn", "agent.tool.call", "agent.task.fail",
                 "agent.routing", "agent.workflow.dispatch", "agent.future.operation"]:
        case(name, True)
    for tag in ["api.task_id", "run.id", "session.id"]:
        case("custom.task.operation", True, tags={tag: "synthetic"})
    case("http get /failed", True, status=2)
    case("worker.recovery.scan", True, status=2)
    case("http post /api/v1/schedules/claim", True, tags={"run.id": "synthetic"})
    case("agent.stage.llm", True, tags={"langfuse.observation.level": "ERROR"})
    case("worker.recovery.scan", True, tags={"langfuse.observation.level": "ERROR"})
    case("agent.task.output", False, tags={"langfuse.observation.level": "WARNING"})
    case("agent.stage.llm", False, service="worker", tags={"langfuse.observation.level": "ERROR"})
    decisions = {}
    for i in range(200):
        trace = uuid.uuid4().hex
        decisions[trace] = probability(trace, percentage)
        for name in ["agent.model.turn", "agent.model.request"]:
            case(name, decisions[trace], trace=trace)
        # All late spans must inherit the first decision, including a late error on a dropped trace.
        item = span("agent.late.synthetic", trace=trace, status=2 if i == 0 else 1)
        late.append(item)
        (kept if decisions[trace] else rejected).add(item[1]["spanId"])
    slow_trace = uuid.uuid4().hex
    case("agent.model.request", True, trace=slow_trace, duration_ms=slow_ms + 1)
    case("agent.tool.call", True, trace=slow_trace)
    return first, late, kept, rejected, decisions


def body(items):
    return {"resourceSpans": [{"resource": {"attributes": attrs({"service.name": service}) if service else []},
                              "scopeSpans": [{"scope": {"name": "stream-agent-noise-verification"}, "spans": [span]}]}
                             for service, span in items]}


def normalized(service, span):
    if service == "stream-agent" and values(span["attributes"]).get("langfuse.observation.level") == "ERROR":
        return {**span, "status": {"code": 2}}
    return span


def static_verify(allow, compact, percentage, slow_ms, first, late, expected, decisions):
    traces = defaultdict(list)
    for service, span in first:
        span = normalized(service, span)
        if not drops(allow, service, span):
            traces[span["traceId"]].append((service, span))
    cached = {}
    found = set()
    for trace, spans in traces.items():
        duration = (max(int(s[1]["endTimeUnixNano"]) for s in spans)
                    - min(int(s[1]["startTimeUnixNano"]) for s in spans)) / 1e6
        cached[trace] = (any(s[1]["status"]["code"] == 2 for s in spans)
                         or duration >= slow_ms or probability(trace, percentage))
        for service, span in spans:
            if cached[trace] and not drops(compact, service, span):
                found.add(span["spanId"])
    for service, span in late:
        span = normalized(service, span)
        if not drops(allow, service, span) and cached[span["traceId"]] and not drops(compact, service, span):
            found.add(span["spanId"])
    require(found == expected, "static synthetic whitelist/sampling expectations failed")
    require(all(cached[trace] == decision for trace, decision in decisions.items()), "trace sampling mismatch")


def read_file(path):
    found = set()
    if path.exists():
        for line in path.read_text().splitlines():
            for resource in json.loads(line).get("resourceSpans", []):
                for scope in resource.get("scopeSpans", []):
                    for span in scope.get("spans", []):
                        found.add(span["spanId"])
    return found


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--static", action="store_true")
    parser.add_argument("--otlp-url")
    destination = parser.add_mutually_exclusive_group()
    destination.add_argument("--export-file", type=Path)
    destination.add_argument("--langfuse-url")
    parser.add_argument("--late-delay", type=float, default=4)
    parser.add_argument("--timeout", type=float, default=30)
    args = parser.parse_args()
    allow, compact, percentage, slow_ms = configuration()
    first, late, expected, rejected, decisions = fixtures(percentage, slow_ms)
    static_verify(allow, compact, percentage, slow_ms, first, late, expected, decisions)
    mode = "STATIC_SIMULATION"
    if not args.static and args.otlp_url:
        require(args.export_file or args.langfuse_url, "specify a runtime verification destination")
        for url in [args.otlp_url, args.langfuse_url]:
            if url:
                parsed = urllib.parse.urlparse(url)
                require(parsed.scheme in {"http", "https"} and not parsed.username and not parsed.password,
                        "URLs must be HTTP(S) without embedded credentials")
        auth = os.environ.get("LANGFUSE_AUTH")
        require(not args.langfuse_url or auth, "LANGFUSE_AUTH is required")
        http = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        def send(items):
            request = urllib.request.Request(args.otlp_url.rstrip("/") + "/v1/traces",
                                             data=json.dumps(body(items)).encode(),
                                             headers={"Content-Type": "application/json"})
            with http.open(request, timeout=10) as response:
                result = json.load(response)
                require(response.status == 200 and not result.get("partialSuccess"), "OTLP ingest rejected spans")
        send(first)
        time.sleep(args.late_delay)
        send(late)
        own = expected | rejected
        traces = {s["traceId"] for _, s in first}
        deadline = time.monotonic() + args.timeout
        while True:
            if args.export_file:
                found = read_file(args.export_file) & own
            else:
                found = set()
                for trace in traces:
                    query = urllib.parse.urlencode({"limit": 100, "fields": "core,basic", "filter": json.dumps([
                        {"type": "string", "column": "traceId", "operator": "=", "value": trace}])})
                    request = urllib.request.Request(args.langfuse_url.rstrip("/") + "/api/public/v2/observations?" + query,
                                                     headers={"Authorization": "Basic " + auth})
                    with http.open(request, timeout=15) as response:
                        found.update(item["id"] for item in json.load(response)["data"])
            require(not found & rejected, "collector exported a rejected synthetic span")
            # Wait through the full observation window to catch delayed unwanted exports.
            if time.monotonic() >= deadline:
                require(found == expected, "runtime synthetic span set mismatch")
                break
            time.sleep(1)
        mode = "COLLECTOR_RUNTIME"
    else:
        require(not args.export_file and not args.langfuse_url, "runtime verification requires --otlp-url")
    print(json.dumps({"status": "PASSED", "mode": mode, "submitted": len(first) + len(late),
                      "retained": len(expected), "dropped": len(rejected), "fast_success_traces": len(decisions),
                      "sampled_fast_success_traces": sum(decisions.values()), "percentage": percentage,
                      "late_spans": len(late), "model_calls_created": 0, "tool_calls_created": 0}))


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        # HTTP exception strings and response bodies may contain deployment details.
        if isinstance(error, RuntimeError):
            raise SystemExit(str(error)) from None
        raise SystemExit("Verification failed (" + type(error).__name__ + ")") from None
