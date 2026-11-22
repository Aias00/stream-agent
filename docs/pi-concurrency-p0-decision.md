# Pi 1.5.2 P0 decision

Recommendation: **NO_GO_BOTH**. Production readiness: **NO_GO**. P1-P6 authorized: **false**.

This record binds to actual origin-owned observations. A completed harness is not proof of passing gates. A controlled failure, missing vendor or unknown demand remains a No-Go input. No alternative implementation, fallback, daemon, schema migration, queue replay or deployment is authorized by this record.

| Mode | Condition | Valid trials | Valid tasks | Median task ms | p95 task ms | Median container peak bytes | Outcome |
|---|---|---:|---:|---:|---:|---:|---|
| A | cold | 10 | 40 | 219.05475000001024 | 710.7732919999398 | 462725120.0 | measured |
| A | warm | 10 | 40 | 216.1667295000516 | 245.46933300001547 | 467582976.0 | measured |
| A | cold_noisy | 10 | 40 | 312.75345899991225 | 1218.4086259999312 | 465491968.0 | measured |
| A | warm_noisy | 10 | 40 | 241.72925049974583 | 281.3850010000169 | 469180416.0 | measured |
| B | cold | 0 | 0 | None | None | None | insufficient |
| B | warm | 0 | 0 | None | None | None | insufficient |
| B | cold_noisy | 0 | 0 | None | None | None | insufficient |
| B | warm_noisy | 0 | 0 | None | None | None | insufficient |
| C | cold | 10 | 40 | 645.2986460000975 | 1137.1795420001727 | 461318144.0 | controlled_failure |
| C | warm | 9 | 36 | 238.16893699998036 | 272.8184589999728 | 466944000 | insufficient |
| C | cold_noisy | 9 | 36 | 746.2376880001975 | 1454.4586669998243 | 463486976 | insufficient |
| C | warm_noisy | 9 | 36 | 280.5170624998864 | 314.56775100016966 | 467951616 | insufficient |

## B and C gates

```json
{
  "B": {
    "source_audit_complete": true,
    "native_http_pass": false,
    "production_guard_and_cleanup": true,
    "A_baseline_all_four_strata_qualified": true,
    "measured_all_four_strata_10_trials": false,
    "same_request_work_shape_qualified": false,
    "five_native_cli_layers_qualified": false,
    "strict_partition_demand_known": false,
    "owned_fault_process_stop_proof": false,
    "independent_sigkill_and_peer_survival": false,
    "independent_abort_and_peer_survival": false,
    "independent_process_contract_preserved": true,
    "overall": "NO_GO"
  },
  "C": {
    "source_audit_complete": true,
    "native_http_pass": false,
    "production_guard_and_cleanup": true,
    "A_baseline_all_four_strata_qualified": true,
    "measured_all_four_strata_10_trials": false,
    "same_request_work_shape_qualified": false,
    "five_native_cli_layers_qualified": false,
    "strict_partition_demand_known": false,
    "owned_fault_process_stop_proof": true,
    "independent_sigkill_and_peer_survival": false,
    "independent_abort_and_peer_survival": true,
    "independent_process_contract_preserved": false,
    "overall": "NO_GO"
  }
}
```

## Five CLI coverage

| Vendor | Native status | Reason |
|---|---|---|
| pi | tested | Actual bundled Pi CLI RPC inside existing image produced validated local HTTP fixture responses; other native vendors remain untested |
| codex | not_tested | Existing executable/package found read-only; native local-provider operation was not executed |
| claude | not_tested | Existing executable/package found read-only; native local-provider operation was not executed |
| gemini | not_available | No binary/package at enumerated existing paths; no install/download authorized |
| opencode | not_available | No binary/package at enumerated existing paths; no install/download authorized |

## Request equivalence and noisy neighbor measurements

