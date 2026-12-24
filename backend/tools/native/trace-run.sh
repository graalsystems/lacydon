#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Traces under the GraalVM agent a real AOT startup DURING a command (native workstream, ADR 0107 "Native").
# Serves to record what a CI without Keycloak never runs: the AUTHENTICATED routes. The result is VERSIONED
# (backend/tools/native/metadata/<name>/) and build-native.sh passes it to native-image with trace-agent.sh's output.
#
# Usage, from build-native.sh's working folder (after its `aot` phase):
#   trace-run.sh <name> -- <command…>
# Environment: that of graal-api's startup (SERVER_PORT, GRAAL_MANAGEMENT_PORT distinct, database, Keycloak…).
# Replayed on 2026-11-07 with the workstation's dev stack and the dev smoke:
#   SERVER_PORT=8080 GRAAL_MANAGEMENT_PORT=8081 <variables of dev/compose.yaml, app profile> \
#     backend/tools/native/trace-run.sh authenticated -- \
#     env GRAAL_API_MANAGEMENT_URL=http://localhost:8081 dev/smoke/smoke.sh http://localhost:8080 --sans-k3d
# The command may fail (a red check does not prevent recording); the application must be ready.
set -euo pipefail
: "${GRAALVM_HOME:?GraalVM 25}" "${SERVER_PORT:?}" "${GRAAL_MANAGEMENT_PORT:?}"
NAME=${1:?name} && shift && [ "${1:-}" = -- ] && shift
. "$(dirname "$0")/http.sh"
OUT="$(cd "$(dirname "$0")" && pwd)/metadata/$NAME"
# The versioned trace is only REPLACED at the end of a successful pass: a failure (application never ready) would
# otherwise leave build-native.sh a truncated trace, without any authenticated route (review of 2026-11-07).
TMP=$(mktemp -d) && mkdir -p native
trap 'rm -rf "$TMP"' EXIT
"$GRAALVM_HOME/bin/java" -agentlib:native-image-agent=config-output-dir="$TMP" -Dspring.aot.enabled=true \
  -cp "out/cls:out/res:app/classes:app/lib/*" graal.systems.app.GraalApplication > "native/trace-$NAME.log" 2>&1 &
pid=$! deadline=$((SECONDS + ${TRACE_READY_SECONDS:-900}))
until [ "$(http_code 127.0.0.1 "$GRAAL_MANAGEMENT_PORT" /actuator/health/readiness 1)" = 200 ]; do
  alive "$pid" || { echo "trace $NAME: the application stopped (native/trace-$NAME.log), trace unchanged" >&2; exit 1; }
  [ "$SECONDS" -lt "$deadline" ] || { kill -KILL "$pid"; echo "trace $NAME: not ready, trace unchanged" >&2; exit 1; }
  sleep 0.5
done
rc=0; "$@" || rc=$?
kill -TERM "$pid"; wait "$pid" || true   # the agent writes when the JVM stops
[ -s "$TMP/reachability-metadata.json" ] || { echo "trace $NAME: the agent wrote nothing, trace unchanged" >&2; exit 1; }
rm -rf "$OUT" && mkdir -p "$(dirname "$OUT")" && cp -r "$TMP" "$OUT"
echo "trace $NAME: command rc=$rc, $(wc -c < "$OUT/reachability-metadata.json") bytes in $OUT"
