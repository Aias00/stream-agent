# Plan B local verification

Plan B remains default off. The candidate uses two independent process groups per container, private per-run state and channels, strict partition admission, generation-fenced durable leases, and authoritative proxy/tool/ACP settlement. Native qualification is Pi 1.5.2 only; other engines remain unsupported. P0 NO_GO_BOTH remains unchanged, and no production activation or performance improvement is claimed.

The initial 95 tracked modifications were archived. Existing google-java-format 1.36.1 AOSP normalized both HEAD and original working bytes in separate archive copies; all 88 unrelated files compared byte-for-byte after normalization and were restored individually. This preserves string values, including formatter string-constant reflow; it does not use whitespace-insensitive diffs. Seven logical tracked files remain, plus the new engine-pool implementation, V128, seven main Java classes and five test classes. The only new qualification change in this cleanup exports actual Flyway history and compares every shipped SQL/Java migration before schema disposal.

All Maven invocations explicitly use `/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home`. Spotless apply/check used the fixed exact 17-class regex and reported 17 files. Architecture checked 497 main Java source files. Fixed `run_check.py` labels supplied all test evidence; raw stdout, stderr, source manifests and JUnit XML remain outside Git.

| Check | Tests | Failures | Errors | Skipped |
|---|---:|---:|---:|---:|
| bridge | 6 | 0 | 0 | 0 |
| pool | 25 | 0 | 0 | 0 |
| backend | 145 | 0 | 0 | 1 |
| sdk-ts | 191 | 0 | 0 | 0 |
| sdk-java | 177 | 0 | 0 | 0 |
| sdk-python | 10 | 0 | 0 | 0 |
| review | 23 | 0 | 0 | 0 |

Python additionally exercises 113 shared conformance subtests. The backend skip is the existing MYSQL_TEST_URL-controlled DeliveryReconciliationTest MySQL case; it is not a database pass. The current backend selection contains the following exact suites:

| Backend suite | Tests | Failures | Errors | Skipped |
|---|---:|---:|---:|---:|
| DeclarativeCapabilityScheduleTest | 23 | 0 | 0 | 0 |
| DeclarativeContextRetentionPolicyTest | 25 | 0 | 0 | 0 |
| DeclarativeOnboardingIntegrationTest | 1 | 0 | 0 | 0 |
| DeliveryReconciliationTest | 12 | 0 | 0 | 1 |
| EngineHostPoolConfigurationTest | 7 | 0 | 0 | 0 |
| EngineHostPoolStoreTest | 15 | 0 | 0 | 0 |
| EngineHostPoolTest | 7 | 0 | 0 | 0 |
| EngineToolPolicyTest | 3 | 0 | 0 | 0 |
| MultiProtocolModelProxyTest | 3 | 0 | 0 | 0 |
| PiProcessEngineTest | 26 | 0 | 0 | 0 |
| PooledAcpEngineTest | 9 | 0 | 0 | 0 |
| AcpBridgeProtocolTest | 3 | 0 | 0 | 0 |
| AcpContainerEngineTest | 5 | 0 | 0 | 0 |
| AcpSettlementVerifierTest | 6 | 0 | 0 | 0 |

The original review suite passed 23 tests; its first formatting check rejected two pre-existing files. Only the four assigned review classes were scoped for formatting (four matched), then the unchanged fixed review label passed. The validated four files were copied byte-for-byte into independent `feat/review-supersession` based on Phase4 and committed. Original bytes are preserved externally. The main workspace remains on its Phase4 branch.

The first TypeScript run lacked installed dependencies. `npm ci --offline --ignore-scripts --no-audit --no-fund` installed the lockfile's three packages; the fixed SDK label then passed. No production dependency was added. Original failed receipts remain archived with the successful reruns.

Original evidence: 2,948 files / 210,743,409 bytes moved from `docs/evidence/` to the external `raw-evidence/` directory, with every original size/hash verified before and after. The complete patch and all original untracked source were saved first. The SHA pointer is `engine-multiprocess-pool-evidence.json`; detailed reconstruction and unchanged historical absolute paths are explained in the external `path-mapping.md`. Historical scripts and links in the source README refer to that original location and are retained as provenance; do not rerun archived scripts.

The earlier workflow `20261120-210540-eaacea0f` remains completed 7/7 for candidate `48402191dc7c021c9b850eeea64e8de03caa77075e90d3ee044727176a834bf9`. Its original overall-completion.json and final-report.md remain unchanged under `/Volumes/data/.build-logs/engine-multiprocess-approved-host-20261120/`. Those native Linux/Pi results belong to that historical candidate. This cleanup does not rewrite them as current-source database evidence.

Current disposable MySQL 8.4 qualification is **origin pending**. The origin-only handoff and fixture are external; neither Docker writes nor production database calls were performed by this worker. The shipped migration set contains 113 SQL and 13 Java migrations spanning V1..V128, with historical gaps V71/V73. Actual local Flyway logs apply 126 migrations to v128. The frozen final verifier requires 128 successful rows; this mismatch is documented in `migration-inventory.json`. Do not manufacture missing migrations or history entries, or change frozen checks to declare success. The origin must audit this discrepancy along with real MySQL results before final acceptance.
