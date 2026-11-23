# Deployed role assembly alignment

Base: `679482ea5a27cfb1fb14bd449e5e3c5f9967ff72`; isolated branch `fix/deployed-role-assembly-alignment`. Source-only candidate; not deployed, main not merged, push not done. Worker does not commit: origin reviews and creates the authorized local commit.

## Audit before repair

All **9 physical Java overrides (8 canonical paths)** were read and compared to BASE with whitespace-insensitive diffs and Git history before edits. Raw baseline SHA-256, complete history and differences are in `R/override-audit.json` and `R/audit-history-and-code-diffs.txt`, where R is `/Volumes/data/.build-logs/deployed-role-assembly-alignment-679482e-20261122`. Historical purpose was exact reconstruction of 2026-11-19 deployed bytecode, not authority to delete active role behavior. Provenance: `16169ea` (engines/telemetry), `8aeba47` (platform/auth/common), `513825d` (qualified reconstruction); see [original build recipe](deployed-source-build.md). Shared-memory source-baseline-convergence note corroborates this historical purpose; current code and Stage 1 evidence are authoritative.

The read-only predecessor `stream-agent-rollout-679482e-20261122/stage1-review.txt` reports the missing `withToolPolicy` and two Byte Buddy lock mismatches; its receipts are historical evidence only. No previous evidence or cache is mutated.

## Six role-specific files

| Baseline path under src/roles | Disposition | Historical purpose / real difference | Current feature impact / compatibility evidence |
| --- | --- | --- | --- |
| `java/java/org/streamagent/domain/security/UnifiedBrowserSecurity.java` | retain-align | 8aeba47 preserved gateway trusted-http-origins behind a loopback peer. Extra configured HTTP authority allowance and old gateway policy descriptor. | Retain gateway HTTP ingress allowance with canonical LoginOriginPolicy; runtime keeps strict transport. Assembled role security probes plus UnifiedRoleLoginHttpTest and LocalLoginOriginsTest. |
| `java/java/org/streamagent/worker/engine/EngineContainerLifecycle.java` | retire | 16169ea preserved gateway cleanup evidence snapshot shape. Only terminalCaptureAtCleanup and terminalMissingReason absent; identity and owner checks are already identical. | Retain canonical snapshot reporting and all journal/daemon/container ownership fences; no weakening. PiDiagnosticPersistenceTest and EngineContainer failure/recovery tests against assembled classes. |
| `java/java/org/streamagent/worker/engine/PiProcessEngine.java` | retire | 16169ea reconstructed gateway pi-rpc-only deployed engine bytecode. Lacks ACP selection, protocolName and withToolPolicy; tools forced resource-only. | Canonical engine restores Phase 1-4 engine/tool policy and ACP support; no historical stale engine selected. Both assembled engine source hashes, ACP dependency guard and PiProcessEngine/transport/RPC/configuration suites. |
| `runtime/java/org/streamagent/domain/security/UnifiedBrowserSecurity.java` | retire | 8aeba47 preserved runtime browser authentication descriptor. Only LocalLoginOrigins versus shared LoginOriginPolicy constructor and field type. | Canonical shared policy has identical allows behavior; runtime strict transport stays unchanged. Assembled runtime security probe and UnifiedRoleLoginHttpTest. |
| `runtime/java/org/streamagent/gateway/api/ApiTransport.java` | retire | 16169ea preserved runtime gateway-disabled transport class. Omits canonical loopback trusted HTTP allowance for /api/admin/console/ only. | Class is EnabledRole gateway: inactive in runtime; canonical preserves active gateway launch contract. Assembled role annotation/transport probes including rejected non-console and non-loopback HTTP. |
| `runtime/java/org/streamagent/worker/engine/PiProtocolDiagnostics.java` | align-canonical-retire-overlay | 16169ea preserved runtime diagnostic failure categories and cleanup race protection. 58 extra lines: allowlisted throwable categories/parser offsets, cleanup nonterminal, persistence retry. | Preserve and align these bounded diagnostic semantics into canonical diagnostics; wire raw failures before exception mapping. No raw messages/snippets persisted. Assembled diagnostic probes for JSON/UTF8/cancellation, cleanup race and retry; Pi diagnostic and process regressions. |

## Three common files

