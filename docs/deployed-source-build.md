# Deployed source reconstruction

This branch reconstructs the gateway (`java`) and runtime packages observed on 2026-11-19. It does not switch a running service. The independently verified source was locally fast-forwarded into main and tagged `deployed-baseline-20261119` at `513825d`; later maintenance commits are not deployed by that fact.

The normal development sources include two dependency repairs: the authenticated Pi observation read projection belongs to infrastructure, and browser transport policy is shared without a domain dependency on a gateway class. `src/roles/common/java` preserves the original deployed implementations. Each role then selects the exact role-specific source under `src/roles/<role>/java`; these compatibility assemblies preserve the deployed public descriptors and Spring annotations.

Build a complete role package from a fresh directory:

```sh
python3 scripts/build-deployed-roles.py --role java \
  --output "$PWD/target/source-baseline/java" \
  --maven-cache "$MAVEN_REPOSITORY" --jdk21 "$JDK21" --jdk25 "$JDK25"
python3 scripts/build-deployed-roles.py --role runtime \
  --output "$PWD/target/source-baseline/runtime" \
  --maven-cache "$MAVEN_REPOSITORY" --jdk21 "$JDK21" --jdk25 "$JDK25"
```

Both builds compile every product Java source and generate the protobuf sources. They use Maven dependencies pinned by the POM and `build/deployed-dependencies.lock.json`. No deployed product class, sibling `target/classes`, or cached product overlay enters compilation. The role manifest records the original compiler boundaries: the gateway's browser-security class uses Java 25 targeting Java 21, selected historical sources omit reflective parameter metadata, and Pi process classes retain the original default debug tables. Runtime libraries are checked separately from compiler/test support dependencies.

The standalone frontend is built with its own lockfile:

```sh
npm --prefix frontend ci --offline --ignore-scripts
npm --prefix frontend run build
python3 scripts/check-backend-packages.py
```

The current Nginx frontend is a standalone Arco build. Older executable JavaScript/CSS embedded in the backend JAR is preserved byte for byte under `src/roles/common/resources`, with private per-file provenance outside Git. `build/legacy-frontend-sources.json` and `scripts/build-legacy-frontend-resources.py` regenerate qualified entries from pinned Git history and source overlays during each role build. Seven source profiles regenerate all 46 inherited generated resources, including the old CSS and both sides of the Java business adapter/execution-entry additions. Complete emitted bytes must match independently; generated files are never used as compilation inputs. The original pre-execution Java review source also matches its frozen historical source hash. The earlier shared CSS is reconstructed by removing later authored additions; its original file formatting is not claimed. The profiles do not claim exact historical TypeScript/CSS file identity beyond independently matched source hashes.

The independent comparison covers every JAR entry. Application classes are compared with their instructions, bootstrap arguments, annotations, reflective parameters, exceptions and stack frames intact; only source/line/local-variable debug tables and unordered member tables are normalized. All file resources and all nested runtime libraries must match exactly. A byte-identical whole-JAR claim is not made. The current build POM is intentionally embedded instead of the historical POM.

V102–V126 source files retain the installed checksums. No old migration is rewritten. Local regression fixtures use H2, a disposable MySQL database container, and fake loopback model/tool servers. They do not constitute production business acceptance. Live configuration values, credentials, database contents, private logs, and configuration fingerprints remain outside Git.

All original worktrees, deployment candidate copies, source snapshots and task lineage remain available. This document is a build recipe and scope statement, not evidence that a baseline commit, main integration, tag, deployment, or the total convergence task is complete. The external baseline and verification receipts carry those actual statuses.
