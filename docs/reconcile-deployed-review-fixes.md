# Deployed Review/Ops fixes reconciled onto current main

Prepared in `/Volumes/data/.stream-agent-runtime/worktrees/reconcile-deployed-review-fixes` on `fix/reconcile-deployed-review-fixes`, based on `c10b354c397616b9340a89f6f270bdb6f0af3c48`. Origin independently reviewed the selective diff, conflict resolutions, all 66 path dispositions, byte-identical archived inputs and current-source test receipts. The implementation is committed locally in the three commits below. The report commit containing this document and final overall acceptance are recorded externally; no push, main merge or deployment is authorized.

## Scope and provenance

The frozen role split is `/Volumes/data/.build-logs/reconcile-deployed-review-fixes-20261121/role-split-contract.json`. Only the assigned worktree and external reconciliation build logs were written. Main and origin/main remain `c10b354c397616b9340a89f6f270bdb6f0af3c48`. No push, merge, deployment, Docker/VM/container/service operation, live database/credential/provider/model access, acpx change, scheduler change, subagent or other-worktree edit occurred. H2, scratch Git/files, local engine fixtures and bounded owned processes are test fixtures.

Every commit was read with `git show`; every original `git diff-tree -r` path is listed below. Original patches and changed-file blobs are byte-identical in Git and `/Volumes/data/.build-logs/reconcile-deployed-review-fixes-20261121/source-archive/<full-sha>/<original-path>`. `source-archive/manifest.json` records SHA-256, Git blob ID and size; SHA-256 `5f38f84c0b4fc108edc4f4be1d442feb0046e5ddcf840b7315d4a1d99c6acb30`. `/Volumes/data/.build-logs/reconcile-deployed-review-fixes-20261121/audit.json` has the exact required `commits: {fullsha: [path dispositions]}` schema and all 66 path occurrences (54 distinct original paths). Archive contents are not delivery inputs or acceptance receipts.

| Original commit | Original diff | Ported paths | Superseded drivers | Evidence-only paths |
| --- | --- | ---: | ---: | ---: |
| `3b0917c29868fe2f734b276f519f789bd147ff91` | 53 files changed, 21145 insertions(+), 403 deletions(-) | 34 | 2 | 17 |
| `9ed9ab3b9018a4940ba5c12adfd6a109eb7386e7` | 3 files changed, 35 insertions(+), 5 deletions(-) | 2 | 0 | 1 |
| `414383efc65bb92fca3f182ff0c9824bf436b415` | 10 files changed, 162 insertions(+), 27 deletions(-) | 8 | 0 | 2 |

Porting used worktree-only `git apply` for clean paths and `git merge-file -p` plus manual edits for overlaps. The worker performed no cherry-pick, index update, commit or ref update; origin later created only the explicitly listed local commits. The 21,145-line historical evidence addition was not imported. Reusable Ops code and all 37 final-source Ops tests were relocated, with one new relocation regression. Historical manifests/receipts/plans/assembly drivers remain external.

## Conflicts and integration decisions

- `ResourceSnapshots.java`: two textual conflict blocks. Retained main's injected `SnapshotVirtualDiffProvider` dispatch and post-read scope/binding checks; did not restore the old direct ReviewDiscussion/SQL dependency. Added deployed conservative serialized-byte clipping, including supplementary-character JSON escaping, without dropping the generic resource provider path. Phase 4's SPI implementation remains unchanged.
- `ReviewBusiness.java`: three textual conflict blocks. Kept main's pre-claim and claimed-transaction `ReviewSupersession` hooks; selected deployed `handle` instead of `record` for recognized evidence failures and shared `requestText` for exact admission/execution serialization. Eligible old automatic unstarted heads become `SUPERSEDED` under main's guards; skip-only behavior remains a nonmutating fallback outside that retirement path. Accepted/imported/UNKNOWN work and delivery uncertainty still require their existing handling.
- `ReviewRecovery.java`: patch applied cleanly, but policy overlap was independently audited. Kept main's `RecoveryDecisions` platform eligibility, engine failure classification and recommended successor ceiling. Added deterministic context-failure replay rejection, including the exact structural cause retained by older workers; never rewrites old Task/Run/recovery evidence.
- `ContextResources.java`: admission reads reuse freeze/resource scope and hash/character/byte checks. Main's retained-context paging/search and reference-owner features remain. `ContextService`, `ContextBudget` and `SessionSecurity` now measure the same identity, frozen prompt/protocol/query and fully escaped attachment wrapper; the global/agent minimum is unchanged. Frozen evidence is immutable; oversized discussions/files become hash-bound tool pages with mandatory coverage, and irreducible content is held before dispatch.
- Preparation isolation applies only to recognized pre-dispatch faults. DB/transaction/auth/security/lease/cancellation/interruption/unexpected failures still fail the tick. Immutable execution/recovery rows are not replaced by a preparation retry record. Selection and publication remain bounded; scoped `PUBLICATION_CHECK` timestamps rotate old DONE results without bypassing publisher idempotency, uncertainty, ACL, current-head or CI checks.
- Source cleanup retains CREATE_NEW quarantine, JVM/OS lock fencing, retained locks on uncertainty, no uncertain shallow-lock rotation, bounded output/deadlines, process-group identity reserved by the owned unreaped leader, subreaper cleanup and active-sentinel identity verification. JAR/wrapper/native helper are one private protocol; no runtime activation is part of this task.

