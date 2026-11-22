# Pi 1.5.2 P0 source audit and prepared experiments

The audit/preparation stage is ready for independent host checks. Total P0 is incomplete. No HTTP, Unix socket, Docker or production metadata query was executed by the worker. No production implementation or P1-P6 work was performed.

Exact installed packages: pi-coding-agent, pi-agent-core, pi-ai, all **1.5.2**. Installed package metadata hashes match the read-only preflight records and versions match integrations/pi/package-lock.json. Audit fixes SHA256 for 1047 JS/declaration/package files, including bundled CLI chunks; 48 semantic findings cover required categories. Every finding in audit.json has absolute installed file, line, anchor, SHA256, scope, classification, practical control and residual risk.

The installed modular SDK and bundled CLI have separate module identities. Generated immutable catalogs, minified embedded dependencies and third-party packages are not declared isolated merely because their files were hashed. Source scans are discovery aids; absence of a lexical hit is not proof of absence of mutable state. Unqualified feature/provider paths remain explicit limits.

## Findings that affect shared-process eligibility

| Finding | Scope | Source | Control | Residual risk |
|---|---|---|---|---|
| runtime-state | per-ModelRuntime | pi-coding-agent/dist/core/model-runtime.js:47 | One distinct runtime and store per strict partition; never share mutable runtime between tenants. | Sharing an instance intentionally shares provider and credential changes; SDK is not an authorization boundary. |
| file-auth-cache | process_module | pi-coding-agent/dist/core/auth-storage.js:28 | No persistent auth backend in SDK probes; empty private CLI auth file per lane. | Locking coordinates file access; does not create a trust boundary or sanitize credential discovery. |
| ambient-auth | process_environment | pi-ai/dist/auth/context.js:12 | Clean allowlisted child environment BEFORE SDK imports; synthetic keys and no refresh/discovery. | An empty env override does not deny ambient fallback; unknown builtins must not be probed for credentials. |
| compat-registry | process_module | pi-ai/dist/compat.js:49 | Native ModelRuntime route; forbid compat provider mutation/reload while sessions overlap. | Extensions or legacy consumers can alter global routing; not validated for arbitrary extensions. |
| websocket-cache | process_module | pi-ai/dist/api/openai-codex-responses.js:657 | P0 uses openai-completions HTTP/SSE, unique session IDs; no claim to qualify Codex WebSocket transport. | Cache key inspection does not establish endpoint/token partitioning; must separately qualify before any shared-process Codex use. |
| config-command-cache | process_module | pi-coding-agent/dist/core/resolve-config-value.js:8 | Only literal synthetic keys/headers; prohibit !command configs. | Identical command text can reuse result across different env/cwd/trust contexts; synchronous commands block peers. |
| reload-global-reset | process_module | pi-coding-agent/dist/core/agent-session.js:3111 | Do not reload live shared sessions; no hot extension lifecycle in P0. | One idle session can mutate globals while another streams; unresolved production blocker. |
| dispose-boundary | per-session with global callbacks | pi-coding-agent/dist/core/agent-session.js:1070 | Await abort before dispose, settle credentials, finite child timeout and owned process cleanup. | Dispose is synchronous and not OS process death proof; extension shutdown/child cleanup cannot be inferred. |
| provider-retry | per-request | pi-ai/dist/utils/provider-retry.js:77 | Fixture provider maxRetries=0 baseline, explicit=1 test; timeout/retry-delay caps. | Other transports and retrying upstream layers may add requests; count actual HTTP receipts. |
| session-retry | per-session | pi-coding-agent/dist/core/agent-session.js:3197 | Settings retry enabled=false plus provider.maxRetries=0 for benchmark; explicit bounded failure test. | Prompt success/settlement is not proof there was only one request; raw request counts required. |
| compaction | per-session | pi-coding-agent/dist/core/agent-session.js:2487 | Disable compaction for baseline; deliberate bounded enable/overflow probe separately. | Extra requests may target compaction override model and summary route; bounded HTTP observations remain necessary. |
| warming | per-CacheWarmer | pi-coding-agent/dist/core/cache-warmer.js:144 | Set global in-memory cacheWarming=off; compare counter before/after idle window. | Short tests cannot measure long TTL behavior; off is required practical control, not proof warming is isolated. |
| anthropic-thread | process_module | pi-ai/dist/api/anthropic-messages.js:167 | Unique session IDs; HTTP fixture does not enable Anthropic thread transport. | Session ID reuse and trust/account boundary require separate testing; prefix hash is not access control. |
| global-http | process_runtime | pi-coding-agent/dist/core/http-dispatcher.js:85 | Do not configure dispatcher/proxy per SDK session; clean launch environment; CLI in distinct processes. | Timeout/proxy/fetch replacement in shared host can affect peers and egress. |
| bundle-bootstrap | process_runtime | pi-coding-agent/dist/bundle/cli-runtime.js:3 | Only invoke bundled CLI in independent fixture process groups, never import into C SDK process. | Minified embedded dependency semantics are not exhaustively qualified; no equivalence claim to a shared SDK host. |

