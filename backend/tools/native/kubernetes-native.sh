#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Proof of the native BINARY's Kubernetes client (resumption §3 line 2b): the binary's API (already started, $API)
# registers a kubeconfig infrastructure towards k3d-graal-rt (SA graal:graal-api, namespace graal-run),
# checks its permissions (SelfSubjectAccessReview), reads its capacity (nodes), launches a real bash run and follows it
# to the final state (RunEventWatcher), then deletes project and infrastructure. Tenant graal-admin,
# graal-seed token. No secret displayed: kubeconfig written by write_sa_kubeconfig_lib (600, outside the repository).
#
# Prerequisites: the binary (or the jar, for parity) started on $API against the dev Keycloak, as for
# flags-native.sh; GRAAL_DEV_ENV = the dev/.env that carries GRAAL_SEED_CLIENT_SECRET; on the cluster ($K8S_CONTEXT):
# dev/k3d/manifests/ UP TO DATE (the graal-rt Role predated `get serviceaccounts`: K1 as 400
# KUBECONFIG_INSUFFICIENT_RIGHTS), the toolbox:3.21 and pause:3.6 images imported (`k3d image import -c graal-rt …`),
# and a node without `disk-pressure` (otherwise the pod stays Pending and K7 fails: workstation Docker disk at 94 %,
# 2026-11-07).
# K8 (run log, archived by RunLogArchiver) requires the OBJECT STORAGE of the graal-admin tenant, which the Liquibase
# seed does not set up: `POST /api/v1/tenants/graal-admin/storage` (graal-seed token) once, otherwise 400
# TENANT_CONFIGURATION_ERROR — on the JVM too (2026-11-07). Green on 2026-11-08 with it (ADR 0107, round 28).
# Timeouts: CALL_TIMEOUT (60 s per call), RUN_SECONDS (300 s for the run's final state).
set -uo pipefail
API=${API:-http://127.0.0.1:18290}
. "$(cd "$(dirname "$0")" && pwd)/../../../dev/lib/common.sh"
CTX=${K8S_CONTEXT:-k3d-graal-rt} T=graal-admin
TOK=$(client_credentials_token admin graal-seed "$(env_get GRAAL_SEED_CLIENT_SECRET)")
[ -n "$TOK" ] || { echo "no token"; exit 2; }
OWNER=$(jwt_payload "$TOK" | jq -r .azp)
VND() { printf 'application/vnd.graal.systems.v1.%s+json' "$1"; }
call() { # method path type [body] → code; response body in $OUT
  local args=(-s -m "${CALL_TIMEOUT:-60}" -o "$OUT" -w '%{http_code}' -X "$1" -H "Authorization: Bearer $TOK" -H "X-Tenant: $T")
  [ -n "${3:-}" ] && args+=(-H "Accept: $(VND "$3")")
  [ -n "${4:-}" ] && args+=(-H "Content-Type: $(VND "$3")" --data-binary "$4")
  curl --noproxy '*' "${args[@]}" "$API/api/v1$2"
}
OUT=$(mktemp) KC=$(mktemp)
FAILURE_COUNT=0
v() { if [ "$2" = 0 ]; then echo "ok    $1 · $3"; else echo "FAIL  $1 · $3"; FAILURE_COUNT=$((FAILURE_COUNT + 1)); fi; }
trap 'rm -f "$OUT" "$KC"' EXIT

write_sa_kubeconfig_lib "$CTX" "$KC" || { echo "cannot build the SA kubeconfig"; exit 2; }
B64="base64:$(base64 -w0 < "$KC")"
SECRET_OR_NAME="native-k8s-$(date +%s)"
body=$(jq -nc --arg n "$SECRET_OR_NAME" --arg k "$B64" '{name:$n, type:"private", country:"fr", location:"k3d-graal-rt",
  description:"Kubernetes client proof of the native binary (deleted at the end)",
  target:{type:"kubernetes", mode:"kubeconfig", kubeconfig:$k, namespace:"graal-run"},
  allowed_instance_types:["Standard_Development_D0_v1"]}')
c=$(call POST /infrastructures infrastructure "$body"); unset body B64
INFRA=$(jq -r '.id // empty' "$OUT" 2>/dev/null)
v K1.infrastructure "$([ -n "$INFRA" ]; echo $?)" "POST /infrastructures → $c ${INFRA:-$(head -c 300 "$OUT")}"
PROJECT="" JOB=""
if [ -n "$INFRA" ]; then
  c=$(call POST "/infrastructures/$INFRA/check" "")
  v K2.rights "$([ "$c" = 200 ] && [ "$(jq -r .ready "$OUT")" = true ]; echo $?)" "check → $c, ready=$(jq -r .ready "$OUT" 2>/dev/null), $(jq -r '[.checks[]? | select(.allowed)] | length' "$OUT" 2>/dev/null)/$(jq -r '.checks | length' "$OUT" 2>/dev/null) permissions granted"
  c=$(call GET "/infrastructures/$INFRA/capacity" "")
  v K3.capacite "$([ "$c" = 200 ]; echo $?)" "capacity → $c $(head -c 200 "$OUT" | tr '\n' ' ')"
  c=$(call POST /projects project "$(jq -nc --arg n "$SECRET_OR_NAME" --arg o "$OWNER" '{name:$n, description:"native proof", owner:$o}')")
  PROJECT=$(jq -r '.id // empty' "$OUT" 2>/dev/null)
  v K4.project "$([ -n "$PROJECT" ]; echo $?)" "POST /projects → $c"
fi
if [ -n "$PROJECT" ]; then
  c=$(call POST "/projects/$PROJECT/jobs" job "$(jq -nc --arg o "$OWNER" '{name:"native_bash", description:"native proof", owner:$o,
    timeout_seconds:600, max_retries:0, parameters:[], options:{type:"bash", instance_type:"Standard_Development_D0_v1",
    lines:["echo \"graal native : pod $(hostname)\"", "echo GRAAL_RUN_RESULTS {\\\"native\\\": 1}"]}}')")
  JOB=$(jq -r '.id // empty' "$OUT" 2>/dev/null)
  v K5.job "$([ -n "$JOB" ]; echo $?)" "POST jobs → $c $( [ -z "$JOB" ] && head -c 300 "$OUT")"
fi
if [ -n "$JOB" ]; then
  t0=$SECONDS
  c=$(call POST "/jobs/$JOB/runs" jobrun "$(jq -nc --arg i "$INFRA" --arg o "$OWNER" '{name:"native", infrastructure_id:$i, owner:$o}')")
  RUN=$(jq -r '.id // empty' "$OUT" 2>/dev/null)
  v K6.launch "$([ -n "$RUN" ]; echo $?)" "POST runs → $c $( [ -z "$RUN" ] && head -c 300 "$OUT")"
  st=""
  while [ -n "$RUN" ] && [ $((SECONDS - t0)) -lt ${RUN_SECONDS:-300} ]; do
    call GET "/jobs/$JOB/runs/$RUN" jobrun >/dev/null; st=$(jq -r .status "$OUT")
    case "$st" in complete|completed|failed|cancelled|canceled) break ;; esac; sleep 3
  done
  # The DECLARED results (GRAAL_RUN_RESULTS line) read back by the watcher at the end of the Job: the JVM returns them.
  v K7.run "$({ [ "$st" = complete ] || [ "$st" = completed ]; } && [ "$(jq -c '.metadata.results.native // empty' "$OUT")" = 1 ]; echo $?)" "run $RUN → $st en $((SECONDS - t0)) s, results $(jq -c '.metadata.results // null' "$OUT")"
  c=$(call GET "/jobs/$JOB/runs/$RUN/logs" "")
  v K8.journal "$(grep -q 'graal native' "$OUT"; echo $?)" "logs → $c $(grep -o 'graal native[^"\\]*' "$OUT" | head -1)"
  if [ "$st" != complete ] && [ "$st" != completed ]; then
    kubectl --context $CTX -n graal-run get jobs,pods -o wide 2>&1 | head -10
    kubectl --context $CTX -n graal-run get events --sort-by=.lastTimestamp 2>&1 | tail -12 | cut -c1-220
  fi