The first Java run exposed three integration expectations in the imported pipeline test: old automatic events were expected to remain PENDING under the deployed skip-only implementation. The test now asserts main's SUPERSEDED/NEWER_EVIDENCE state, exactly one retirement audit, and unchanged other columns/history. H2 exposes uppercase keys, so exclusions normalize key case; no runtime workaround or case removal was made. The final pass also adds a mixed-path regression covering actual supersession plus large Unicode evidence, injected virtual paging, byte clipping, denied scope/unbound resource and exact execution budget in one fixture.

## Relocated Ops code

`HERE` identifies `scripts/review-source/ops` source/templates; `ROOT` is discovered by repository pom/src markers rather than historical evidence depth. `DATA` defaults to ignored `target/review-source-ops` and may be explicitly set with `REVIEW_OPS_EVIDENCE_DIR`; frozen proof inputs live at `DATA/frozen`, receipts/manifests at DATA and origin primitives at `DATA/origin-primitives.py`. Nothing defaults to old docs/evidence or .codex task artifacts. Original historical origin/branch gates and strict proof predicates remain; these live-entrypoint schemas are retained for code reuse, not requalified as a current deployment workflow. Only offline unittest was invoked, never an imported live main, historical validator, candidate builder or origin operation.

The 9ed9ab3 implementation (`copy_mounted_artifact`) actually survives in relocated `origin_ops.py`: exclusive target creation, existing helper image, read-only volumes, no network/pull and bounded timeout. Its test mocks subprocess execution and checks exact flags and bytes. The 414383e implementation survives across `host_namespace.py`, cache runner/guard, origin capture/drift checks, mountpoint, rollback and actual-proof predicates: exact root-owned alias/physical target, trusted ancestors, no descendant symlinks, physical device/inode bindings and proof propagation. Its scratch-filesystem adversarial cases and original tests are retained.

## Verification

The unchanged fixed runner was used for both commands:

```text
/Users/aias/.local/bin/python3.12 /Volumes/data/.build-logs/reconcile-deployed-review-fixes-20261121/checks.py format
/Users/aias/.local/bin/python3.12 /Volumes/data/.build-logs/reconcile-deployed-review-fixes-20261121/checks.py tests
```

Format receipt: `/Volumes/data/.build-logs/reconcile-deployed-review-fixes-20261121/format-1795330144639189000/result.json` (SHA-256 `5b9c66f427e522de44430ca934b32030ff33c60fac8cef01e009a1fec617e82f`). Test receipt: `/Volumes/data/.build-logs/reconcile-deployed-review-fixes-20261121/tests-1795330176237035000/result.json` (SHA-256 `c13e57daa80d77f66ee115aacfd9a3fb2abe91e875695f871ec8eb20d58091be`). Every command has exact argv/cwd/JAVA_HOME/timestamps/exit/stdout+stderr hashes; the 14 fresh JUnit XML files are copied and hash-bound externally. Both receipts bind code fingerprint `2d2cdaa954df36d2a960fc5f67f5146808ddaf33d9d1c7c9b260d83d37547a7c`. Docs are intentionally outside that code fingerprint.

All Maven invocations explicitly use `JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home`. The frozen Spotless regex selects the 17 modified/new Java class stems and reports 18 clean files because its suffix regex also matches the unchanged `RunRecoveryDecisions.java`; that file has no diff. No unfiltered Spotless command was run. Architecture: **498 Java source files pass**. Ops: **38 tests, zero failures/errors**. Bridge/pool Node: **31 passed, zero failed/cancelled/skipped**. Java: **186 tests, zero failures/errors/skips**:

| JUnit suite | Tests |
| --- | ---: |
| `org.streamagent.domain.review.ReviewSourceCleanupTest` | 30 |
| `org.streamagent.PrReviewPipelineRecoveryTest` | 24 |
| `org.streamagent.ReviewContextBudgetTest` | 10 |
| `org.streamagent.ReviewSupersessionTest` | 23 |
| `org.streamagent.ReviewEngineRecoveryTest` | 13 |
| `org.streamagent.ReviewContextResourceRetentionTest` | 22 |
| `org.streamagent.ContextBudgetIntegrationTest` | 3 |
| `org.streamagent.ResourceSnapshotsTest` | 6 |
| `org.streamagent.GenericReviewContextUsageTest` | 1 |
| `org.streamagent.GenericReviewRecoveryTest` | 8 |
| `org.streamagent.PiProcessEngineTest` | 26 |
| `org.streamagent.PiProcessTransportTest` | 4 |
| `org.streamagent.EngineHostPoolTest` | 7 |
| `org.streamagent.PooledAcpEngineTest` | 9 |

Native limitation is explicit: this worker is Darwin arm64. The Linux-only C source is unchanged and its compiled non-Linux branch still refuses to start any command. All 12 Linux lifecycle cases/assertions remain in `Supervisor`; local execution selects five added unsupported-host fail-closed native tests and emits `qualification=unsupported-host-fail-closed`, `linux_qualified=false`. Those five checks exercise rejection/no receipt/no cache mutation/exact original fences and preservation of an unrelated owned temporary process group. The 30 Java cleanup tests also execute their original host-appropriate branch. **No new Linux subreaper/static-aarch64/runtime-image qualification is claimed.** Such qualification is a pre-deployment concern, and no VM/container access was authorized or attempted in this reconciliation. Historical Linux receipts were not reused as current proof.

