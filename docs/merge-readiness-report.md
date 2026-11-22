# Merge readiness — Phase1–4 plus Plan B

Status: **clean local commits and requested integration checks passed; ready for human merge review**. Plan B source commit `9327c4766f039fc91f8cf1b6b60fff9313751b4c`, P0 documentation commit `18daf75fae1298f17e54b5afacbc2739deb824d0`; separate review commit `6d6a9b7c90b616e383144bc76cad63d4b31004fc`. The final documentation commit is the tip containing this report; its exact SHA is recorded externally to avoid a circular self-reference. No push, main merge/update, live-service operation or production database read/write was performed.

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

MySQL **8.4.13** was actually tested in an existing-image disposable container with one CPU/1GiB, proven2GiB configured/actual reserve, random loopback port and independent disposable schemas. All **126 shipped migrations spanning V1..V128** applied successfully (113 SQL +13 JDBC, historical gaps V71/V73). Independently checked every version, script/type, SQL checksum and current source SHA against the exported real Flyway history; no missing/extra/duplicate migration or fabricated row.

| MySQL suite | Tests | Failures | Errors | Skipped |
|---|---:|---:|---:|---:|
| EngineHostPoolMySqlQualification |16|0|0|0|
| DeliveryReconciliationTest |12|0|0|0|
| SnapshotVirtualDiffProviderTest |4|0|0|0|

The conditional MySQL specialties actually executed; all32 cases passed. Test schemas were absent afterward, the exact owned container was removed and confirmed absent, and all four protected deployment IDs/spec hashes/start times/restart counts stayed identical. No production SQL or deployment modification occurred. Receipts: external `mysql-result-v3.json` and its SHA-pinned raw Flyway/JUnit/commands.

Two fixture guard implementation errors were corrected with separate preserved versions: Docker normalizes `OomKillDisable=false` to null at start (both mean disabled=false), and the image advertises an unbound33060 port with null binding. Ownership, caps, limits and exact loopback-only publication remained checked. The first owned fixture was independently reconciled against its full original spec with only that exact false/null difference and removed; the second cleaned itself; the third passed and cleaned itself. All failure records remain.

The original origin-authored acceptance incorrectly translated “V1..V128” into128 history rows. The old frozen verifier/contract and its rejection remain unmodified. `correction-lineage.json` explains the explicitly corrected full-goal workflow `20261121-182802-218d2298`, preserving original goals, authority, prior attempts and cumulative time. Its predicate requires the **exact shipped migration set**, not a fabricated128th row. The old workflow `20261121-180301-88beeef6` is historical unmet; no retroactive completion or identical-criteria lineage is claimed.

All raw evidence remains external. The lightweight pointer JSON binds MySQL result/history, the source migration inventory and corrected checker by SHA-256.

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

All audited branches have zero introduced blobs ≥1MiB. The external audit contains full stats and every final branch SHA, including acpx main, and is refreshed after this report commit. Plan B introduces no formatter sprawl: source changes relative to Phase4 are exactly35 necessary files, with documentation added separately.

Before manual merge/push: review the Plan B source and independent ReviewSupersession commits; decide whether to merge the separate review branch; verify local main still equals the recorded `ae1bc9a`; review the external final acceptance/branch audit and preserve the original evidence archive. Concurrency remains default off and Pi1.5.2 only. Other vendor CLI image packaging/real qualification is future work. Keep the pi-concurrency-p0 worktree until a human authorizes removal. No merge or push was performed.

## Exact successful commands

All Maven commands below ran with the explicitly supplied JAVA_HOME shown here. Commands are grouped by their actual directory; raw output, JUnit counts and source binding are in the external test-summary/check receipts.


format:

```sh
cd /Volumes/data/.stream-agent-runtime/worktrees/engine-multiprocess-pool
JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home mvn -o spotless:apply spotless:check '-DspotlessFiles=.*(AcpEngineConfiguration|AcpEngineProperties|AcpContainerEngine|EngineToolServer|RunModelProxy|EngineHostPoolConfiguration|EngineHostPoolStore|EngineHostPool|EngineHostPoolControl|EngineHostPoolDockerRuntime|EngineHostPoolSettings|PooledAcpEngine|EngineHostPoolConfigurationTest|EngineHostPoolMySqlQualification|EngineHostPoolStoreTest|EngineHostPoolTest|PooledAcpEngineTest)\.java' -Dfrontend.skip=true
```

architecture:

```sh
cd /Volumes/data/.stream-agent-runtime/worktrees/engine-multiprocess-pool
python3 scripts/check-backend-packages.py
```

bridge:

```sh
cd /Volumes/data/.stream-agent-runtime/worktrees/engine-multiprocess-pool
node --test integrations/engines/acpx-container-bridge.test.mjs
```

pool:

```sh
cd /Volumes/data/.stream-agent-runtime/worktrees/engine-multiprocess-pool
node --test integrations/engine-pool/supervisor.test.mjs integrations/engine-pool/acp-worker.test.mjs
```

backend:

```sh
cd /Volumes/data/.stream-agent-runtime/worktrees/engine-multiprocess-pool
JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home mvn -o test -Dfrontend.skip=true -Dtest=EngineHostPoolConfigurationTest,EngineHostPoolStoreTest,EngineHostPoolTest,PooledAcpEngineTest,AcpSettlementVerifierTest,AcpBridgeProtocolTest,AcpContainerEngineTest,MultiProtocolModelProxyTest,EngineToolPolicyTest,DeliveryReconciliationTest,DeclarativeContextRetentionPolicyTest,DeclarativeCapabilityScheduleTest,DeclarativeOnboardingIntegrationTest,PiProcessEngineTest -DfailIfNoTests=false
```

sdk-ts:

```sh
cd /Volumes/data/.stream-agent-runtime/worktrees/engine-multiprocess-pool/sdk/typescript
npm test
```

sdk-java:

```sh
cd /Volumes/data/.stream-agent-runtime/worktrees/engine-multiprocess-pool
JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home mvn -o -f sdk/java/pom.xml test
```

sdk-python:

```sh
cd /Volumes/data/.stream-agent-runtime/worktrees/engine-multiprocess-pool/sdk/python
python3 -m unittest discover -s tests -v
```

review:

```sh
cd /Volumes/data/stream-agent
JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home mvn -o test -Dfrontend.skip=true -Dtest=ReviewSupersessionTest
cd /Volumes/data/stream-agent
python3 scripts/check-backend-packages.py
cd /Volumes/data/stream-agent
JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home mvn -o spotless:check -Dfrontend.skip=true '-DspotlessFiles=.*(ReviewBusiness|ReviewLifecycle|ReviewSupersession|ReviewSupersessionTest)\.java'
```

Owned MySQL fixture (both JDBC environment URLs pointed only to its random loopback endpoint):

```sh
JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home mvn -o test -Dfrontend.skip=true -Dtest=EngineHostPoolMySqlQualification,DeliveryReconciliationTest,SnapshotVirtualDiffProviderTest
```