```json
{
  "request_equivalence": {
    "qualified": false,
    "valid_trial_counts": {
      "A": 40,
      "B": 0,
      "C": 37
    },
    "normalized_request_shape_hashes": {
      "A": {
        "0": [
          "de0cf8c63e43736ed8cf770a414c2ac4eb5d8f6e59f33d063630188942e67739"
        ],
        "1": [
          "eb424bafb2e859bb092ecf3c5302c7a6ed8705bca72dc1ff55c57a39985602ff"
        ],
        "2": [
          "7d488c9ef2b1173f00539e76e334152ce6616eb0cf16d12ae96462c3ab7b4123"
        ],
        "3": [
          "dc9ef6e89de889589ef6f78df54ea04bcaad0e069b89865a738bb77e4975e269"
        ]
      },
      "B": {
        "0": [],
        "1": [],
        "2": [],
        "3": []
      },
      "C": {
        "0": [
          "de0cf8c63e43736ed8cf770a414c2ac4eb5d8f6e59f33d063630188942e67739"
        ],
        "1": [
          "8f2e5305f27dc9f3469bc3120729caed1a80b1f496bd9fc8d8ccdc31db6d65ba"
        ],
        "2": [
          "7d488c9ef2b1173f00539e76e334152ce6616eb0cf16d12ae96462c3ab7b4123"
        ],
        "3": [
          "86c4d7955c4f5434d01af2f5728f302367aaa4868d2c2efb67d705eb45ea1bba"
        ]
      }
    },
    "reason": "Exact hashes after removal ONLY of model, prompt_cache_key and synthetic case lane; system/cwd/options/transcript differences remain. Missing rows or differences prohibit apples-to-apples performance claims.",
    "raw_evidence": "host-trials/*/trial.json traces; raw bytes/hash/roles retained"
  },
  "noisy_neighbor": {
    "conditions": [
      "cold_noisy",
      "warm_noisy"
    ],
    "comparisons": {
      "A": {
        "cold": {
          "observed_lane": "a",
          "clean": {
            "n": 40,
            "median": 219.05475000001024,
            "p95": 710.7732919999398,
            "stdev": 203.29266519255646,
            "min": 202.44424999994226,
            "max": 728.0804169999901,
            "method": "nearest-rank p95 of raw valid observations; task/trial denominators reported separately"
          },
          "noisy": {
            "n": 40,
            "median": 312.75345899991225,
            "p95": 1218.4086259999312,
            "stdev": 357.95623664700156,
            "min": 211.17400000011548,
            "max": 1728.4567509999033,
            "method": "nearest-rank p95 of raw valid observations; task/trial denominators reported separately"
          },
          "median_ratio": 1.427741051038143,
          "p95_ratio": 1.7142014756514437,
          "sdk_event_loop_jitter_ms": {
            "n": 0,
            "median": null,
            "p95": null,
            "stdev": null,
            "method": "no valid samples; no percentile"
          },
          "independent_neighbor": false
        },
        "warm": {
          "observed_lane": "a",
          "clean": {
            "n": 40,
            "median": 216.1667295000516,
            "p95": 245.46933300001547,
            "stdev": 12.509355877158109,
            "min": 204.25974999996834,
            "max": 264.61416699993424,
            "method": "nearest-rank p95 of raw valid observations; task/trial denominators reported separately"
          },
          "noisy": {
            "n": 40,
            "median": 241.72925049974583,
            "p95": 281.3850010000169,
            "stdev": 21.744215806859142,
            "min": 204.6867919997312,
            "max": 295.6097089997493,
            "method": "nearest-rank p95 of raw valid observations; task/trial denominators reported separately"
          },
          "median_ratio": 1.1182537250705278,
          "p95_ratio": 1.146314277066941,
          "sdk_event_loop_jitter_ms": {
            "n": 0,
            "median": null,
            "p95": null,
            "stdev": null,
            "method": "no valid samples; no percentile"
          },
          "independent_neighbor": false
        }
      },
      "B": {
        "cold": {
          "observed_lane": "b",
          "clean": {
            "n": 0,
            "median": null,
            "p95": null,
            "stdev": null,
            "method": "no valid samples; no percentile"
          },
          "noisy": {
            "n": 0,
            "median": null,
            "p95": null,
            "stdev": null,
            "method": "no valid samples; no percentile"
          },
          "median_ratio": null,
          "p95_ratio": null,
          "sdk_event_loop_jitter_ms": {
            "n": 0,
            "median": null,
            "p95": null,
            "stdev": null,
            "method": "no valid samples; no percentile"
          },
          "independent_neighbor": true
        },
        "warm": {
          "observed_lane": "b",
          "clean": {
            "n": 0,
            "median": null,
            "p95": null,
            "stdev": null,
            "method": "no valid samples; no percentile"
          },
          "noisy": {
            "n": 0,
            "median": null,
            "p95": null,
            "stdev": null,
            "method": "no valid samples; no percentile"
          },
          "median_ratio": null,
          "p95_ratio": null,
          "sdk_event_loop_jitter_ms": {
            "n": 0,
            "median": null,
            "p95": null,
            "stdev": null,
            "method": "no valid samples; no percentile"
          },
          "independent_neighbor": true
        }
      },
      "C": {
        "cold": {
          "observed_lane": "b",
          "clean": {
            "n": 20,
            "median": 647.8873755000532,
            "p95": 1137.1795420001727,
            "stdev": 415.05521861909176,
            "min": 243.86108399997465,
            "max": 1225.495375999948,
            "method": "nearest-rank p95 of raw valid observations; task/trial denominators reported separately"
          },
          "noisy": {
            "n": 18,
            "median": 752.6631254999666,
            "p95": 1458.2100420000497,
            "stdev": 508.31862562275876,
            "min": 243.16837499989197,
            "max": 1458.2100420000497,
            "method": "nearest-rank p95 of raw valid observations; task/trial denominators reported separately"
          },
          "median_ratio": 1.161719079522186,
          "p95_ratio": 1.2823041464808802,
          "sdk_event_loop_jitter_ms": {
            "n": 204,
            "median": 12.978291500010528,
            "p95": 166.8609160000924,
            "stdev": 124.57217472116821,
            "min": 0,
            "max": 738.6007920000702,
            "method": "nearest-rank p95 of raw valid observations; task/trial denominators reported separately"
          },
          "independent_neighbor": true
        },
        "warm": {
          "observed_lane": "b",
          "clean": {
            "n": 18,
            "median": 242.12297899986152,
            "p95": 308.7626249999739,
            "stdev": 21.358621762137012,
            "min": 222.53062499989755,
            "max": 308.7626249999739,
            "method": "nearest-rank p95 of raw valid observations; task/trial denominators reported separately"
          },
          "noisy": {
            "n": 18,
            "median": 284.2842294999864,
            "p95": 319.2821249999106,
            "stdev": 20.60162624351375,
            "min": 244.55229199957103,
            "max": 319.2821249999106,
            "method": "nearest-rank p95 of raw valid observations; task/trial denominators reported separately"
          },
          "median_ratio": 1.1741315536190764,
          "p95_ratio": 1.0340698619204236,
          "sdk_event_loop_jitter_ms": {
            "n": 178,
            "median": 7.464417000068352,
            "p95": 36.0035410001874,
            "stdev": 11.780952303252933,
            "min": 0,
            "max": 60.67983300006017,
            "method": "nearest-rank p95 of raw valid observations; task/trial denominators reported separately"
          },
          "independent_neighbor": true
        }
      }
    },
    "noise_definition": "20ms same-task-process busy wait every50ms; no extra noisy process; starts at task process bootstrap including warmup",
    "comparison_validity": "A is self-noise; B/C lane b is the peer. Trial/task/jitter denominators differ; raw task timestamps, CPU throttling, emulation, request shapes and failures must be reviewed."
  }
}
```

