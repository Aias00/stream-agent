#!/usr/bin/env bash
set -euo pipefail
if [[ $# == 0 || ${1:-} == --help ]]; then
  cat <<'USAGE'
Offline audio migration, without changing application configuration or source data.

plan-upload|upload|export --connection-file PRIVATE.properties \
  --storage-file PRIVATE-S3.properties --writers-stopped true \
  --audio-dir /path/to/audio --report /private/new-report.json \
  [--max-bytes 68719476736] [--max-objects 100000] [--timeout-seconds 1800]

plan-upload verifies source files and database references without contacting S3.
upload copies every hash-named source object with conditional writes and verifies it.
export creates a new directory containing all database-referenced S3 objects.
Stop every writer and GC, keep them stopped through cutover or subsequent backup.
Files/directories and reports are never overwritten; failed exports remain partial.
Credentials use the AWS default credential chain, never command arguments.
See docs/audio-storage.md for permissions, receipts, retry and recovery limitations.
USAGE
  exit 0
fi
transfer_root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
transfer_jar="${AGENT_AUDIO_TRANSFER_JAR:-$transfer_root/target/stream-agent-0.1.0-SNAPSHOT.jar}"
transfer_java=java
if [[ -n ${JAVA_HOME:-} ]]; then transfer_java="$JAVA_HOME/bin/java"; fi
if [[ ! -f "$transfer_jar" ]]; then printf '%s\n' 'Build the application JAR or set AGENT_AUDIO_TRANSFER_JAR.' >&2; exit 2; fi
exec "$transfer_java" -Xmx512m -Dloader.main=org.streamagent.infrastructure.recovery.AudioTransfer -cp "$transfer_jar" org.springframework.boot.loader.launch.PropertiesLauncher "$@"
