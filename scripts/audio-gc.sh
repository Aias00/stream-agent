#!/usr/bin/env bash
set -euo pipefail
if [[ $# == 0 || ${1:-} == --help ]]; then
  cat <<'USAGE'
Offline audio retirement. No application configuration or database rows are changed.

plan --backend local|s3 --connection-file PRIVATE.properties \
  --audio-dir /local/audio OR --storage-file PRIVATE-S3.properties \
  --writers-stopped true --storage-exclusive true --report /private/new-plan.json

apply --backend local|s3 --connection-file PRIVATE.properties \
  --audio-dir /local/audio OR --storage-file PRIVATE-S3.properties \
  --writers-stopped true --storage-exclusive true --plan-file /private/plan.json \
  --expected-sha256 TRUSTED_PLAN_SHA256 --work-dir /private/new-quarantine \
  --report /private/new-result.json

Plans expire after one hour. Default age is 7 days, minimum 1 day (--min-age-ms).
Every candidate is copied and verified before any removal. Work directories and
journals remain for review/manual recovery; this command never purges quarantine.
S3 uses conditional current-object deletion; old versions may remain billable.
The namespace must belong exclusively to this database; stop every writer/GC.
See docs/audio-gc.md before use, including independent backup requirements.
USAGE
  exit 0
fi
gc_root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
gc_jar="${AGENT_AUDIO_GC_JAR:-$gc_root/target/stream-agent-0.1.0-SNAPSHOT.jar}"
gc_java=java
if [[ -n ${JAVA_HOME:-} ]]; then gc_java="$JAVA_HOME/bin/java"; fi
if [[ ! -f "$gc_jar" ]]; then printf '%s\n' 'Build the application JAR or set AGENT_AUDIO_GC_JAR.' >&2; exit 2; fi
exec "$gc_java" -Xmx512m -Dloader.main=org.streamagent.infrastructure.recovery.AudioGc -cp "$gc_jar" org.springframework.boot.loader.launch.PropertiesLauncher "$@"
