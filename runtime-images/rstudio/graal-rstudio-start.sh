#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Starts RStudio Server as single-user non-root (run-orchestrator.md §4.2).
# rserver runs under the current uid (10001); without root it cannot change identity,
# so --server-user must be the current user and the R session runs under the same
# uid. No write outside /tmp and HOME.
#
# Never --auth-none (ADR 0028): the login requires the derived credential that graal-api sets
# in GRAAL_TOOL_CREDENTIAL, checked by graal-auth-helper. Without it, rserver does not start.
set -euo pipefail

credential="${GRAAL_TOOL_CREDENTIAL:-}"
if [[ ${#credential} -lt 32 ]]; then
  echo "graal-rstudio-start: GRAAL_TOOL_CREDENTIAL missing or too short, refusing to start without authentication" >&2
  exit 64
fi
for arg in "$@"; do
  if [[ "$arg" == --auth-* ]]; then
    echo "graal-rstudio-start: authentication option rejected ($arg)" >&2
    exit 64
  fi
done

run=/tmp/rstudio-server
mkdir -p "$run/db"
# The credential goes into a file readable by this uid only, then leaves the environment: the R
# session (Sys.getenv, Terminal) does not inherit it by mistake. graal-auth-helper reads this file.
(umask 077; printf '%s' "$credential" > "$run/credential")
unset GRAAL_TOOL_CREDENTIAL credential
if [[ ! -s "$run/secure-cookie-key" ]]; then
  # Cookie signing key, specific to the pod, never printed.
  (umask 077; od -An -N32 -tx1 /dev/urandom | tr -d ' \n' > "$run/secure-cookie-key")
fi

exec /usr/lib/rstudio-server/bin/rserver \
  --server-daemonize=0 \
  --auth-none=0 \
  --auth-pam-helper-path=/usr/local/bin/graal-auth-helper \
  --auth-encrypt-password=0 \
  --auth-sign-in-throttle-seconds=0 \
  --auth-cookies-force-secure="${RSTUDIO_SECURE_COOKIES:-0}" \
  --server-user="$(id -un)" \
  --www-address="${RSTUDIO_WWW_ADDRESS:-127.0.0.1}" \
  --www-port="${RSTUDIO_WWW_PORT:-8787}" \
  --server-data-dir="$run" \
  --server-pid-file="$run/rserver.pid" \
  --secure-cookie-key-file="$run/secure-cookie-key" \
  --database-config-file=/etc/rstudio/database.conf \
  "$@"