ModelRuntime/Models/credential wrappers own instance maps, but that does not eliminate process globals in compatibility registries, credential-command caches, extension loading, transport caches, HTTP dispatchers, child-process tracking or the JS event loop. The fixture controls are experiment controls only. They have not been applied to production, and they do not resolve arbitrary-extension or cross-trust-domain safety. C retains shared OOM/SIGKILL/event-loop fate and cannot weaken the existing independent process-isolation contract.

## Actual local validation

Eight socket-free SDK/unit checks passed; connect/listen/dgram tripwires observed 0 socket attempts. Safety/arithmetic/privacy/fixture/syntax checks and synthetic control dry runs passed (actual denominators are in the JSON receipts). Raw execution commands, clean-environment description, return code and script hashes are in results/socket-free-execution.json and results/unit-checks.json. Retry helper units use a synthetic throwing callback, not a model-stream substitute, and are not native HTTP evidence.

The native runner uses real createAgentSession and ModelRuntime.streamSimple with two separately configured loopback fake providers, distinct models/synthetic bearer tokens and fragmented uploads/SSE. Required cases include true overlap, routing/auth, independent abort, same-session guard, isolation and real retry/compaction request bounds. All six remain pending at origin. There is deliberately no native-http.json or native-http-execution.json claiming completion before execution.

A/B/C scripts are reviewed fixtures, not a production session host. A uses one actual Pi CLI, B two independent CLI process groups, C one SDK process with two sessions. The same immutable existing image, fixture work, limits, per-task transcript reset and local HTTP stub shape are used, with material CLI/SDK differences recorded. Cold/warm definitions, excluded calibration, actual cgroup peak, per-process RSS, raw timestamps, failure states and sample denominators remain visible. A23 noise runs inside its assigned task process. Independent process-group census, kill/peer-survival and shared-fate observations are origin-owned.

The preflight pool image is **amd64** despite the general Linux ARM64 wording. The runner preserves its exact image ID and platform and reports emulation limits. No image switch or install is allowed. B/C failures at 512MiB remain failed resource strata. No fabricated percentile or performance recommendation is produced now.

## Compatibility and demand

five-cli-matrix.json records committed adapter/protocol sources and scripted ACP mock-peer sources separately from native execution. Pi/Codex/Claude have existing host entries; all native local-provider tests were pending when inventoried. Gemini/OpenCode were absent at the enumerated locations. Source/mock coverage is not native five-CLI compatibility. Image/auth/cleanup gaps remain named gates.

partition.py only renders read-only bounded SQL and aggregates sanitized origin exports. It never connects to a DB. Existing lease strict hashes and timing metadata are preserved; mutable definitions, grants, scopes, business content and credentials are not exported. Same-partition repetition is observed lease frequency, not a cache hit rate. Run/lease overlap, queued-window upper bounds and unknown eligibility remain separate. A capacity1 historical pool can hide demand; zero execution overlap cannot prove no queued eligible demand.

## Origin handoff

Run commands, exact resource envelope, ownership/cleanup rules, input schemas and interpretation limits are in experiments/pi-concurrency-p0/HANDOFF.md and results/host-actions.json. The scheduler independently runs host_runner.py --validate and frozen verify_gate.py prepared outside the worker sandbox; this worker does not claim that acceptance passed. After origin HTTP/benchmark/metadata review, decision.py binds all five actual report hashes and produces B/C/NO_GO_BOTH plus a written measured table. Unknown or failed gates can legitimately yield NO_GO_BOTH. Every decision sets p1_to_p6_authorized=false.

Original four review files, original draft, original .codex, frozen checks/contract/preflight, vendor/packages, global configuration, runner/controller and production sources were not modified. The frozen host guard remains responsible for independently checking original preservation. The copied draft hash is 43a7fc1a03bebf9fecf780b6307a0cb1d6d504d165e28bbe0db72fb4434ad1e7.