## Strict partitions and demand

```json
{
  "period": {
    "start_ms": 1795084008305,
    "end_ms": 1795170408305,
    "row_count": 13,
    "cap": 1000,
    "truncated": false
  },
  "strict_partition_reuse": {
    "observed_lease_rows": 13,
    "distinct_strict_partition_hashes": 1,
    "repeat_partition_rows": 12,
    "repeat_partition_fraction": 0.9230769230769231,
    "observed_same_generation_repeat_leases": 6,
    "denominator": "observed lease rows only; not all submitted tasks, not a cache hit rate",
    "partition_frequencies": {
      "2966c71d3c60c6ac19ba8485dc31b2a7046ec8f325b1d3a09c60ad6f0006b801": 13
    }
  },
  "actual_overlap": {
    "engine_or_provider_execution": "unknown",
    "reason": "lease creation includes preparation; cleaned_at includes cleanup; current run timestamps may span queue/setup/epoch recovery. No per-engine/native request timing in this export.",
    "same_partition_lease_interval_pairs": 0,
    "complete_lease_intervals": 13,
    "same_partition_run_interval_pairs": 0,
    "complete_run_intervals": 13,
    "run_windows_excluded_for_unknown_or_mismatched_epoch": 0,
    "not_evidence_of_absent_demand": "Historical capacity=1 serializes execution; no observed overlap cannot rule out queued demand"
  },
  "estimated_overlap": {
    "same_partition_queued_window_pairs_upper_bound": 10,
    "complete_queued_windows": 13,
    "eligibility_status": "unknown",
    "concurrent_eligible_demand": null,
    "reason": "created_at to finished_at is a loose upper bound; dependencies, admission, model backoff, other workers and missing eligibility constrain real concurrency. Do not report upper bound as actual overlap or hit rate."
  }
}
```