The earlier failing test run is preserved at `tests-1795330045466851000` (185 Java cases, three supersession expectation failures); it is not a passing receipt. The final passing run adds the mixed-path case and executes all required suites. No tests were removed. Plan B/Pi defaults and implementation/bridge sources remain byte-identical to main; the required Pi/process/pool and 31 Node regressions verify current behavior. The vendor workflow STOP remains unchanged.


### Origin implementation commits

- `bc8cc1d47a07d85c2dd5e9842dd8da552bbaaceb` — fix(review): retain fenced source supervisor cleanup
- `42a9900fdaef6fba9cf1f972b006a4095612f68f` — fix(review): reconcile bounded preparation with current main
- `f0dd5c19e49e33d8aad5ef15d05364c5c4770af3` — fix(ops): retain reviewed offline operations

The original final checker remains unchanged. Raw checks, final host acceptance and the final report commit SHA are external under `/Volumes/data/.build-logs/reconcile-deployed-review-fixes-20261121/`. No historical Linux qualification is relabeled as new evidence. No runtime container or production database was accessed by these local review/commit actions.

## Exact final diff and local commits

**36 changed files; +5950 / −370 lines relative to `c10b354c397616b9340a89f6f270bdb6f0af3c48`.** Main and origin/main remain at the original base; only the independent reconciliation branch advances.

| Path | Added | Removed |
| --- | ---: | ---: |
| `docs/reconcile-deployed-review-fixes.md` | 209 | 0 |
| `scripts/review-source/git-maintenance.sh` | 13 | 0 |
| `scripts/review-source/git-supervisor.c` | 218 | 0 |
| `scripts/review-source/ops/ClassAudit.java.in` | 36 | 0 |
| `scripts/review-source/ops/NativeCleanupRunner.java.in` | 26 | 0 |
| `scripts/review-source/ops/cache_guard.py` | 366 | 0 |
| `scripts/review-source/ops/cache_runner.py` | 81 | 0 |
| `scripts/review-source/ops/evidence.py` | 86 | 0 |
| `scripts/review-source/ops/helper_mountpoint.py` | 74 | 0 |
| `scripts/review-source/ops/host_namespace.py` | 65 | 0 |
| `scripts/review-source/ops/observations.py` | 95 | 0 |
| `scripts/review-source/ops/origin_ops.py` | 299 | 0 |
| `scripts/review-source/ops/origin_rollback.py` | 79 | 0 |
| `scripts/review-source/ops/qualify_artifacts.py` | 107 | 0 |
| `scripts/review-source/ops/role_helper_probe.py` | 57 | 0 |
| `scripts/review-source/ops/test_operations.py` | 472 | 0 |
| `scripts/review-source/ops/verify_actual.py` | 183 | 0 |
| `scripts/review-source/ops/verify_candidate.py` | 234 | 0 |
| `scripts/review-source/test_supervisor.py` | 363 | 0 |
| `src/main/java/org/streamagent/domain/access/ContextResources.java` | 28 | 6 |
| `src/main/java/org/streamagent/domain/context/ContextBudget.java` | 33 | 1 |
| `src/main/java/org/streamagent/domain/context/ContextService.java` | 24 | 16 |
| `src/main/java/org/streamagent/domain/execution/RecoveryDecisions.java` | 1 | 0 |
| `src/main/java/org/streamagent/domain/resources/ResourceSnapshots.java` | 33 | 13 |
| `src/main/java/org/streamagent/domain/review/ReviewAdmission.java` | 36 | 20 |
| `src/main/java/org/streamagent/domain/review/ReviewBusiness.java` | 21 | 13 |
| `src/main/java/org/streamagent/domain/review/ReviewEvidence.java` | 102 | 30 |
| `src/main/java/org/streamagent/domain/review/ReviewFailureDetails.java` | 72 | 44 |
| `src/main/java/org/streamagent/domain/review/ReviewPreparationFailures.java` | 299 | 62 |
| `src/main/java/org/streamagent/domain/review/ReviewRecovery.java` | 13 | 0 |
| `src/main/java/org/streamagent/domain/review/ReviewScheduleBridge.java` | 182 | 41 |
| `src/main/java/org/streamagent/domain/review/ReviewSourceCache.java` | 373 | 123 |
| `src/main/java/org/streamagent/domain/security/SessionSecurity.java` | 8 | 1 |
| `src/test/java/org/streamagent/PrReviewPipelineRecoveryTest.java` | 445 | 0 |
| `src/test/java/org/streamagent/ReviewContextBudgetTest.java` | 703 | 0 |
| `src/test/java/org/streamagent/domain/review/ReviewSourceCleanupTest.java` | 514 | 0 |

These are worktree-vs-base line counts including new files, computed without staging. There are no deletes/renames or raw evidence/experiments/.codex/binary delivery paths. Per-file SHA-256 values and logical commit groups are in external `commit-ready.json` / `prepared-files.json`. The report itself is included in the exact line totals; its own bytes are not recursively hashed inside the report.

Origin must independently review this diff, the 66-row audit and source-bound receipts; stage only the explicit paths in `commit-ready.json`; create local logical commits with original SHA attribution; replace the worker-only commit state in this report with actual implementation commit SHAs and commit the final report. Then run unchanged original `checks.py verify` and scheduler host checks on the actual clean committed branch. The worker intentionally did not run original final verify, which requires origin-created commits. Stop after final local acceptance, before push/main merge/deployment.

## Per-original-path audit

