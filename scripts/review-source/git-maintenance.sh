#!/bin/sh
set -eu
# Deploy only together with the reviewed JAR and a Linux/aarch64 helper built
# from git-supervisor.c using the existing toolchain. No setsid double wrapper.
export GIT_EXEC_PATH=/private/pr-recovery/git-core
export GIT_SSL_CAINFO=/private/pr-recovery/tools/etc/ssl/certs/ca-certificates.crt
budget=$1
cache=$2
shift 2
exec /private/pr-recovery/git-supervisor "$budget" "$cache" --cache-owner -- \
 /private/pr-recovery/tools/lib/ld-linux-aarch64.so.1 \
 --library-path /private/pr-recovery/tools/lib/aarch64-linux-gnu \
 /private/pr-recovery/tools/usr/bin/git "$@"