fi
# A second template: one-off `docker` job (platform image, command), without library or storage.
if [ -n "$PROJECT" ] && [ -n "$INFRA" ]; then
  c=$(call POST "/projects/$PROJECT/jobs" job "$(jq -nc --arg o "$OWNER" '{name:"native_docker", description:"native proof", owner:$o,
    timeout_seconds:600, max_retries:0, parameters:[], options:{type:"docker", instance_type:"Standard_Development_D0_v1",
    image:"registry.example.com/graal-runtime/toolbox:3.21", command:"echo graal native docker"}}')")
  JOB2=$(jq -r '.id // empty' "$OUT" 2>/dev/null) st2="" RUN2=""
  if [ -n "$JOB2" ]; then
    t0=$SECONDS
    call POST "/jobs/$JOB2/runs" jobrun "$(jq -nc --arg i "$INFRA" --arg o "$OWNER" '{name:"native-docker", infrastructure_id:$i, owner:$o}')" >/dev/null
    RUN2=$(jq -r '.id // empty' "$OUT" 2>/dev/null)
    while [ -n "$RUN2" ] && [ $((SECONDS - t0)) -lt ${RUN_SECONDS:-300} ]; do
      call GET "/jobs/$JOB2/runs/$RUN2" jobrun >/dev/null; st2=$(jq -r .status "$OUT")
      case "$st2" in complete|completed|failed|cancelled|canceled) break ;; esac; sleep 3
    done
  fi
  v K11.run-docker "$([ "$st2" = complete ] || [ "$st2" = completed ]; echo $?)" "job $c, run ${RUN2:-$(head -c 200 "$OUT")} → ${st2:-?} en $((SECONDS - t0)) s"
fi
[ -n "$PROJECT" ] && { c=$(call DELETE "/projects/$PROJECT" ""); v K9.suppression-project "$([ "${c:0:1}" = 2 ]; echo $?)" "DELETE project → $c"; }
[ -n "$INFRA" ] && { c=$(call DELETE "/infrastructures/$INFRA" ""); v K10.suppression-infra "$([ "${c:0:1}" = 2 ]; echo $?)" "DELETE infrastructure → $c"; }
echo "left in graal-run: $(kubectl --context $CTX -n graal-run get jobs,pods,configmaps,secrets,networkpolicies --no-headers 2>/dev/null | grep -vc 'kube-root-ca')"
echo "NATIVE K8S: $FAILURE_COUNT red"; exit $((FAILURE_COUNT > 0))