| Baseline path under src/roles | Disposition | Historical purpose / real difference | Current feature impact / compatibility evidence |
| --- | --- | --- | --- |
| `common/java/org/streamagent/domain/access/TaskExecutionReport.java` | retire | 8aeba47 preserved deployed read-projection call descriptor. One-line worker PiObservationStore.readOwned instead of infrastructure PiObservationQueries.readOwned. | Use canonical infrastructure projection; compatibility entry point still delegates unchanged. ApiTaskExecutionReportTest and PiObservationQueriesTest on both assembled roles. |
| `common/java/org/streamagent/gateway/security/LocalLoginOrigins.java` | retire | 8aeba47 preserved gateway bean before shared-policy package repair. Inline allows delegates PageLoginOrigins.http; canonical inherits exactly that implementation. | Use canonical bean and infrastructure policy; no origin allowlist behavior change. LocalLoginOriginsTest plus assembled role authentication probes. |
| `common/java/org/streamagent/worker/engine/PiObservationStore.java` | retire | 16169ea preserved deployed inline observation read projection. Inline readOwned duplicates extracted infrastructure projection; writer logic identical. | Canonical delegation removes worker dependency from domain without changing tenant/run/session/epoch filters or bounds. PiObservationQueriesTest and ApiTaskExecutionReportTest on assembled roles. |

## Frozen override source hashes

These hash the exact `git show BASE:path` bytes, including files now retired.

| Baseline path | SHA-256 |
| --- | --- |
| `src/roles/common/java/org/streamagent/domain/access/TaskExecutionReport.java` | `6279db346a15f76717e2b6d3e346e6c78c58ef4abe6fa303b3fcb1506d348bad` |
| `src/roles/common/java/org/streamagent/gateway/security/LocalLoginOrigins.java` | `0560d0cbb0ed8b4a7534541c8dec6076a9250748d982df81a295a953b332e740` |
| `src/roles/common/java/org/streamagent/worker/engine/PiObservationStore.java` | `1f9842fec22e66e12a6775f3f2f43e5e899404209b62a90a59c383314d852629` |
| `src/roles/java/java/org/streamagent/domain/security/UnifiedBrowserSecurity.java` | `e6b4255ed9b42b131d1541aa93903db1f16aba1155d7231e945a6422004af7f1` |
| `src/roles/java/java/org/streamagent/worker/engine/EngineContainerLifecycle.java` | `c1b0398c05e383f5f396a894c55a6e1f9129f24fd303f15e6e6439b0a101b90f` |
| `src/roles/java/java/org/streamagent/worker/engine/PiProcessEngine.java` | `347fc3ed195a04b753cf0f5faa1a6d4c35b8f0cea37914dad3388f40920929eb` |
| `src/roles/runtime/java/org/streamagent/domain/security/UnifiedBrowserSecurity.java` | `bd253f20899e3dc916b20f54a4b6ab1e577027f3bb8a42c414a908a80bf6f4fa` |
| `src/roles/runtime/java/org/streamagent/gateway/api/ApiTransport.java` | `c82175f2e1d7214ef97c78c4f7efd5d9482679bf7b8a577d91a9c09413952919` |
| `src/roles/runtime/java/org/streamagent/worker/engine/PiProtocolDiagnostics.java` | `ff737effd303ba0ec1b6f6c11af185441600c2dbeb308aca5dee0dcdd7d87abd` |

## Integration constraints

Phase 1-4 features from `25c2f90`, `036bd33`, `b6ab5db`, and `2b7cded` retain canonical engine admission/recovery, read-only tools and delivery reconciliation, generic ACP bridge/settlement, platform onboarding and virtual resource provider boundaries. Removing the java PiAcpProtocol exclusion is required by the current engine. Both PiObservationQueries and LoginOriginPolicy must be compiled in both roles; their old exclusions only served bytecode reconstruction.

Plan B (`9327c47`) remains default off. Existing Pi images, launch parameters, pool configuration and vendor CLI policies are unchanged. ReviewSupersession (`c10b354`) and reconciled changes (`bc8cc1d`, `42a9900`, `f0dd5c1`, documented in reconcile-deployed-review-fixes.md) stay canonical: no overlay targets review classes. Tests cover supersession, bounded context and source cleanup. Local fake/mock/H2 fixtures provide evidence; there is no production, MySQL service, real vendor CLI or Linux container qualification in this task.

