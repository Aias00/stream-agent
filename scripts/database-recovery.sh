#!/usr/bin/env bash
set -euo pipefail
if [[ ${1:-} == --help || $# == 0 ]]; then
  cat <<'USAGE'
Offline encrypted database and local AudioBlobs backup / quarantined restore.

backup --connection-file PRIVATE.properties --age-bin /path/to/age \
  --mysql-bin-dir /path/to/mysql/bin --recipient age1PUBLIC \
  --writers-stopped true --audio-dir /path/to/audio --output /private/backup.age

restore --connection-file PRIVATE.properties --age-bin /path/to/age \
  --mysql-bin-dir /path/to/mysql/bin --identity-file /private/age-identity.txt \
  --archive /private/backup.age --expected-sha256 TRUSTED_CATALOG_SHA256 \
  --target-database agent_restore_UNIQUE --audio-target /private/new-audio

Requires Java 21, matching MySQL client tools, age, a current schema and private
files/directories. Stop every writer and audio GC before backup. The digest must
come from a trusted receipt, not be calculated from an untrusted downloaded file.
Restore never overwrites an existing database/audio directory or activates apps.
See docs/database-recovery.md for grants, isolation, limitations and reconciliation.
USAGE
  exit 0
fi
recovery_root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
recovery_jar="${AGENT_RECOVERY_JAR:-$recovery_root/target/stream-agent-0.1.0-SNAPSHOT.jar}"
recovery_java=java
if [[ -n ${JAVA_HOME:-} ]]; then recovery_java="$JAVA_HOME/bin/java"; fi
if [[ ! -f "$recovery_jar" ]]; then printf '%s\n' 'Build the application JAR or set AGENT_RECOVERY_JAR.' >&2; exit 2; fi
exec "$recovery_java" -Xmx512m -Dloader.main=org.streamagent.infrastructure.recovery.DatabaseRecovery -cp "$recovery_jar" org.springframework.boot.loader.launch.PropertiesLauncher "$@"
