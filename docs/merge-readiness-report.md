# Merge readiness — Phase1–4 plus Plan B

Status: **prepared for origin-only MySQL qualification; total acceptance pending**. Source commit `9327c4766f039fc91f8cf1b6b60fff9313751b4c` on `feat/engine-multiprocess-pool`; separate review commit `6d6a9b7c90b616e383144bc76cad63d4b31004fc` on `feat/review-supersession`. This document is a local preparation report. MySQL8.4 execution, independent origin audit, final report commit and final host checks remain outstanding. No push, main merge/update, live-service operation or production database read/write was performed.

The Plan B ancestry is intact: main `ae1bc9a` → Phase1 `25c2f90` → Phase2 `036bd33` → Phase3B `b6ab5db` → Phase4 `2b7cded` → Plan B `9327c47`. Full SHAs and ancestor proofs are in the external branch audit. The main and Phase4 refs retain their original SHAs, and the original workspace remains on `feat/phase4-declarative-onboarding-and-sdk`.

Cleanup proved/restored all88 unrelated formatter changes from the initial95 tracked files. The source commit contains exactly35 necessary source/plan/verification/pointer files; ReviewSupersession contains exactly its4 assigned files based on Phase4. No raw evidence, experiments or .codex content is committed, no introduced blob reaches1MiB, and both task workspaces are clean except their existing .codex directories after the local documentation commit. Complete initial patch/source/backup SHA inventories and all raw receipts live at `/Volumes/data/.build-logs/stream-agent-merge-readiness-1795312745120977000`.

All2,948 original evidence files (210,743,409 bytes) were moved byte-for-byte to that directory's `raw-evidence/`; every hash/size was checked before and after. Historical evidence paths/scripts and previous workflow state are unchanged. `path-mapping.md` describes relocation and reconstruction of candidate `48402191dc7c021c9b850eeea64e8de03caa77075e90d3ee044727176a834bf9`. Its prior7/7 workflow remains completed for that candidate; historical native Linux/Pi/MySQL evidence is not relabeled as a new-source qualification. The small committed pointer is `engine-multiprocess-pool-evidence.json`.

## Current-source non-Docker checks

Every Maven process explicitly used Java21. Spotless's fixed17-class filter matched17 files; architecture checked497 Java source files. The separate review4-class formatter matched4 and its architecture check passed491 sources. The table below is from the fixed labels' actual raw logs and JUnit:

| Label | Tests | Failures | Errors | Skipped |
|---|---:|---:|---:|---:|
| bridge | 6 | 0 | 0 | 0 |
| pool | 25 | 0 | 0 | 0 |
| backend | 145 | 0 | 0 | 1 |
| sdk-ts | 191 | 0 | 0 | 0 |
| sdk-java | 177 | 0 | 0 | 0 |
| sdk-python | 10 | 0 | 0 | 0 |
| review | 23 | 0 | 0 | 0 |

Python additionally runs113 shared conformance subtests. All14 exact backend suite names and per-suite counts are in `engine-multiprocess-pool-verification.md`; external `test-summary.json` binds each result/command/raw output/JUnit to the source fingerprint. The sole backend skip is the pre-existing MYSQL_TEST_URL DeliveryReconciliationTest case, not a MySQL pass. The origin run must execute both conditional MySQL specialties, including SnapshotVirtualDiffProviderTest, with zero skips across all3 requested suites.

Corrections during preparation: a test-only qualification method now exports actual full Flyway history before schema disposal; only that existing qualification class was formatted under the17-class filter. Review's first23 tests passed but its original2 tracked files failed formatting; only the assigned4 classes were scoped for apply/check and the fixed review label passed afterward. The first TypeScript label failed for missing local tsc; offline lockfile installation of3 development packages and a fixed-label rerun passed. All failed attempts remain in the external checks directory. No business behavior was added during cleanup.

## MySQL and final acceptance

**Host pending:** inspect the exact external `mysql-handoff.md`, `mysql-plan.json` and `mysql_fixture.py`. Origin alone may run one existing-image MySQL8.4 container, random loopback binding, random independent schemas,1CPU/1GiB, proven2GiB real/configured reserve, operations.lock exclusion, exact-ID cleanup, and complete original protected spec/start/restart invariance. The script targets no production database. Raw commands/history/JUnit and owned cleanup must be independently audited. This worker executed no Docker writes or real MySQL calls.

**Frozen-helper discrepancy:** all shipped migrations span V1..V128 but total126 (113SQL+13Java); V71/V73 are absent. Actual local Flyway output confirms126 applied to v128. The unchanged frozen mysql verifier requires128 successful rows. `migration-inventory.json` contains exact source SHAs and raw log evidence. The fixture compares every real SQL/Java migration and records the actual count; it will not fabricate V71/V73, a version, or extra history rows. Even a successful disposable fixture does not satisfy the incompatible128-row assertion. Origin must expose this failure and resolve the frozen requirement through its authorized owner before claiming final acceptance. Prepared-stage success is not overall success.

## P0 and retained worktree

`pi-concurrency-p0-decision.md` preserves **NO_GO_BOTH** and the original research boundaries. The relocated `pi-sdk-multi-session-plan.md` starts with the user's exact rejection notice and links to Plan B. Old experimental B/C modes do not share the naming scope of the later development Plan B. The later default-off candidate qualification does not rewrite P0 conclusions or grant production activation. The full original main-workspace draft is archived with its SHA before removal from that workspace.

