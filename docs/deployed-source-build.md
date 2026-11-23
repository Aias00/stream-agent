# Deployed role source builds

Current selection is audited in [deployed-role-assembly-alignment.md](deployed-role-assembly-alignment.md). The original reconstruction remains historical provenance; current builds no longer claim historical product bytecode equivalence. Both roles compile canonical engines and shared package policies. Only the gateway trusted HTTP browser transport adapter remains active; runtime failure classification is aligned into canonical diagnostics. Building does not deploy.

This build path originated in reconstruction of the gateway (`java`) and runtime packages observed on 2026-11-19. It does not switch a running service. The independently verified source was locally fast-forwarded into main and tagged `deployed-baseline-20261119` at `513825d`; later maintenance commits are not deployed by that fact.

The normal development sources include two dependency repairs: the authenticated Pi observation read projection belongs to infrastructure, and browser transport policy is shared without a domain dependency on a gateway class. Obsolete common Java copies are retired. The manifest selects the audited gateway adapter; runtime uses canonical sources. Retired overrides remain versioned at 679482e and their originating commits.

Build a complete role package from a fresh directory:

```sh
export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
# The builder takes Homebrew installation prefixes, separately from JAVA_HOME.
JDK21=/opt/homebrew/opt/openjdk@21
JDK25=/opt/homebrew/opt/openjdk@25
python3 scripts/build-deployed-roles.py --role java \
  --output "$PWD/target/source-baseline/java" \
  --maven-cache "$MAVEN_REPOSITORY" --jdk21 "$JDK21" --jdk25 "$JDK25"
python3 scripts/build-deployed-roles.py --role runtime \
  --output "$PWD/target/source-baseline/runtime" \
  --maven-cache "$MAVEN_REPOSITORY" --jdk21 "$JDK21" --jdk25 "$JDK25"
```

Both builds compile every product Java source and generate the protobuf sources. They use Maven dependencies pinned by the POM and `build/deployed-dependencies.lock.json`. No deployed product class, sibling `target/classes`, or cached product overlay enters compilation. The role manifest records the original compiler boundaries: the gateway's browser-security class uses Java 25 targeting Java 21, selected historical sources omit reflective parameter metadata, and Pi process classes now use the canonical Maven compilation boundary. Runtime libraries are checked separately from compiler/test support dependencies.

The standalone frontend is built with its own lockfile:

```sh
npm --prefix frontend ci --offline --ignore-scripts
npm --prefix frontend run build
python3 scripts/check-backend-packages.py
```

The current Nginx frontend is a standalone Arco build. Older executable JavaScript/CSS embedded in the backend JAR is preserved byte for byte under `src/roles/common/resources`, with private per-file provenance outside Git. `build/legacy-frontend-sources.json` and `scripts/build-legacy-frontend-resources.py` regenerate qualified entries from pinned Git history and source overlays during each role build. Seven source profiles regenerate all 46 inherited generated resources, including the old CSS and both sides of the Java business adapter/execution-entry additions. Complete emitted bytes must match independently; generated files are never used as compilation inputs. The original pre-execution Java review source also matches its frozen historical source hash. The earlier shared CSS is reconstructed by removing later authored additions; its original file formatting is not claimed. The profiles do not claim exact historical TypeScript/CSS file identity beyond independently matched source hashes.

The historical independent reconstruction comparison covered every JAR entry, retaining application instructions, bootstrap arguments, annotations, reflective parameters, exceptions and stack frames; only debug tables and unordered member tables were normalized. Current alignment instead qualifies the selected current sources, exact pinned runtime libraries, reconstructed static resources and regressions on the actual assembled classes. It does not assert historical product bytecode equivalence or a byte-identical whole JAR. The current build POM is intentionally embedded instead of the historical POM.

V102–V126 source files retain the installed checksums. No old migration is rewritten. The historical reconstruction used H2, a disposable MySQL database container, and fake loopback model/tool servers. Current alignment uses only local fake/mock/H2 regressions and does not access any container. They do not constitute production business acceptance. Live configuration values, credentials, database contents, private logs, and configuration fingerprints remain outside Git.

Historical reconstruction receipts record the original worktree, deployment candidate, source snapshot and task lineage; this recipe does not revalidate availability of those old paths. This document is a build recipe and scope statement, not evidence that a baseline commit, main integration, tag, deployment, or the total convergence task is complete. The external baseline and verification receipts carry those actual statuses.