Every row includes the SHA-256 of the exact original blob. Full archive paths, Git blob IDs, byte sizes and detailed reasons are also in external `audit.json`. `external archive` means no corresponding raw evidence path was added to the branch.

### `3b0917c29868fe2f734b276f519f789bd147ff91`

| Original path | Disposition / destination | Original SHA-256 | Reason |
| --- | --- | --- | --- |
| `docs/evidence/pr-review-repair/.gitignore` | archived_evidence_only → `external archive` | `21c370021c081b8decf73c705dbb84c731a9fa1712dfb433f31fc6d6ab0101d5` | Historical evidence-output ignore rules are unnecessary after relocating code and keeping receipts outside the source tree. |
| `docs/evidence/pr-review-repair/ClassAudit.java.in` | ported → `scripts/review-source/ops/ClassAudit.java.in` | `876d28c45d3f95b56b0f6e0a11c139df8c29394ec9fb7907fae49ea43af2932d` | Relocate reusable ASM class-audit source template referenced by artifact comparison; original bytes preserved. |
| `docs/evidence/pr-review-repair/NativeCleanupRunner.java.in` | ported → `scripts/review-source/ops/NativeCleanupRunner.java.in` | `bb5d9853c8b089a341866771f5cbf4e643db7806635dfc16e11596406620f101` | Relocate reusable native JUnit runner source template referenced by candidate verification; original bytes preserved. |
| `docs/evidence/pr-review-repair/assemble_actual.py` | archived_evidence_only → `external archive` | `faff530c869df07a2e56a7fc434b30df44a6d022eb6b101c88b3b9e8d541613d` | Historical deployment/candidate/native bundle assembly driver binds the old task, role artifact paths and operating plan; not needed by relocated reusable library/offline tests. Archived unchanged and not executed. |
| `docs/evidence/pr-review-repair/cache_guard.py` | ported → `scripts/review-source/ops/cache_guard.py` | `870f1ab9f3c77e2f6affa1df9789cef5bfb354ec50b3dd2bfa84ed2b88f084ec` | Relocate exact guard archive/metadata, POSIX locks, offline connectivity and bounded census/unseal predicates; preserve 414383e independently validated physical namespace proof. |
| `docs/evidence/pr-review-repair/cache_runner.py` | ported → `scripts/review-source/ops/cache_runner.py` | `a8bb49d0846ed27b61e0062a05811849ddca35156e5ac05da3bb2db690bfb1b4` | Relocate current mount derivation and 414383e canonical physical cache/tools, staged host_namespace implementation/proof and exact command construction. No operation executed. |
| `docs/evidence/pr-review-repair/candidate.json` | archived_evidence_only → `external archive` | `659058e4d330edcfafce200425939f86020dccb963b2e3e16c252e4b29a4903f` | Historical generated artifact/class/source manifest or test/candidate receipt tied to ae1bc9a, old absolute paths and old outputs; not reusable source and cannot certify current reconciliation. |
| `docs/evidence/pr-review-repair/evidence.py` | ported → `scripts/review-source/ops/evidence.py` | `a388b9973561019fa33a7795483dd7d30204f54c73e6e2635cf51d8c7de18457` | Relocate source helpers; discover repository root by pom/src, separate HERE code from external DATA receipts, use current c10b354 baseline and explicit DATA/frozen instead of historical .codex/docs evidence. |
| `docs/evidence/pr-review-repair/helper_mountpoint.py` | ported → `scripts/review-source/ops/helper_mountpoint.py` | `11171234c415b89beaf2f42c25be2b17184aacac801784c0e2291678880399b1` | Relocate exclusive empty helper mountpoint creation/removal and 414383e canonical physical namespace CLI fencing; no live mountpoint touched. |
| `docs/evidence/pr-review-repair/manifests/java-classdelta.json` | archived_evidence_only → `external archive` | `6abb71c79e5f67002a06447ecd5cef2ecf717ca450c841c3eac1a58fe690d611` | Historical generated artifact/class/source manifest or test/candidate receipt tied to ae1bc9a, old absolute paths and old outputs; not reusable source and cannot certify current reconciliation. |
| `docs/evidence/pr-review-repair/manifests/runtime-classdelta.json` | archived_evidence_only → `external archive` | `6818f3cd88de7973b1872df735dc851473a08df9a9ea37c43828a3686e1064c5` | Historical generated artifact/class/source manifest or test/candidate receipt tied to ae1bc9a, old absolute paths and old outputs; not reusable source and cannot certify current reconciliation. |
| `docs/evidence/pr-review-repair/manifests/source.json` | archived_evidence_only → `external archive` | `9caf4739f68de6dc5ca21918ac5cb780a7d224232a3ad7d0b2f5644f97aa45ba` | Historical generated artifact/class/source manifest or test/candidate receipt tied to ae1bc9a, old absolute paths and old outputs; not reusable source and cannot certify current reconciliation. |
| `docs/evidence/pr-review-repair/observations.py` | ported → `scripts/review-source/ops/observations.py` | `59b412b4a09d38171873c6fb4cf86b8a4ee15eaaaadc1b07ef5c05c15daa7edd` | Relocate curated history hashes/read projections needed by offline verification; no raw records or credentials copied and no observer main invoked. |
| `docs/evidence/pr-review-repair/origin-plan.md` | archived_evidence_only → `external archive` | `a7ecef2bf3757409c05184f79dd713653637979dd9467e63c247b38b3d59922c` | Historical deployment/stage operating plan and permissions are not current authorization or reconciliation documentation; preserved byte-for-byte externally, current report replaces its instructions. |
| `docs/evidence/pr-review-repair/origin_ops.py` | ported → `scripts/review-source/ops/origin_ops.py` | `cbc1ae4b2b3eba91f5f46b104ba532db28a5f1be8e41f265e7cb2e9c531525c8` | Relocate reusable spec guards, exact read-only networkless mounted-artifact export (9ed9ab3), immutable-helper filtering and canonical namespace capture/drift/application mapping (414383e). No import-time live adapter access; historical origin/branch gates retained and primitives/receipts external. |
| `docs/evidence/pr-review-repair/origin_rollback.py` | ported → `scripts/review-source/ops/origin_rollback.py` | `7b193d595b1e0fc22121e7fc05acaf48de5337b99a8e0d7b5a25d11084fcff4a` | Relocate exact original-baseline guards and 414383e physical namespace/proof propagation plus reseal-first behavior; no live rollback executed. |
| `docs/evidence/pr-review-repair/pipeline-context/local-checks.json` | archived_evidence_only → `external archive` | `bbcb75ce7696a9d24e5513b317586cf9ebcfaa36d004dc3de168980c4c6e73d8` | Historical generated artifact/class/source manifest or test/candidate receipt tied to ae1bc9a, old absolute paths and old outputs; not reusable source and cannot certify current reconciliation. |
| `docs/evidence/pr-review-repair/pipeline-context/operator-plan.md` | archived_evidence_only → `external archive` | `20e442c8b2c8498d8d7ed1dafb7f977138023e0fd1e22faa8fa544d3de672dbd` | Historical deployment/stage operating plan and permissions are not current authorization or reconciliation documentation; preserved byte-for-byte externally, current report replaces its instructions. |
| `docs/evidence/pr-review-repair/pipeline-context/stage-summary.json` | archived_evidence_only → `external archive` | `d8fddf70b45509437ab3dca29b6a9e10f209ecff8df557f3b8741f88e5587369` | Historical generated artifact/class/source manifest or test/candidate receipt tied to ae1bc9a, old absolute paths and old outputs; not reusable source and cannot certify current reconciliation. |
| `docs/evidence/pr-review-repair/prepare_candidate.py` | archived_evidence_only → `external archive` | `4700afdf0db5e72af979e64f13813a1969a996799d7ac13682d8bcf6383d24e7` | Historical deployment/candidate/native bundle assembly driver binds the old task, role artifact paths and operating plan; not needed by relocated reusable library/offline tests. Archived unchanged and not executed. |
| `docs/evidence/pr-review-repair/prepare_native_bundle.py` | archived_evidence_only → `external archive` | `13a025f7a50fd764b2b3934557f54214e9d9cf488be0fb19f88880ff48276c5d` | Historical deployment/candidate/native bundle assembly driver binds the old task, role artifact paths and operating plan; not needed by relocated reusable library/offline tests. Archived unchanged and not executed. |
| `docs/evidence/pr-review-repair/qualify_artifacts.py` | ported → `scripts/review-source/ops/qualify_artifacts.py` | `e0931eafc4a1eeeee6315e88460bbdf6738ac94a93251e8a48c752931108fd69` | Relocate source-built class/API/dependency comparison support required by verifiers; no deployed class overlay, JAR or generated manifests copied. |
| `docs/evidence/pr-review-repair/qualify_native.py` | archived_evidence_only → `external archive` | `333bb3024b611f5a9c60364f4c339c332985624aa61e71e1a58e095d29c6847d` | Historical deployment/candidate/native bundle assembly driver binds the old task, role artifact paths and operating plan; not needed by relocated reusable library/offline tests. Archived unchanged and not executed. |
| `docs/evidence/pr-review-repair/review-report.json` | archived_evidence_only → `external archive` | `1b6886a7321b2a34feddcdec4a6eb4e2dffb59f8331ca4b866f84f2fcb4c40dc` | Historical generated artifact/class/source manifest or test/candidate receipt tied to ae1bc9a, old absolute paths and old outputs; not reusable source and cannot certify current reconciliation. |
| `docs/evidence/pr-review-repair/role_helper_probe.py` | ported → `scripts/review-source/ops/role_helper_probe.py` | `671ab8cc62196ecf06518cead590ef8f9b39f3d68255313418b4f038621044ca` | Relocate least-grant fixture-spec constructor and probe implementation; tests only construct synthetic specs, never create containers. |
| `docs/evidence/pr-review-repair/source-cleanup/local-checks.json` | archived_evidence_only → `external archive` | `4a09c40c36170dcba2a7edda50b25e8f8adba8582c5f6b97857fe5ed2da77042` | Historical generated artifact/class/source manifest or test/candidate receipt tied to ae1bc9a, old absolute paths and old outputs; not reusable source and cannot certify current reconciliation. |
| `docs/evidence/pr-review-repair/source-cleanup/origin-plan.md` | archived_evidence_only → `external archive` | `c6f261bb7d12d23955ec2bdf62cfd62af41653f6360b213ae0cf2cea548e4150` | Historical deployment/stage operating plan and permissions are not current authorization or reconciliation documentation; preserved byte-for-byte externally, current report replaces its instructions. |
| `docs/evidence/pr-review-repair/source-cleanup/stage-summary.json` | archived_evidence_only → `external archive` | `eeda3203ad0f8ca390f0480691d331a6faf6897503d80757d73eace5c66ae2d4` | Historical generated artifact/class/source manifest or test/candidate receipt tied to ae1bc9a, old absolute paths and old outputs; not reusable source and cannot certify current reconciliation. |
| `docs/evidence/pr-review-repair/test_operations.py` | ported → `scripts/review-source/ops/test_operations.py` | `bcd784a0de8f05fe7146eb4a18692a421f603f893ad6419e45378c95dc0461d1` | Retain all 37 final-source offline Ops tests, including 9ed9ab3 read-only export and 414383e namespace attacks; add relocation/input-boundary regression. Imports point at colocated relocated code, all real Git/files stay in owned scratch. |
| `docs/evidence/pr-review-repair/verify_actual.py` | ported → `scripts/review-source/ops/verify_actual.py` | `a924ce70b2e72553e6452b2b7708cea8e717917c1acafe7670eb175754caaba0` | Relocate strict evidence/receipt/spec/history/uncertainty predicates including 414383e canonical namespace bindings; keep historical full live acceptance fail-closed and external, never substitute local tests for deployment. |
| `docs/evidence/pr-review-repair/verify_candidate.py` | ported → `scripts/review-source/ops/verify_candidate.py` | `c32233dbe61f79e0ef51c7de9b00e71e3e68dc2ac35ab91fa5ca891e5deaf388` | Relocate strict bound candidate/test/build predicates required by adversarial tests; external explicit frozen/data inputs replace historical docs/.codex assumptions. Not used for reconciliation acceptance or live execution. |
| `scripts/review-source/git-maintenance.sh` | ported → `scripts/review-source/git-maintenance.sh` | `b36007746bd6df5324eee4b493e15a0fb63e03170e68c476ae67b5e7a82c702f` | Paired wrapper/supervisor private lifecycle protocol; existing Git loader/HTTPS/CA parameters retained. Not activated. |
| `scripts/review-source/git-supervisor.c` | ported → `scripts/review-source/git-supervisor.c` | `e70a83ec3b869ba7ab9825e29a7798a957aaeff73f856f12fa5dd74bfd12179d` | Exact Linux subreaper/group-identity/sentinel implementation; non-Linux branch remains fail-closed. No native binary checked in. |
| `scripts/review-source/test_supervisor.py` | ported → `scripts/review-source/test_supervisor.py` | `616a0c9440f9ab20501d2bcf66a678ec8750062c5681147c96e51f6ac05b1290` | Keep all 12 Linux lifecycle tests and assertions. Add 5 explicit non-Linux native fail-closed tests (including an owned unrelated temporary process group) because current worker is Darwin; output explicitly distinguishes unsupported-host coverage from Linux qualification. |
| `scripts/review-source/validate.py` | superseded → `/Volumes/data/.build-logs/reconcile-deployed-review-fixes-20261121/checks.py` | `08ef9c0e6e677b4e6fbad2944645b9c92f475d374c2678d86b917a54d64565b4` | Historical stage driver binds ae1bc9a and the old .codex frozen task/suites. Current immutable checks.py format/tests and prepared-checks.py verify supersede it; original driver archived unchanged and never executed. |
| `scripts/review-source/validate_pipeline_context.py` | superseded → `/Volumes/data/.build-logs/reconcile-deployed-review-fixes-20261121/checks.py` | `7dae26c5011edeeaab9e5306664cdca7eeafd704156fe57be99f44e3514dc16b` | Historical stage driver binds ae1bc9a and the old .codex frozen task/suites. Current immutable checks.py format/tests and prepared-checks.py verify supersede it; original driver archived unchanged and never executed. |
| `src/main/java/org/streamagent/domain/access/ContextResources.java` | ported → `src/main/java/org/streamagent/domain/access/ContextResources.java` | `2fc5f882bdb438507e27f617c32127c82ed771d011230196890e78b8749480a1` | Add verified immutable admission attachments while retaining main Phase 4 ownership, retained-context paging and scope locks. |
| `src/main/java/org/streamagent/domain/context/ContextBudget.java` | ported → `src/main/java/org/streamagent/domain/context/ContextBudget.java` | `886db9d4956b5e451eef30dd796902938fbb2c6b0ba360af57df9ec51869145b` | Shared exact nested attachment serializer and coded INVALID_INPUT_RESULT overflow; required evidence is never truncated. |
| `src/main/java/org/streamagent/domain/context/ContextService.java` | ported → `src/main/java/org/streamagent/domain/context/ContextService.java` | `12effc2f782d7b0abdcff80d530bac9b51f277d13198915791d0b1812ae8e765` | Use identical serialized wrappers for admission and execution; retain frozen prompt/protocol/security and effective global/agent minimum. |
| `src/main/java/org/streamagent/domain/execution/RecoveryDecisions.java` | ported → `src/main/java/org/streamagent/domain/execution/RecoveryDecisions.java` | `ef16c757355f5d6251044c733734f1a7c8ac6ec9c5e011503b2393c357287917` | Classify deterministic context overflow without undoing main engine-aware successor ceilings. |
| `src/main/java/org/streamagent/domain/resources/ResourceSnapshots.java` | ported → `src/main/java/org/streamagent/domain/resources/ResourceSnapshots.java` | `3eaa87e8c097b5df68f50c4800caba7ec585dc837155ded744ab1e4cb22f3e38` | Port conservative Unicode JSON-byte clipping; main SnapshotVirtualDiffProvider routing supersedes the source direct ReviewDiscussion/SQL dependency. Preserve generic architecture and scope rechecks. |
| `src/main/java/org/streamagent/domain/review/ReviewAdmission.java` | ported → `src/main/java/org/streamagent/domain/review/ReviewAdmission.java` | `9798ee4c157f0cfb2f4512bab8e261994329d70f24c825b90881c78c2bb8f806` | Port bounded candidate selection excluding obsolete taskless evidence; preserve imported-history capacity reservations, cursor rotation and existing task settlement. |
| `src/main/java/org/streamagent/domain/review/ReviewBusiness.java` | ported → `src/main/java/org/streamagent/domain/review/ReviewBusiness.java` | `1202601a5ab8f152cc258ca0093884575d3d26fd90fe1305172d3653517fcbc7` | Merge exact request rendering and preparation containment with both current main ReviewSupersession retirement hooks. Main retirement supersedes deployed skip-only behavior for eligible automatic unstarted old-head events. |
| `src/main/java/org/streamagent/domain/review/ReviewEvidence.java` | ported → `src/main/java/org/streamagent/domain/review/ReviewEvidence.java` | `e4ee4568b438a020cba24145787015146b47a79fe363ef8bf4a285ec3f34804f` | Exact frozen context-fit checks, immutable pinned file/discussion paging and complete hash/coverage gates; no silent truncation or enlarged limits. |
| `src/main/java/org/streamagent/domain/review/ReviewFailureDetails.java` | ported → `src/main/java/org/streamagent/domain/review/ReviewFailureDetails.java` | `c419db5c31efafaac996bf29a0d81131de773551170c1e344c837474d7c1a823` | Fixed safe reasons for context/cleanup failures; raw messages, paths, stderr and payloads remain excluded. |
| `src/main/java/org/streamagent/domain/review/ReviewPreparationFailures.java` | ported → `src/main/java/org/streamagent/domain/review/ReviewPreparationFailures.java` | `3a29cd3b538adf2919227ee83cdd717d8c61fe87943c6491b09d72abd6b2ba0e` | Contain recognized pre-dispatch faults only; preserve DB/security/lease/cancellation errors, bounded retries, immutable execution/recovery history and permanent holds. |
| `src/main/java/org/streamagent/domain/review/ReviewRecovery.java` | ported → `src/main/java/org/streamagent/domain/review/ReviewRecovery.java` | `a6e4335ef52b2c9109337b93a134bc38845d10e6f4fb93968a3f8497c87c85f3` | Prevent deterministic frozen context replay; retain current main RecoveryDecisions engine-aware policy and original failure history. |
| `src/main/java/org/streamagent/domain/review/ReviewScheduleBridge.java` | ported → `src/main/java/org/streamagent/domain/review/ReviewScheduleBridge.java` | `d0da742532fdbc94c89db15d5eabaa05a019588313cf5b67947073f05f03a193` | Durable scoped least-recently-checked publication rotation and preparation attention without changing publisher uncertainty/idempotency gates. |
| `src/main/java/org/streamagent/domain/review/ReviewSourceCache.java` | ported → `src/main/java/org/streamagent/domain/review/ReviewSourceCache.java` | `a9b80a6a859b22edbef0d7d8b576007523b52a186748de4333b7686b338660e9` | Strict same-JVM/OS lock fencing, owned supervisor protocol, output/deadline bounds, CREATE_NEW quarantine, uncertain-lock retention and no stale numeric process-group signalling. |
| `src/main/java/org/streamagent/domain/security/SessionSecurity.java` | ported → `src/main/java/org/streamagent/domain/security/SessionSecurity.java` | `d8911ff93eb83ed7a763b72b0987dc9bff109324bccfcec5df9bb7082a958164` | Render identical authenticated identity data for admission without creating sessions or changing authorization. |
| `src/test/java/org/streamagent/PrReviewPipelineRecoveryTest.java` | ported → `src/test/java/org/streamagent/PrReviewPipelineRecoveryTest.java` | `1d683d620e1377ab59cce865a31d0dcfb14fdbbb0687658cb44d6864a76dd24d` | Retain all deployed preparation/fairness/security/uncertainty tests; adapt three stale-head cases to current main SUPERSEDED semantics with full other-field and audit preservation assertions. |
| `src/test/java/org/streamagent/ReviewContextBudgetTest.java` | ported → `src/test/java/org/streamagent/ReviewContextBudgetTest.java` | `9226e806ed866ebfed5f248a17bc579710991ae8e004f9f1b12972b39f869b15` | Retain all deployed serialization/coverage/recovery cases; inject main ReviewDiscussionVirtualDiffProvider and add mixed supersession/Unicode-paging/scope/exact-budget regression. |
| `src/test/java/org/streamagent/domain/review/ReviewSourceCleanupTest.java` | ported → `src/test/java/org/streamagent/domain/review/ReviewSourceCleanupTest.java` | `ca816b44c5acc38a5653f61435be3009a891dc04ec58e8877f23aeca16c0326c` | All 30 original cleanup cases retained, including owned process identity, timeout/interruption, OS locks, quarantine and host-native unsupported/Linux behavior. |

