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
# Maven builds the frontend and downloads its isolated Node toolchain under target/.
exec mvn spring-boot:run "$@"
