#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Tracing of reflection, resources and proxies by the GraalVM agent (native workstream, ADR 0107 "Native").
# Called by build-native.sh, from its working folder, after the AOT code is compiled and before native-image.
#
# Why: lifting MissingReflectionRegistrationError one native-image round (10 min) at a time does not converge —
# RESTEasy (Keycloak administration client) has no metadata in the reachability repository, and graal's functional
# routers escape the inference of Spring's AOT. The agent observes a REAL startup in AOT mode
# (same variables as AOT: a PostgreSQL database), then the proof requests, and writes what was touched.
#
# Two startups merged into native/agent: default flags + doc enabled, then doc and billing disabled (the
# 501 stubs). LIMIT: only what is exercised is recorded; a path never run here may still be missing.
#
# The designated database (SPRING_R2DBC_URL) must be NEW: the first pass then runs all the migrations under
# the agent. On an already migrated database, the fingerprint skip (ADR 0103) avoided Liquibase, and the binary died at
# its first empty database (NoSuchMethodException: liquibase…ConfiguredValueModifierFactory.<init>(), 2026-11-06); the
# first pass therefore also forces skip-when-unchanged=false, which at least makes all the changelogs be read.
# Readiness timeout (AGENT_READY_SECONDS, 2400 s): under the agent, the migrations of a new database exceed 300 s on a
# loaded workstation (measured on 2026-11-07), and 900 s with 8 CPU on `build` (2026-11-08).
set -euo pipefail
: "${GRAALVM_HOME:?GraalVM 25}"
. "$(dirname "$0")/http.sh"
PORT=${AGENT_PORT:-18090} MGMT=${AGENT_MANAGEMENT_PORT:-18091}
rm -rf native/agent native/agent-*.status && mkdir -p native/agent

run() { # $1 = pass name, then the application's arguments
  local name=$1; shift
  SERVER_PORT=$PORT GRAAL_MANAGEMENT_PORT=$MGMT "$GRAALVM_HOME/bin/java" \
    -agentlib:native-image-agent=config-merge-dir=native/agent -Dspring.aot.enabled=true \
    -cp "out/cls:out/res:app/classes:app/lib/*" graal.systems.app.GraalApplication "$@" > "native/agent-$name.log" 2>&1 &
  local pid=$! code=000 deadline=$((SECONDS + ${AGENT_READY_SECONDS:-2400}))
  while [ "$SECONDS" -lt "$deadline" ]; do
    # Not `kill -0`: a dead child stays a zombie until `wait`, and a zombie still answers kill -0.
    if ! alive "$pid"; then
      echo "agent $name: the application stopped (native/agent-$name.log)"; wait "$pid" || true
      tail -n 40 "native/agent-$name.log" >&2; return 1
    fi
    code=$(http_code 127.0.0.1 "$MGMT" /actuator/health/readiness 1)
    [ "$code" = 200 ] && break
    sleep 0.5
  done
  # In CI, the log dies with the pod's workspace: we print its end (first run on `build`, 2026-11-08, silent).
  [ "$code" = 200 ] || { kill "$pid"; echo "agent $name: not ready in ${AGENT_READY_SECONDS:-2400} s (last code $code)"
    tail -n 40 "native/agent-$name.log" >&2; return 1; }
  # The proof requests: statuses in native/agent-<pass>.status (a separate file: the application writes its
  # log without O_APPEND and would overwrite appended lines), recorded, not checked here.
  : > "native/agent-$name.status"
  for path in /api/v1/docs /api/v1/docs/ /api/v1/tenants /api/v1/tenants/graal-admin?attribute=realm \
              /api/v1/runtimes /api/v1/invoices /api/v1/edge/keys; do
    printf '%s %s\n' "$(http_code 127.0.0.1 "$PORT" "$path")" "$path" \
      >> "native/agent-$name.status"
  done
  for path in /actuator/health /actuator/health/liveness /actuator/prometheus; do
    http_code 127.0.0.1 "$MGMT" "$path" >/dev/null
  done
  kill -TERM "$pid"; wait "$pid" || true   # the agent writes when the JVM stops
}

run defaut --graal.system.api-docs.enabled=true --graal.liquibase.skip-when-unchanged=false
# The NEW database is checked, not assumed: each changelog must have run everything ("Previously run: 0").
# Liquibase aligns the value ("Previously run:               0"): hence the ` +`.
if grep -qE 'Previously run: +[1-9]' native/agent-defaut.log || ! grep -qE 'Previously run: +0$' native/agent-defaut.log; then
  echo "agent: the database of SPRING_R2DBC_URL is not NEW (Liquibase did not run everything, native/agent-defaut.log)." >&2
  echo "       The agent would not have seen the migrations: the binary would die on an empty database. Create a new one." >&2
  exit 1
fi
run cut --graal.system.api-docs.enabled=false --graal.billing.domain.enabled=false
echo "agent : $(ls native/agent | paste -sd' ')"