Runtime diagnostic additions are active behavior, not obsolete reconstruction noise. Preserve their allowlisted categories and numeric JSON locations, cleanup-versus-terminal separation and retry after rejected persistence. Canonical engine previously never called the runtime-only failure method; integration must capture the original exception before mapping it to PROTOCOL/OOM. Terminal capture remains bounded/non-authoritative; no error message, parser snippet or arbitrary class name is persisted. The new failure calls only populate diagnostic metadata before the existing exception mapping; they do not change engine protocol selection, task outcomes or physical cleanup authority. Cleanup-only observations still go to the lifecycle record; absent terminal evidence remains explicitly unknown rather than being replaced with a cleanup outcome.

## Validation

All commands ran locally and offline; every Maven invocation used `-o` and explicit `JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home`. Maven and npm caches were cloned using `cp -cR` from the predecessor into R; only the clones were used. npm logs are in R/npm-logs. No old product class, deployed JAR or sibling target directory was a compilation input. Build output is confined to this worktree's target/. All hash comparisons and the original strict dependency equality assertions remain active.

### Dual-role full-source builds

Both commands used `python3.12 scripts/build-deployed-roles.py --role ROLE --output "$PWD/target/aligned-679482e/ROLE" --maven-cache R/maven-cache --jdk21 /opt/homebrew/opt/openjdk@21 --jdk25 /opt/homebrew/opt/openjdk@25`. The exact argv, explicit Java home, timestamps, exit and log hashes are recorded in R/role-build-ROLE-command.json. Both returned **0** and generated complete build-receipt.json files.

| Role | Receipt (absolute) | Receipt SHA-256 | JAR SHA-256 | Inputs bound | Product classes |
| --- | --- | --- | --- | ---: | ---: |
| java | `/Volumes/data/.stream-agent-runtime/worktrees/deployed-role-assembly-alignment/target/aligned-679482e/java/build-receipt.json` | `6b9f53c5ce52433e79db9f1273d76986c71c53d73263de0ae9f17f493bdb6cf2` | `0acf022a696366eb10910da4f81bf486ca6dc4eb4cc0d80ddef1ef3a553bf303` | 917 | 1228 |
| runtime | `/Volumes/data/.stream-agent-runtime/worktrees/deployed-role-assembly-alignment/target/aligned-679482e/runtime/build-receipt.json` | `e04f3e5e2241ea2a4d1f99f39574b71ebc99f91a98140446ba729890c64925de` | `16d9b7ee69bdeca079e1367c5501c6355e4735a7fbf3bcd4606faa0927a196f6` | 916 | 1228 |

- java JAR: `/Volumes/data/.stream-agent-runtime/worktrees/deployed-role-assembly-alignment/target/aligned-679482e/java/build/stream-agent-0.1.0-SNAPSHOT.jar`.
- java legacy receipt: `/Volumes/data/.stream-agent-runtime/worktrees/deployed-role-assembly-alignment/target/aligned-679482e/java/legacy-frontend/receipt.json`, SHA-256 `cfac8c62fabdfa268ed561334e2c6422474e2cda397f6c35202857e834a4bcb9`; **46** reconstructed resources, **0** unresolved.

- runtime JAR: `/Volumes/data/.stream-agent-runtime/worktrees/deployed-role-assembly-alignment/target/aligned-679482e/runtime/build/stream-agent-0.1.0-SNAPSHOT.jar`.
- runtime legacy receipt: `/Volumes/data/.stream-agent-runtime/worktrees/deployed-role-assembly-alignment/target/aligned-679482e/runtime/legacy-frontend/receipt.json`, SHA-256 `227683a64475a738c0ab612c89bcd9e89b00ed3e4aa59f6a3574c3e5d127b3af`; **46** reconstructed resources, **0** unresolved.

Every receipt binds all copied source/resource inputs, POM/manifests/scripts, resolved dependency JARs, toolchain compiler hashes and all build command logs. `R/assembled-artifact-evidence.json` binds every packaged product class and nested library. Each tested role class directory matches every corresponding JAR class byte, and each assembled JUnit XML confirms the role classes are on the actual test classpath without canonical regression classes shadowing them. Only freshly compiled test classes were copied from the canonical test build into each role's test directory; no product classes were copied.

### Dependency lock repair

The POM remains **1.18.11**. Only the two compile/test-support Byte Buddy entries changed from 1.15.11 to actual offline-resolved 1.18.11 JAR hashes:

| Dependency | SHA-256 |
| --- | --- |
| `net/bytebuddy/byte-buddy-agent/1.18.11/byte-buddy-agent-1.18.11.jar` | `780b3601c34150ab9fb822673c472f7229c1041e8e2a12facf6a5de9ba7a2d64` |
| `net/bytebuddy/byte-buddy/1.18.11/byte-buddy-1.18.11.jar` | `e32f454c2c1f4aca982f9ec764ed892d9a6eee7e8a77f435cbdd180f6ffdb821` |

All other **263** compile/test-support hashes are unchanged. The **186 packaged_runtime_libraries lock entries are unchanged**, and the uncompressed nested JAR bytes in **both** built artifacts hash exactly to all 186 BASE entries, with no additions or removals. This is a byte-for-byte runtime library identity claim, not a whole application JAR equivalence claim. Evidence: R/lock-audit.json, both complete build receipts and R/assembled-artifact-evidence.json. Library assertions were not relaxed.

### Regression and package results

| Execution | Suites | Tests | Failures | Errors | Skipped |
| --- | ---: | ---: | ---: | ---: | ---: |
| canonical | 41 | 413 | 0 | 0 | 1 |
| java | 41 | 413 | 0 | 0 | 1 |
| runtime | 41 | 413 | 0 | 0 | 1 |

The same 41 suites ran in all three executions: all 27 predecessor selections plus UnifiedRoleLoginHttpTest, LocalLoginOriginsTest, ApiTaskExecutionReportTest, and affected tool policy, ACP protocol/settlement, pool, cleanup identity, transport and diagnostics suites. R/selected-regressions.json lists exact names. R/validation-receipt.json binds canonical XML plus every assembled XML and command. Raw logs are R/pi-review-regressions.log and R/assembled-{java,runtime}-regressions.log; XML copies are R/{canonical,java,runtime}-surefire/.

The sole distinct skipped method, repeated once per execution, is `DeliveryReconciliationTest.mysql84MigrationLockOrderAndSelfHealEndToEnd`: `MYSQL_TEST_URL` is absent in the H2-only execution environment. This is an honest MySQL-specific limit, not MySQL qualification. No failing test was filtered, disabled or relabeled. Fake shell/CLI doubles, in-process H2, loopback HTTP and local temporary Git fixtures were used. No real Docker or vendor CLI was invoked. Darwin source-cleanup tests do not requalify Linux native behavior; prior Linux receipts are not reused as current proof.

New regression evidence includes:

- `scripts/test-deployed-role-assembly.py`: 3 passing source-selection tests, including both roles, stale-engine/missing-dependency rejection and the single audited gateway security delta. The builder enforces canonical engine/ACP/shared-policy source hashes on every build.
- `DeployedRoleSecurityCompatibilityTest`: trusted gateway HTTP requires exact authority and a real loopback peer; runtime remains strict. Non-console business HTTP is rejected; gateway transport is absent from runtime, runtime-worker and worker Spring contexts.
- `DeployedDiagnosticsCompatibilityTest` and the strengthened `PiProcessEngineTest`: original JSON failures reach diagnostics before mapping, only allowlisted categories/numeric positions persist, invalid UTF-8 is classified, cleanup does not freeze terminal evidence, rejected persistence can retry, duplicate terminals cannot overwrite evidence, and payloads remain private. These tests pass on both actual assembled class sets.
- `R/common-equivalence.json`: the retired observation readOwned body is whitespace-insensitively identical to the canonical infrastructure projection, and TaskExecutionReport differs only in the projection owner. API/report/origin tests pass on both roles.

Backend package check: **498 Java source files, 0 violations**, R/backend-packages.log. Both source assemblies use these checked canonical files plus the guarded gateway adapter, whose only extra behavior is transport policy and whose dependency remains infrastructure-facing.

Scoped Spotless: **6 files clean, 0 changes needed, 0 skipped by cache**. The final check cleared only this worktree's generated target/spotless-index first; the regex exactly enumerates all six nondeleted changed/added Java paths. POM formatting scope now includes src/roles/**/*.java. Apply was filtered to the same explicit list; no unfiltered apply ran. Exact scope: R/changed-java-scope.json; check log: R/scoped-spotless.log.

### Final source and evidence hashes