Retain `/Volumes/data/.stream-agent-runtime/worktrees/pi-concurrency-p0`, including its original experiments and evidence, for review. A human decides when to remove it. No P0 experiments were deleted or committed.

## Local branch audit

Read-only snapshots include every local branch in stream-agent and acpx: exact commit, merge-base, full diffstat relative to each repository's local main, changed paths, tip large blobs and introduced-object scan. No fetch/push or acpx mutation. The following snapshot is before this report's own local documentation commit; the external `branch-audit.json` is regenerated after that commit to carry the final Plan B tip without circular self-references.

| Repository | Local branch | Commit SHA | Diff vs local main |
|---|---|---|---|
| stream-agent | codex/review-result-settlement-20261118 | `89f3a2a154362c521cc1459ea3213935fee87ec6` | 818 files changed, 3830 insertions(+), 146137 deletions(-) |
| stream-agent | codex/review-task-metadata-20261118 | `89f3a2a154362c521cc1459ea3213935fee87ec6` | 818 files changed, 3830 insertions(+), 146137 deletions(-) |
| stream-agent | experiment/pi-concurrency-p0-20261120 | `2b7cded97ab5a82ef2d40fd0b27e8c88cf4b8975` | 90 files changed, 19541 insertions(+), 368 deletions(-) |
| stream-agent | feat/engine-multiprocess-pool | `9327c4766f039fc91f8cf1b6b60fff9313751b4c` | 120 files changed, 26858 insertions(+), 368 deletions(-) |
| stream-agent | feat/execution-engine-pi | `414b09b43a7ab026b8d092020ec003a17b8324e9` | 797 files changed, 5436 insertions(+), 135013 deletions(-) |
| stream-agent | feat/frontend-handoff | `0dbda8584be53af30883aa59fa58ebafa80a368e` | 819 files changed, 3830 insertions(+), 146151 deletions(-) |
| stream-agent | feat/java-review-business | `89f3a2a154362c521cc1459ea3213935fee87ec6` | 818 files changed, 3830 insertions(+), 146137 deletions(-) |
| stream-agent | feat/phase1-generic-recovery-reconciliation | `25c2f90d82eba292dc6ee3137266130f55d54a2d` | 20 files changed, 2827 insertions(+), 41 deletions(-) |
| stream-agent | feat/phase2-tool-bridge-and-multiproxy | `036bd33910fef7716275a6343699237182755640` | 40 files changed, 5097 insertions(+), 258 deletions(-) |
| stream-agent | feat/phase3-acpx-generic-engine | `b6ab5db42bc12ac7e3fd1d333289d313bdedac60` | 52 files changed, 9621 insertions(+), 259 deletions(-) |
| stream-agent | feat/phase4-declarative-onboarding-and-sdk | `2b7cded97ab5a82ef2d40fd0b27e8c88cf4b8975` | 90 files changed, 19541 insertions(+), 368 deletions(-) |
| stream-agent | feat/review-supersession | `6d6a9b7c90b616e383144bc76cad63d4b31004fc` | 94 files changed, 20027 insertions(+), 398 deletions(-) |
| stream-agent | feat/semi-pilot | `d0deea3d7337bba86653b845af60145091f9db96` | 856 files changed, 4024 insertions(+), 149129 deletions(-) |
| stream-agent | feat/semi-ui | `243f31f2b03ca9902dfca88a442b740f48771909` | 833 files changed, 3796 insertions(+), 146361 deletions(-) |
| stream-agent | feat/unified-workspace | `89f3a2a154362c521cc1459ea3213935fee87ec6` | 818 files changed, 3830 insertions(+), 146137 deletions(-) |
| stream-agent | fix/pr-review-source-and-context | `414383efc65bb92fca3f182ff0c9824bf436b415` | 54 files changed, 21310 insertions(+), 403 deletions(-) |
| stream-agent | fix/router-agent-recovery | `89f3a2a154362c521cc1459ea3213935fee87ec6` | 818 files changed, 3830 insertions(+), 146137 deletions(-) |
| stream-agent | integration/local-unified-acceptance | `89f3a2a154362c521cc1459ea3213935fee87ec6` | 818 files changed, 3830 insertions(+), 146137 deletions(-) |
| stream-agent | integration/source-baseline-20261119 | `513825d701d29fa1d872062fb5983ca69a5e9cb3` | 21 files changed, 596 insertions(+), 877 deletions(-) |
| stream-agent | main | `ae1bc9a1dde75b1b8441086fdb4f07dba244964c` | no diff |
| stream-agent | maintenance/source-governance-20261119 | `ae1bc9a1dde75b1b8441086fdb4f07dba244964c` | no diff |
| stream-agent | ops/mac-mini-runtime | `89f3a2a154362c521cc1459ea3213935fee87ec6` | 818 files changed, 3830 insertions(+), 146137 deletions(-) |
| acpx | feat/ato-client-reliability | `4666eaa9cff154945da3d410e4930b218e7cd64c` | 52 files changed, 7244 insertions(+), 41 deletions(-) |
| acpx | main | `48c1615057ae43893f80868f81cd3ee0445eb0ae` | no diff |

All audited branches have zero introduced blobs ≥1MiB. The external audit contains full stats and every SHA, including acpx main. After actual database qualification and resolution of the frozen count issue, origin must update this report with actual final results, commit lightweight documentation locally, regenerate the branch audit and perform unchanged final host checks. Final integration into main and any push remain manual and are not executed by this task.