### `9ed9ab3b9018a4940ba5c12adfd6a109eb7386e7`

| Original path | Disposition / destination | Original SHA-256 | Reason |
| --- | --- | --- | --- |
| `docs/evidence/pr-review-repair/candidate.json` | archived_evidence_only → `external archive` | `2b7138c575c3a56d34d5dc3048ca3bdc7418ea0deff88231a555f83bf25168f4` | Historical generated artifact/class/source manifest or test/candidate receipt tied to ae1bc9a, old absolute paths and old outputs; not reusable source and cannot certify current reconciliation. |
| `docs/evidence/pr-review-repair/origin_ops.py` | ported → `scripts/review-source/ops/origin_ops.py` | `fed13bb20beed933cd1d5da77217a74f4ff5dd34907696c08ea568a6e7c142b8` | Relocate reusable spec guards, exact read-only networkless mounted-artifact export (9ed9ab3), immutable-helper filtering and canonical namespace capture/drift/application mapping (414383e). No import-time live adapter access; historical origin/branch gates retained and primitives/receipts external. |
| `docs/evidence/pr-review-repair/test_operations.py` | ported → `scripts/review-source/ops/test_operations.py` | `a9864a784ce3dfc62be36ab75f7e855aaf6370c451cabfea54911d48757ad4cd` | Retain all 37 final-source offline Ops tests, including 9ed9ab3 read-only export and 414383e namespace attacks; add relocation/input-boundary regression. Imports point at colocated relocated code, all real Git/files stay in owned scratch. |