| Current changed/added Java source | SHA-256 |
| --- | --- |
| `src/main/java/org/streamagent/worker/engine/PiProcessEngine.java` | `759a58edaedae14576b5ff90e8f0cc9fce42ebd3d992641032808cf5ed4df903` |
| `src/main/java/org/streamagent/worker/engine/PiProtocolDiagnostics.java` | `dd3ad37a7b65df3d411d899287290e01e5e8ff2505c8ca574e7868936abfd619` |
| `src/roles/java/java/org/streamagent/domain/security/UnifiedBrowserSecurity.java` | `3083e55de54a58d869621f735ae9e5b7988d5a112bbb82a838db3d0f79f3702f` |
| `src/test/java/org/streamagent/PiProcessEngineTest.java` | `bcf6ff97bbdd52a54a45a38bdafc57e33b9ec7e7bb5671b9722165ece5e99649` |
| `src/test/java/org/streamagent/DeployedRoleSecurityCompatibilityTest.java` | `15a69a8ea6c807050886ea2c9f5733661ed7732587699ca2c44a18c53e038d91` |
| `src/test/java/org/streamagent/worker/engine/DeployedDiagnosticsCompatibilityTest.java` | `68b68cbe41b811a1d068022280dfba09ffe31259b05b55671c2fc37b70dcaf0a` |

Other versioned assembly inputs:

| Input | SHA-256 |
| --- | --- |
| `pom.xml` | `291a4c22bbe9e9c71684a61cb04f3bcfc6e27d7f1a7515f1ac42b3d04c9a4793` |
| `build/deployed-roles.json` | `659d8c4665214a0ae5ce4b353c95745d561bd96bdea73b14d5dd9720bfdf1d3c` |
| `build/deployed-dependencies.lock.json` | `533ce11a8f289117d8bcd12ee903680c341c83b2dd86984759d34645c3434d78` |
| `scripts/build-deployed-roles.py` | `ec997422045f7bf831bad14033318605635f4facbdc676bd28bed07baf652ef7` |
| `scripts/build-legacy-frontend-resources.py` | `8c19cfd289c7ce3100e9f3b145b32f766fafb2e6a5061e1235508234062ce4fd` |
| `scripts/test-deployed-role-assembly.py` | `e57598583fc77558b59873785732c67f2dd40a1c73446358bd4ce44f3e15f51d` |
| `build/legacy-frontend-sources.json` | `4e7c3eb29fbd393b151567ae71654932d8174a9faa65b355b88841a6ba206649` |

After all builds and test executions, every receipt input and dependency hash was checked again against current bytes; no drift. Test inputs/class bytes were also checked around each assembled execution (R/java-tested-inputs.json, R/runtime-tested-inputs.json). R/input-drift-check.json and R/validation-receipt.json record the result. The final audit document is not a product build input, so filling in these verified results does not invalidate either build.

### Local review and commit boundary

The frozen `python3.12 R/verify.py ready` check passed with exit 0: 9 overrides, 186 runtime libraries, 413 canonical tests, 1 MySQL-only skip. The original command/log binding remains in R/frozen-ready-command.json. The origin independently reviewed the source-only diff and artifact evidence. **Not deployed; main not merged; push not done.** No branch other than fix/deployed-role-assembly-alignment was changed. No Docker/Colima/container or existing-service operation, production database/config/mount/image change, Pi image/parameter change, real vendor CLI, tag, merge or push operation occurred. The origin records the final local Git commit in R/origin-commit-receipt.json after committing this reviewed diff, then runs the existing host checks and stops for user review. This does not authorize a merge or another rollout Stage 1.

### Origin review follow-through

The retired override directories also exposed a consumer in `scripts/review-source/ops/verify_candidate.py` that assumed both optional override keys always existed. Its source-map construction now accepts the audited current manifests and the historical common-then-role form. The complete source-map equality, excluded-source rejection, receipt/log binding, packaged-class checks and library assertions remain intact. No historical origin/deployment gate was changed.

The source-selection regression now has **5 passing tests**, including current manifests, tampered source hashes, historical override precedence and rejection of an unknown excluded source. All **38 offline operations tests** also pass. Logs: R/origin-assembly-selection-tests.log and R/origin-operations-tests.log. The earlier 3-test selection receipt remains available as execution history.

The origin independently rehashed all **1228 product classes per role** against their JAR entries after assembled testing, and checked each XML's JDK 21 property (R/origin-independent-artifact-review.json). Both assembled executions had 413 tests, zero failures/errors and the same one conditional MySQL skip. Only Python verification and documentation changed during this follow-through; no product source, Java test, build recipe input or built artifact changed, so these product test results and both build receipts remain bound to the final product inputs.