Reuse refers only to observed strict lease hashes. It is not a broadened partition policy or a promise of process sharing. Exported hashes do not expose definitions, grants or identities. Run timing, lease intervals and queued windows have distinct meanings.

## Source-audit residual risks

- file-auth-cache: Locking coordinates file access; does not create a trust boundary or sanitize credential discovery. Source: /Users/aias/.local/share/ctask-agent-clis/node_modules/@earendil-works/pi-coding-agent/dist/core/auth-storage.js:28.
- ambient-auth: An empty env override does not deny ambient fallback; unknown builtins must not be probed for credentials. Source: /Users/aias/.local/share/ctask-agent-clis/node_modules/@earendil-works/pi-ai/dist/auth/context.js:12.
- oauth-refresh: Real OAuth behavior and rotation cross-session races are outside fixture evidence. Source: /Users/aias/.local/share/ctask-agent-clis/node_modules/@earendil-works/pi-ai/dist/auth/resolve.js:47.
- compat-registry: Extensions or legacy consumers can alter global routing; not validated for arbitrary extensions. Source: /Users/aias/.local/share/ctask-agent-clis/node_modules/@earendil-works/pi-ai/dist/compat.js:49.
- agent-default-stream: SDK import itself sets fallback; ungoverned low-level Agents may inherit altered behavior. Source: /Users/aias/.local/share/ctask-agent-clis/node_modules/@earendil-works/pi-agent-core/dist/stream-fn.js:1.
- image-registry: Text HTTP evidence does not qualify images. Source: /Users/aias/.local/share/ctask-agent-clis/node_modules/@earendil-works/pi-ai/dist/images-api-registry.js:1.
- cleanup-registry: Third-party cleanup callbacks execute shared code and may throw AggregateError. Source: /Users/aias/.local/share/ctask-agent-clis/node_modules/@earendil-works/pi-ai/dist/session-resources.js:1.
- websocket-cache: Cache key inspection does not establish endpoint/token partitioning; must separately qualify before any shared-process Codex use. Source: /Users/aias/.local/share/ctask-agent-clis/node_modules/@earendil-works/pi-ai/dist/api/openai-codex-responses.js:657.
- config-command-cache: Identical command text can reuse result across different env/cwd/trust contexts; synchronous commands block peers. Source: /Users/aias/.local/share/ctask-agent-clis/node_modules/@earendil-works/pi-coding-agent/dist/core/resolve-config-value.js:8.
- vertex-adc-cache: False/true memoization may outlive env changes; no cloud-provider qualification. Source: /Users/aias/.local/share/ctask-agent-clis/node_modules/@earendil-works/pi-ai/dist/env-api-keys.js:38.
- env-fallback: Scoped empty strings do not deny global fallback; Bun cached env differs from Node. Source: /Users/aias/.local/share/ctask-agent-clis/node_modules/@earendil-works/pi-ai/dist/utils/provider-env.js:1.
- config-env: Passing env={} is not an isolation boundary. Source: /Users/aias/.local/share/ctask-agent-clis/node_modules/@earendil-works/pi-coding-agent/dist/core/resolve-config-value.js:72.
- cwd-defaults: Changing global cwd affects imports/helpers; do not chdir per session. Source: /Users/aias/.local/share/ctask-agent-clis/node_modules/@earendil-works/pi-coding-agent/dist/core/sdk.js:70.
- loader-discovery: Default CLI loading is separate surface; run from empty cwd with --no-* flags and private agent dir. Source: /Users/aias/.local/share/ctask-agent-clis/node_modules/@earendil-works/pi-coding-agent/dist/core/resource-loader.js:370.
- extension-cache: Arbitrary extensions execute full process privileges; cwd cache churn is not tenant isolation. Source: /Users/aias/.local/share/ctask-agent-clis/node_modules/@earendil-works/pi-coding-agent/dist/core/extensions/loader.js:93.
- reload-global-reset: One idle session can mutate globals while another streams; unresolved production blocker. Source: /Users/aias/.local/share/ctask-agent-clis/node_modules/@earendil-works/pi-coding-agent/dist/core/agent-session.js:3111.
- dispose-boundary: Dispose is synchronous and not OS process death proof; extension shutdown/child cleanup cannot be inferred. Source: /Users/aias/.local/share/ctask-agent-clis/node_modules/@earendil-works/pi-coding-agent/dist/core/agent-session.js:1070.
- event-loop: CPU blocking, OOM and SIGKILL affect all sessions in C. Current independent process-isolation contract remains blocking. Source: /Users/aias/.local/share/ctask-agent-clis/node_modules/@earendil-works/pi-agent-core/dist/agent-loop.js:16.
- file-mutation-queue: File queue is ordering, not trust isolation; no multi-project edit tool qualification. Source: /Users/aias/.local/share/ctask-agent-clis/node_modules/@earendil-works/pi-coding-agent/dist/core/tools/file-mutation-queue.js:3.
- anthropic-thread: Session ID reuse and trust/account boundary require separate testing; prefix hash is not access control. Source: /Users/aias/.local/share/ctask-agent-clis/node_modules/@earendil-works/pi-ai/dist/api/anthropic-messages.js:167.
- anthropic-federation: Full cache-key and concurrent rotation behavior unqualified for multi-tenant use. Source: /Users/aias/.local/share/ctask-agent-clis/node_modules/@earendil-works/pi-ai/dist/api/anthropic-messages.js:401.
- strict-tools-fallback: Provider retries may change tool strictness and add requests; not qualified by OpenAI text fixture. Source: /Users/aias/.local/share/ctask-agent-clis/node_modules/@earendil-works/pi-ai/dist/api/strict-tool-limits.js:21.
- llama-label-cache: No auth dimension in visible key; cache size/tenant behavior unresolved. Source: /Users/aias/.local/share/ctask-agent-clis/node_modules/@earendil-works/pi-ai/dist/api/llama-cpp-classify.js:231.
- global-http: Timeout/proxy/fetch replacement in shared host can affect peers and egress. Source: /Users/aias/.local/share/ctask-agent-clis/node_modules/@earendil-works/pi-coding-agent/dist/core/http-dispatcher.js:85.
- child-census: Production independent stop proof is not satisfied by session.abort or a global census. Source: /Users/aias/.local/share/ctask-agent-clis/node_modules/@earendil-works/pi-coding-agent/dist/utils/shell.js:173.
- theme-stdout: Interactive multi-session stdout/theme behavior is unqualified and can cross sessions. Source: /Users/aias/.local/share/ctask-agent-clis/node_modules/@earendil-works/pi-coding-agent/dist/core/output-guard.js:1.
- codemode-workers: Worker execution/lifecycle/resource use is outside baseline and may add child processes. Source: /Users/aias/.local/share/ctask-agent-clis/node_modules/@earendil-works/pi-coding-agent/dist/extensions/codemode/execute.js:34.
- cli-process-env: Code that imports bootstrap into a shared process mutates peer ambient behavior. Source: /Users/aias/.local/share/ctask-agent-clis/node_modules/@earendil-works/pi-coding-agent/dist/cli/setup.js:5.
- startup-discovery: Offline disables startup discovery, not explicit provider HTTP or all arbitrary extension networking; native egress guard and denied attempts must be reviewed. Source: /Users/aias/.local/share/ctask-agent-clis/node_modules/@earendil-works/pi-coding-agent/dist/utils/version-check.js:37.
- bundle-bootstrap: Minified embedded dependency semantics are not exhaustively qualified; no equivalence claim to a shared SDK host. Source: /Users/aias/.local/share/ctask-agent-clis/node_modules/@earendil-works/pi-coding-agent/dist/bundle/cli-runtime.js:3.