### `414383efc65bb92fca3f182ff0c9824bf436b415`

| Original path | Disposition / destination | Original SHA-256 | Reason |
| --- | --- | --- | --- |
| `docs/evidence/pr-review-repair/cache_guard.py` | ported → `scripts/review-source/ops/cache_guard.py` | `0ed80127eaecc06bee6d33b565d98132809f15d7b9eb89496edb82c6ea4f81da` | Relocate exact guard archive/metadata, POSIX locks, offline connectivity and bounded census/unseal predicates; preserve 414383e independently validated physical namespace proof. |
| `docs/evidence/pr-review-repair/cache_runner.py` | ported → `scripts/review-source/ops/cache_runner.py` | `240441fd3b0f6eb0b89df19b7a21a92031bb0d615dfe5c7bb6e084943c8e6718` | Relocate current mount derivation and 414383e canonical physical cache/tools, staged host_namespace implementation/proof and exact command construction. No operation executed. |
| `docs/evidence/pr-review-repair/candidate.json` | archived_evidence_only → `external archive` | `0fe0f378af246c462ed8700d9bf7f0b2114090fc0e78aa1409cf87a479a701cb` | Historical generated artifact/class/source manifest or test/candidate receipt tied to ae1bc9a, old absolute paths and old outputs; not reusable source and cannot certify current reconciliation. |
| `docs/evidence/pr-review-repair/helper_mountpoint.py` | ported → `scripts/review-source/ops/helper_mountpoint.py` | `beffadf613d024e48a9e3b788a4b39e8253d044832aa08ed818788e2906ffd7f` | Relocate exclusive empty helper mountpoint creation/removal and 414383e canonical physical namespace CLI fencing; no live mountpoint touched. |
| `docs/evidence/pr-review-repair/host_namespace.py` | ported → `scripts/review-source/ops/host_namespace.py` | `06cf7acefd8956049c68e8d6169f0b182790d862c8b1900accbe25213329c501` | Retain full 414383e root alias owner/target/trusted ancestors/symlink-free descendants/device+inode proof and drift validation; scratch Git/files only tested. |
| `docs/evidence/pr-review-repair/origin-plan.md` | archived_evidence_only → `external archive` | `a2f63f17fce74b70bd32bbf97cd00b4c58fa52c28528b684228ddd35a30e25d2` | Historical deployment/stage operating plan and permissions are not current authorization or reconciliation documentation; preserved byte-for-byte externally, current report replaces its instructions. |
| `docs/evidence/pr-review-repair/origin_ops.py` | ported → `scripts/review-source/ops/origin_ops.py` | `0ff306a5f43b266c26cdae701d4916f4efbb68ea08fc18afb713131f19866727` | Relocate reusable spec guards, exact read-only networkless mounted-artifact export (9ed9ab3), immutable-helper filtering and canonical namespace capture/drift/application mapping (414383e). No import-time live adapter access; historical origin/branch gates retained and primitives/receipts external. |
| `docs/evidence/pr-review-repair/origin_rollback.py` | ported → `scripts/review-source/ops/origin_rollback.py` | `013f1f850164e8211a0231748a50e1305f1710b68d6d3ad61c65c1ccdd02b270` | Relocate exact original-baseline guards and 414383e physical namespace/proof propagation plus reseal-first behavior; no live rollback executed. |
| `docs/evidence/pr-review-repair/test_operations.py` | ported → `scripts/review-source/ops/test_operations.py` | `c44f94348c170ce54cf44d3dfca7b657862abe740e320c5760f81b6a5c8460b8` | Retain all 37 final-source offline Ops tests, including 9ed9ab3 read-only export and 414383e namespace attacks; add relocation/input-boundary regression. Imports point at colocated relocated code, all real Git/files stay in owned scratch. |
| `docs/evidence/pr-review-repair/verify_actual.py` | ported → `scripts/review-source/ops/verify_actual.py` | `c89ec3287d601ce32e0b53a8f1b000bfa47c0e0092a3cd65fad6ae7a3bb092e4` | Relocate strict evidence/receipt/spec/history/uncertainty predicates including 414383e canonical namespace bindings; keep historical full live acceptance fail-closed and external, never substitute local tests for deployment. |
