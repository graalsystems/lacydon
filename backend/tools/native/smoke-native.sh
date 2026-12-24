#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke of the native BINARY (ADR 0103, condition 3; ADR 0107 "Native"): two startups on a NEW PostgreSQL database,
# each expectation CHECKED (trace-agent.sh, for its part, records statuses without judging them). Exit code ≠ 0 at
# the first red.
#
# Usage: smoke-native.sh <binary> <log folder>
# Environment: that of graal-api's startup (SPRING_R2DBC_URL of a NEW database, DISPOSABLE secrets, unreachable
# Keycloak accepted), as for trace-agent.sh. Ports: SMOKE_PORT (18190) and SMOKE_MANAGEMENT_PORT (18191) —
# DISTINCT: the management context is baked in as a child by AOT, a shared port makes startup fail.
#
# What this smoke does NOT prove: an authenticated route (no Keycloak; dev/smoke/smoke.sh against the binary did it
# by hand on 2026-11-07), the call of a 501 port stub, the Kubernetes client. It is not the context
# suite: it is the floor a CI can hold without Keycloak.
set -uo pipefail
BIN=${1:?native binary} LOGS=${2:?log folder}
. "$(dirname "$0")/http.sh"
PORT=${SMOKE_PORT:-18190} MGMT=${SMOKE_MANAGEMENT_PORT:-18191} READY=${SMOKE_READY_SECONDS:-60}
mkdir -p "$LOGS"
FAILURE_COUNT=0
ok() { printf 'ok\t%s\t%s\n' "$1" "$2"; }
ko() { printf 'FAIL\t%s\t%s\n' "$1" "$2"; FAILURE_COUNT=$((FAILURE_COUNT + 1)); }
expect() { # id expected got detail
  if [ "$2" = "$3" ]; then ok "$1" "$4 → $3"; else ko "$1" "$4 → $3 (expected_value $2)"; fi
}

PID=""
start() { # name, then the binary's arguments; sets PID, returns 1 if not ready
  local name=$1; shift
  SERVER_PORT=$PORT GRAAL_MANAGEMENT_PORT=$MGMT "$BIN" "$@" > "$LOGS/$name.log" 2>&1 &
  PID=$!
  local t0=$SECONDS code=000
  while [ $((SECONDS - t0)) -lt "$READY" ]; do
    alive "$PID" || { ko "$name.startup" "stopped before being ready ($LOGS/$name.log)"; wait "$PID"; return 1; }
    code=$(http_code 127.0.0.1 "$MGMT" /actuator/health/readiness 1)
    [ "$code" = 200 ] && { ok "$name.startup" "ready in $((SECONDS - t0)) s"; return 0; }
    sleep 0.2
  done
  ko "$name.startup" "not ready in $READY s (last code $code)"; kill -KILL "$PID"; wait "$PID"; return 1
}
stop() { # name
  kill -TERM "$PID"; wait "$PID"; local rc=$?
  # 143 = 128 + SIGTERM: a clean stop on signal, like the JVM.
  if [ "$rc" = 0 ] || [ "$rc" = 143 ]; then ok "$1.stop" "SIGTERM → $rc"; else ko "$1.stop" "SIGTERM → $rc"; fi
}

# 1. New database, default flags + doc enabled: the binary runs ALL the migrations.
if start default --graal.system.api-docs.enabled=true; then
  L="$LOGS/default.log"
  if grep -qE 'Previously run: +[1-9]' "$L" || ! grep -qE 'Previously run: +0$' "$L"; then
    ko default.migrations "the database was not new, or Liquibase did not run ($L)"
  else
    ok default.migrations "$(grep -cE 'Previously run: +0$' "$L") changelogs run on a new database"
  fi
  if grep -qE 'Decided at startup .* 0 ports in 501' "$L"; then ok default.flags "0 ports in 501"; else ko default.flags "line 'Decided at startup … 0 ports in 501' missing"; fi
  expect default.anonymous 401 "$(http_code 127.0.0.1 "$PORT" /api/v1/tenants)" "GET /api/v1/tenants without token"
  expect default.realm 200 "$(http_code 127.0.0.1 "$PORT" '/api/v1/tenants/graal-admin?attribute=realm')" "GET /tenants/graal-admin?attribute=realm"
  expect default.doc 200 "$(http_code 127.0.0.1 "$PORT" /api/v1/docs)" "GET /api/v1/docs, doc enabled"
  expect default.prometheus 200 "$(http_code 127.0.0.1 "$MGMT" /actuator/prometheus)" "GET /actuator/prometheus (management port)"
  expect default.actuator-api 401 "$(http_code 127.0.0.1 "$PORT" /actuator/prometheus)" "GET /actuator/prometheus (port de l'API)"
  stop default
fi

# 2. Same database (already migrated: skipped by fingerprint), doc and billing disabled AT STARTUP: the 501 stubs.
if start cut --graal.system.api-docs.enabled=false --graal.billing.domain.enabled=false; then
  L="$LOGS/cut.log"
  n=$(grep -oE 'Decided at startup .* ([0-9]+) ports in 501' "$L" | grep -oE '[0-9]+ ports in 501' | grep -oE '^[0-9]+')
  if [ -n "$n" ] && [ "$n" -gt 0 ]; then ok cut.bouchons "$n ports in 501 (JDK proxies created natively)"; else ko cut.bouchons "no port in 501 ($L)"; fi
  expect cut.doc 501 "$(http_code 127.0.0.1 "$PORT" /api/v1/docs)" "GET /api/v1/docs, doc disabled"
  if http_body 127.0.0.1 "$PORT" /api/v1/docs | grep -q feature_disabled; then ok cut.body "feature_disabled"; else ko cut.body "body without feature_disabled"; fi
  expect cut.anonymous 401 "$(http_code 127.0.0.1 "$PORT" /api/v1/tenants)" "GET /api/v1/tenants without token"
  stop cut
fi

if [ "$FAILURE_COUNT" -eq 0 ]; then echo "NATIVE SMOKE GREEN"; else echo "NATIVE SMOKE RED: $FAILURE_COUNT failure(s)"; fi
exit $((FAILURE_COUNT > 0))