## Limits and interpretation

- P0 fixture experiment only; P1-P6 remain prohibited. No production readiness or deployment authorization.
- Current independent process-isolation contract is retained; C one-process shared fate cannot pass that contract.
- Five vendor coverage is layered: committed adapter tests and scripted ACP peers are not native CLI local-provider tests.
- Unknown strict eligibility is not zero demand; historical capacity1 serializes execution and censors overlap.
- A/B CLI RPC vs C direct SDK and excluded Java/ACP supervision are material harness differences.
- Cold denotes fresh container/process/module cache, not flushed host page cache. Existing Pi image is linux/amd64, possibly emulated on arm64.
- Request bytes/roles/hashes and total counts must be reviewed for comparability; different payloads/envelopes cannot support an apples-to-apples performance win.
- Only valid measured trials contribute to percentiles; failure and insufficient denominators remain visible.
- Only OpenAI-compatible text SSE native transport is probed; arbitrary extensions/OAuth/cloud providers/WebSockets remain unqualified.

## Evidence SHA256

- audit.json: 9eba21549ee88087cd2978c75d9fa5c2fe323a1d418a29c7f67cce09356e2dbf
- native-http.json: 530a95308205cd8d513a6ff73a339178d6bbb1c027912f842fa7cef1f5d51d34
- host-benchmark.json: 486cd8ec61751f698ff4bc11ede5ce1cb6917f8cc4fab24b72772869337de824
- origin-host-receipt.json: 9c0ec626b9e51819a5cc00661767269f1eaecfee567605686080a5329e73f7c1
- partition.json: 4f8706351d21581bbf017b4da5d3478cae856a03a4af59d2e50bebb52fef3503
- native-http-execution.json: b106fa029d6d9e66af9409737d2aacbfaadb25090d254240776cf6e802e408a2
- native-http-trace.json: 2b285239d42e78a5efc21e7323e6e6cb76d3b86c8c5fc8955b4db30d055a525a
- five-cli-matrix.json: 3ca3de92c33a69074deb41d4ba9d64d76e667c04d5b6ac7133fbbb1ebbb0ebdc
- prepared.json: 8e624d8f2c9f4d5ff7064781ff4fc4032c3146207ff62b67bfb1253b62299e41
- partition-input.json: 874a216bbcd6fa3a5fd5a55a62e6299b886b0aa00772b7aabce1cc9fc6ddc014
