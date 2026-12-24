#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Proof of the `dlt` job type (ADR 0110) on the native BINARY (ADR 0107, "Extended test bench", 2026-11-09), same setup
# as kubernetes-native.sh: the binary's API (already started, $API) registers a kubeconfig infrastructure towards
# $K8S_CONTEXT (SA graal-api, namespace graal-run), a project, an `http` connection to https://github.com (the clone's
# network egress, ADR 0110 §4; pinned to the address resolved by the workstation, k3d not having Cilium), then a dlt job
# pulled from a PUBLIC git repository: dlt-hub/dlt at the tag of the version of
# the platform's dlt image (1.29.1), file `fruitshop_pipeline.py` — an offline pipeline into DuckDB shipped
# with dlt. `python_path: docs`: without it, `$REPO` at the head of PYTHONPATH would make the dlt of the repository's
# SOURCES be imported instead of the image's. Expected values measured in the image: customers 13, inventory 6,
# inventory_categories 3 (child table), purchases 100.
# Checks: run `complete`, GRAAL_RUN_RESULTS (type dlt, status success, rows per table), measures (dlt.rows_loaded
# = 122), report (one step per table and per phase), log; then project and infrastructure deleted.
#
# Prerequisites: those of kubernetes-native.sh (binary started against the test bench's Keycloak, GRAAL_DEV_ENV,
# manifests of dev/k3d/ applied, toolbox:3.21 and pause:3.6 imported), plus the dlt image imported into the node and
# named by GRAAL_RUNTIME_IMAGE_DLT at the binary's startup, graal-admin's object storage set up (K8 of
# kubernetes-native.sh), and an Internet egress from the node to github.com:443.
set -uo pipefail
API=${API:-http://127.0.0.1:18290}
. "$(cd "$(dirname "$0")" && pwd)/../../../dev/lib/common.sh"
CTX=${K8S_CONTEXT:-k3d-graal-native} T=graal-admin
REPOSITORY=${DLT_REPOSITORY:-https://github.com/dlt-hub/dlt} REVISION=${DLT_REVISION:-1.29.1}
TOK=$(client_credentials_token admin graal-seed "$(env_get GRAAL_SEED_CLIENT_SECRET)")
[ -n "$TOK" ] || { echo "no token"; exit 2; }
OWNER=$(jwt_payload "$TOK" | jq -r .azp)
VND() { printf 'application/vnd.graal.systems.v1.%s+json' "$1"; }
call() { # method path type [body] → code; response body in $OUT. Type "json": application/json.
  local args=(-s -m "${CALL_TIMEOUT:-60}" -o "$OUT" -w '%{http_code}' -X "$1" -H "Authorization: Bearer $TOK" -H "X-Tenant: $T")
  local ct; ct=$([ "${3:-}" = json ] && echo application/json || VND "${3:-}")
  [ -n "${3:-}" ] && args+=(-H "Accept: $ct")
  [ -n "${4:-}" ] && args+=(-H "Content-Type: $ct" --data-binary "$4")
  curl --noproxy '*' "${args[@]}" "$API/api/v1$2"
}
OUT=$(mktemp) KC=$(mktemp)
FAILURE_COUNT=0
v() { if [ "$2" = 0 ]; then echo "ok    $1 · $3"; else echo "FAIL  $1 · $3"; FAILURE_COUNT=$((FAILURE_COUNT + 1)); fi; }
trap 'rm -f "$OUT" "$KC"' EXIT

write_sa_kubeconfig_lib "$CTX" "$KC" || { echo "cannot build the SA kubeconfig"; exit 2; }
B64="base64:$(base64 -w0 < "$KC")"
SECRET_OR_NAME="native-dlt-$(date +%s)"
body=$(jq -nc --arg n "$SECRET_OR_NAME" --arg k "$B64" '{name:$n, type:"private", country:"fr", location:"k3d",
  description:"dlt proof of the native binary (deleted at the end)",
  target:{type:"kubernetes", mode:"kubeconfig", kubeconfig:$k, namespace:"graal-run"},
  allowed_instance_types:["Standard_Development_D0_v1"]}')
c=$(call POST /infrastructures infrastructure "$body"); unset body B64
INFRA=$(jq -r '.id // empty' "$OUT" 2>/dev/null)
v D1.infrastructure "$([ -n "$INFRA" ]; echo $?)" "POST /infrastructures → $c"
PROJECT="" CONN="" JOB="" RUN="" st=""
if [ -n "$INFRA" ]; then
  c=$(call POST /projects project "$(jq -nc --arg n "$SECRET_OR_NAME" --arg o "$OWNER" '{name:$n, description:"proof dlt native", owner:$o}')")
  PROJECT=$(jq -r '.id // empty' "$OUT" 2>/dev/null)
  v D2.project "$([ -n "$PROJECT" ]; echo $?)" "POST /projects → $c"
fi
if [ -n "$PROJECT" ]; then
  # PINNED connection (`address`, RunConnections.Pinned): k3d does not have Cilium, and an `http` connection by FQDN
  # answers 501 `run-egress/fqdn` there. The address is the one the workstation resolves at the time of the proof.
  IP=$(getent ahostsv4 github.com | awk 'NR == 1 {print $1}')
  c=$(call POST "/projects/$PROJECT/connections" json "$(jq -nc --arg a "$IP" '{name:"github", type:"http", base_url:"https://github.com",
    address:$a, auth_type:"none", description:"egress for the git clone (native dlt proof)"}')")
  CONN=$(jq -r '.id // empty' "$OUT" 2>/dev/null)
  v D3.connection "$([ -n "$CONN" ]; echo $?)" "POST connections → $c $( [ -z "$CONN" ] && head -c 300 "$OUT")"
fi
if [ -n "$CONN" ]; then
  c=$(call POST "/projects/$PROJECT/jobs" job "$(jq -nc --arg o "$OWNER" --arg d "$REPOSITORY" --arg r "$REVISION" --arg c "$CONN" \
    '{name:"native_dlt", description:"proof dlt native", owner:$o, timeout_seconds:900, max_retries:0, parameters:[],
      options:{type:"dlt", instance_type:"Standard_Development_D0_v1", repository:{type:"git", url:$d, revision:$r},
        project_dir:"dlt/_workspace/_templates/_single_file_templates", python_path:"docs",
        file:"fruitshop_pipeline.py", pipeline_name:"fruitshop", connections:[$c]}}')")
  JOB=$(jq -r '.id // empty' "$OUT" 2>/dev/null)
  v D4.job "$([ -n "$JOB" ]; echo $?)" "POST jobs → $c $( [ -z "$JOB" ] && head -c 400 "$OUT")"
fi
if [ -n "$JOB" ]; then
  t0=$SECONDS
  c=$(call POST "/jobs/$JOB/runs" jobrun "$(jq -nc --arg i "$INFRA" --arg o "$OWNER" '{name:"native-dlt", infrastructure_id:$i, owner:$o}')")
  RUN=$(jq -r '.id // empty' "$OUT" 2>/dev/null)
  v D5.launch "$([ -n "$RUN" ]; echo $?)" "POST runs → $c $( [ -z "$RUN" ] && head -c 400 "$OUT")"
  end_at=""
  while [ -n "$RUN" ] && [ $((SECONDS - t0)) -lt ${RUN_SECONDS:-600} ]; do
    call GET "/jobs/$JOB/runs/$RUN" jobrun >/dev/null; st=$(jq -r .status "$OUT")
    case "$st" in complete|completed|failed|cancelled|canceled)
      end_at=${end_at:-$SECONDS}
      # The results are read back by the watcher at the end of the Job: a few seconds after the final state.
      { [ "$(jq -c '.metadata.results // empty' "$OUT")" != "" ] || [ $((SECONDS - fin)) -gt 30 ]; } && break ;;
    esac; sleep 3
  done
  R=$(jq -c '.metadata.results // {}' "$OUT")
  v D6.run "$([ "$st" = complete ] || [ "$st" = completed ]; echo $?)" "run $RUN → $st en $((SECONDS - t0)) s"
  expected_value='{"customers":13,"inventory":6,"inventory_categories":3,"purchases":100}'
  v D7.resultats "$([ "$(jq -c '[.type, .status, (.tables | to_entries | sort_by(.key) | from_entries)]' <<<"$R")" = "[\"dlt\",\"success\",$expected_value]" ]; echo $?)" "results $(jq -c '{type,status,rows_loaded,tables,runs}' <<<"$R")"
  c=$(call GET "/jobs/$JOB/runs/$RUN/measures" json)
  total=$(jq -r '[.. | objects | select(.name? == "dlt.rows_loaded") | .value] | first // empty' "$OUT" 2>/dev/null)
  v D8.measurements "$([ "$c" = 200 ] && [ "${total%.*}" = 122 ]; echo $?)" "measures → $c, dlt.rows_loaded = ${total:-absent} $( [ -z "$total" ] && head -c 300 "$OUT")"
  c=$(call GET "/jobs/$JOB/runs/$RUN/report" json)
  steps=$(jq -r '.steps | length' "$OUT" 2>/dev/null)
  v D9.report "$([ "$c" = 200 ] && [ "${steps:-0}" -ge 12 ]; echo $?)" "report → $c, ${steps:-0} steps, producer $(jq -r .producer "$OUT" 2>/dev/null) $( [ "${steps:-0}" -lt 12 ] && head -c 300 "$OUT")"
  c=$(call GET "/jobs/$JOB/runs/$RUN/logs" "")
  v D10.journal "$(grep -q 'fruitshop' "$OUT"; echo $?)" "logs → $c $(grep -o 'dlt: repository [^"\\]*' "$OUT" | head -1)"
  if [ "$st" != complete ] && [ "$st" != completed ]; then
    kubectl --context "$CTX" -n graal-run get jobs,pods -o wide 2>&1 | head -10
    kubectl --context "$CTX" -n graal-run get events --sort-by=.lastTimestamp 2>&1 | tail -12 | cut -c1-220
  fi
fi
[ -n "$PROJECT" ] && { c=$(call DELETE "/projects/$PROJECT" ""); v D11.suppression-project "$([ "${c:0:1}" = 2 ]; echo $?)" "DELETE project → $c"; }
[ -n "$INFRA" ] && { c=$(call DELETE "/infrastructures/$INFRA" ""); v D12.suppression-infra "$([ "${c:0:1}" = 2 ]; echo $?)" "DELETE infrastructure → $c"; }
echo "NATIVE DLT: $FAILURE_COUNT red"; exit $((FAILURE_COUNT > 0))
