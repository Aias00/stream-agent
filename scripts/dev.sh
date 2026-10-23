#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
if [[ -z "${JAVA_HOME:-}" && -d /opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home ]]; then
  export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
fi
if [[ -f .env ]]; then
  set -a
  # Local developer-owned shell configuration; never commit credentials.
  source .env
  set +a
fi
# Set this before Maven: its Java child inherits the same per-process limit.
agent_nofile_target="${AGENT_NOFILE_LIMIT:-65535}"
if [[ ! "$agent_nofile_target" =~ ^[1-9][0-9]{0,8}$ ]]; then
  echo "AGENT_NOFILE_LIMIT must be a positive integer (default 65535)." >&2
  exit 1
fi
agent_nofile_hard="$(ulimit -H -n)"
if [[ "$agent_nofile_hard" != unlimited ]] && (( agent_nofile_target > agent_nofile_hard )); then
  echo "Requested nofile $agent_nofile_target exceeds this shell's hard limit $agent_nofile_hard; start from a shell with a sufficient hard limit." >&2
  exit 1
fi
ulimit -S -n "$agent_nofile_target"
# This macOS JDK otherwise resets the inherited limit to OPEN_MAX (10240).
if [[ "$(uname -s)" == Darwin ]]; then
  export JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:+$JAVA_TOOL_OPTIONS }-XX:-MaxFDLimit"
fi
printf 'stream-agent: nofile soft=%s hard=%s\n' "$(ulimit -S -n)" "$agent_nofile_hard" >&2
# Maven builds the frontend and downloads its isolated Node toolchain under target/.
exec mvn spring-boot:run "$@"
