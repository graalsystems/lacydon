#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Sweep of the flags against the native BINARY (ADR 0107 "Native", resumption §3 line 2a): the table
# app/src/test/resources/flags/flags.tsv of FeatureFlagsContractTest, replayed flag by flag on a
# binary started with `--<flag>=false`. What the JVM proves in context, the binary must redo:
# the flag is decided AT STARTUP (the AOT context, for its part, is frozen), so nothing guarantees equivalence.
#
# Usage: flags-native.sh <log folder> -- <launcher…>
#   The launcher starts the binary with the SERVER_PORT/GRAAL_MANAGEMENT_PORT received and the added arguments
#   (`exec "$BIN" "$@"`), against an ALREADY migrated database and the dev Keycloak (the platform-admin token comes from
#   `admin/graal-seed`, as in dev/smoke/smoke.sh; GRAAL_DEV_ENV designates the dev/.env that carries its secret).
# Lines run: the operations under the platform-admin machine token (tenant graal-admin) and, for EACH flag,
# the refusal of anonymous (401). The "A" lines (the harness runs them with a user of its test tenant) are
# run with a platform-admin USER token (password grant on admin/graal-ui: dev/keycloak/bootstrap.sh
# --direct-grants, PLATFORM_ADMIN_PASSWORD in GRAAL_DEV_ENV); without it, skipped and counted. The "port" lines
# (the harness calls the port in Java) are read in the startup decision: `… ports in 501 feature_disabled
# {<port>=<feature>, …}` for a GENERATED stub, `Hand-written stubs kept … {<port>=<feature>}` for a
# @RuntimeFlagFallback (RuntimeFlagGate) — the stub is in place, under that feature; the call itself is not run.
# Measured on 2026-11-08 (OWN stack, ADR 0107 "Full test bench"): native 51 ok / 5 reds / 0 skipped, A and port
# included; the JVM, same jar and same stack: the same 5 reds (the c7-* lines below).
#
# ⚠️ Five lines target rows that FullContext creates in the database (`c7-infra`, `c7-project-admin`, `c7-tenant-a`):
# outside the harness they return 404, 201 or 200 instead of 501 (kubernetes-core, public-ips, baremetal-k8s,
# kubernetes-scheduler, s3-project-blob-storage). The verdict that counts is therefore PARITY: the same script,
# same database, with the jar as launcher (`java -jar app/target/graal-api.jar "$@"`); a native gap is a
# line green on the JVM and red here. Measured on 2026-11-07: native 40 ok / 7 reds / 9 skipped; the 5 lines
# above IDENTICALLY red on the JVM; the other 2 (iam.domain, iam.jdbc-iam-storage: the binary did not
# start, AOP proxy of the RoleManagerInputPort stub not declared) green on the JVM → fixed
# (RuntimeFlagIndexAotProcessor#registerStubHints).
set -uo pipefail
LOGS=${1:?log folder} && shift && [ "${1:-}" = -- ] && shift
[ $# -gt 0 ] || { echo "missing launcher" >&2; exit 2; }
HERE="$(cd "$(dirname "$0")" && pwd)"
. "$HERE/http.sh"
. "$HERE/../../../dev/lib/common.sh"
TSV=${FLAGS_TSV:-$HERE/../../app/src/test/resources/flags/flags.tsv}
[ -f "$TSV" ] || { echo "flags table missing: $TSV" >&2; exit 2; }
export SERVER_PORT=${FLAGS_PORT:-18290} GRAAL_MANAGEMENT_PORT=${FLAGS_MANAGEMENT_PORT:-18291}
READY=${FLAGS_READY_SECONDS:-60}
mkdir -p "$LOGS"
token() { client_credentials_token admin graal-seed "$(env_get GRAAL_SEED_CLIENT_SECRET)"; }
[ -n "$(token)" ] || { echo "no platform-admin token (GRAAL_DEV_ENV, dev/keycloak/bootstrap.sh)" >&2; exit 2; }
user() { local password; password="$(env_get PLATFORM_ADMIN_PASSWORD)"; [ -n "$password" ] && user_token admin graal-ui platform-admin "$password"; }
USER_OK=0; [ -n "$(user)" ] && USER_OK=1

PASSES=0 FAILURE_COUNT=0 SKIPPED=0
observe() { # operation → observation normalized like FeatureFlagsContractTest#call
  local op=$1 label method path type body code out tok who=''
  case "$op" in 'A '*) who='A '; op=${op#A } ;; esac
  label=${op%% | *}; method=${label%% *}; path=${label#* }
  IFS='|' read -r _ type body <<<"$op"
  type=$(sed 's/^ *//; s/ *$//' <<<"$type"); body=$(sed 's/^ *//; s/ *$//' <<<"$body")
  if [ -n "$who" ]; then tok=$(user); else tok=$(token); fi
  out="$LOGS/body.txt"
  local args=(-s -m 30 -o "$out" -w '%{http_code}' -X "$method" -H "Authorization: Bearer $tok" -H 'X-Tenant: graal-admin' -H 'Accept: */*')
  if [ -n "$type" ] && [ "$type" = multipart/form-data ]; then
    args+=(-F "${body%%=*}=${body#*=};type=application/json;filename=${body%%=*}.json")
  elif [ -n "$type" ]; then
    args+=(-H "Content-Type: $type" --data-raw "$body")
  fi
  code=$(curl --noproxy '*' "${args[@]}" "http://127.0.0.1:$SERVER_PORT$path" || true)
  if [ "$code" = 501 ] && grep -q '"feature_disabled"' "$out"; then
    printf '501 %s%s (%s)' "$who" "$label" "$(grep -o "The feature '[^']*' is not enabled" "$out" | head -1 | sed "s/^The feature '//; s/' is not enabled\$//")"
  else
    printf 'off, %s%s -> %s' "$who" "$label" "${code:-?}"
  fi
}

port_stub() { # port → "501 port <Simple> (<feature>)", read in the startup decision
  local port=$1 feature
  feature=$(grep -oE "(Decided at startup|Hand-written stubs) .*" "$2" | grep -m1 -oE "[{ ]$port=[^,}]+" | sed 's/^.*=//')
  if [ -n "$feature" ]; then printf '501 port %s (%s)' "${port##*.}" "$feature"; else printf 'off, port %s without stub' "${port##*.}"; fi
}

while IFS=$'\t' read -r flag op expected _; do
  case "$flag" in ''|'#'*) continue ;; esac
  case "$op" in 'A '*) [ "$USER_OK" = 1 ] || { SKIPPED=$((SKIPPED + 1)); printf 'skipped\t%s\tA (no platform-admin user token)\n' "$flag"; continue; } ;; esac
  log="$LOGS/$flag.log"
  "$@" "--$flag=false" > "$log" 2>&1 &
  pid=$! t0=$SECONDS ready=0
  while [ $((SECONDS - t0)) -lt "$READY" ] && alive "$pid"; do
    [ "$(http_code 127.0.0.1 "$GRAAL_MANAGEMENT_PORT" /actuator/health/readiness 1)" = 200 ] && { ready=1; break; }
    sleep 0.2
  done
  if [ "$ready" = 1 ]; then
    anon=$(http_code 127.0.0.1 "$SERVER_PORT" /api/v1/tenants)
    if [ "$anon" != 401 ]; then observed="SECURITY BREACH: anonymous $anon"
    elif [ "${op%% *}" = port ]; then observed=$(port_stub "${op#port }" "$log")
    else observed=$(observe "$op"); fi
  else
    observed="does not start"
  fi
  kill -TERM "$pid" 2>/dev/null; wait "$pid" 2>/dev/null
  if [ "$observed" = "$expected" ]; then
    PASSES=$((PASSES + 1)); printf 'ok\t%s\t%s\n' "$flag" "$observed"
  else
    FAILURE_COUNT=$((FAILURE_COUNT + 1)); printf 'FAIL\t%s\t%s (expected %s; %s)\n' "$flag" "$observed" "$expected" "$log"
  fi
done < "$TSV"

echo "NATIVE FLAGS: $PASSES ok, $FAILURE_COUNT failure(s), $SKIPPED skipped (A lines without a user token)"
exit $((FAILURE_COUNT > 0))
