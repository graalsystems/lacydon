#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Preuve du type de job `dlt` (ADR 0110) sur le BINAIRE natif (ADR 0107, « Banc élargi », 2026-11-09), même montage que
# kubernetes-native.sh : l'API du binaire (déjà démarré, $API) enregistre une infrastructure kubeconfig vers
# $K8S_CONTEXT (SA graal-api, namespace graal-run), un projet, une connexion `http` vers https://github.com (la sortie
# réseau du clone, ADR 0110 §4 ; épinglée sur l'adresse résolue par le poste, k3d n'ayant pas Cilium), puis un job dlt tiré d'un dépôt git PUBLIC : dlt-hub/dlt au tag de la version de
# l'image dlt de la plateforme (1.29.1), fichier `fruitshop_pipeline.py` — un pipeline hors ligne vers DuckDB livré
# avec dlt. `python_path: docs` : sans lui, `$REPO` en tête du PYTHONPATH ferait importer le dlt des SOURCES du dépôt au
# lieu de celui de l'image. Attendus mesurés dans l'image : customers 13, inventory 6, inventory_categories 3 (table enfant), purchases 100.
# Contrôles : run `complete`, GRAAL_RUN_RESULTS (type dlt, statut success, lignes par table), mesures (dlt.rows_loaded
# = 122), rapport (une étape par table et par phase), journal ; puis projet et infrastructure supprimés.
#
# Prérequis : ceux de kubernetes-native.sh (binaire démarré contre le Keycloak du banc, GRAAL_DEV_ENV, manifests de
# dev/k3d/ appliqués, toolbox:3.21 et pause:3.6 importées), plus l'image dlt importée dans le nœud et nommée par
# GRAAL_RUNTIME_IMAGE_DLT au démarrage du binaire, le stockage objet de graal-admin posé (K8 de kubernetes-native.sh),
# et une sortie Internet du nœud vers github.com:443.
set -uo pipefail
API=${API:-http://127.0.0.1:18290}
. "$(cd "$(dirname "$0")" && pwd)/../../../dev/lib/common.sh"
CTX=${K8S_CONTEXT:-k3d-graal-natif} T=graal-admin
DEPOT=${DLT_DEPOT:-https://github.com/dlt-hub/dlt} REVISION=${DLT_REVISION:-1.29.1}
TOK=$(client_credentials_token admin graal-seed "$(env_get GRAAL_SEED_CLIENT_SECRET)")
[ -n "$TOK" ] || { echo "pas de jeton"; exit 2; }
OWNER=$(jwt_payload "$TOK" | jq -r .azp)
VND() { printf 'application/vnd.graal.systems.v1.%s+json' "$1"; }
call() { # méthode chemin type [corps] → code ; corps de la réponse dans $OUT. Type « json » : application/json.
  local args=(-s -m "${CALL_TIMEOUT:-60}" -o "$OUT" -w '%{http_code}' -X "$1" -H "Authorization: Bearer $TOK" -H "X-Tenant: $T")
  local ct; ct=$([ "${3:-}" = json ] && echo application/json || VND "${3:-}")
  [ -n "${3:-}" ] && args+=(-H "Accept: $ct")
  [ -n "${4:-}" ] && args+=(-H "Content-Type: $ct" --data-binary "$4")
  curl --noproxy '*' "${args[@]}" "$API/api/v1$2"
}
OUT=$(mktemp) KC=$(mktemp)
ROUGES=0
v() { if [ "$2" = 0 ]; then echo "ok    $1 · $3"; else echo "ÉCHEC $1 · $3"; ROUGES=$((ROUGES + 1)); fi; }
trap 'rm -f "$OUT" "$KC"' EXIT

write_sa_kubeconfig_lib "$CTX" "$KC" || { echo "kubeconfig du SA impossible"; exit 2; }
B64="base64:$(base64 -w0 < "$KC")"
NOM="natif-dlt-$(date +%s)"
corps=$(jq -nc --arg n "$NOM" --arg k "$B64" '{name:$n, type:"private", country:"fr", location:"k3d",
  description:"preuve dlt du binaire natif (supprimée à la fin)",
  target:{type:"kubernetes", mode:"kubeconfig", kubeconfig:$k, namespace:"graal-run"},
  allowed_instance_types:["Standard_Development_D0_v1"]}')
c=$(call POST /infrastructures infrastructure "$corps"); unset corps B64
INFRA=$(jq -r '.id // empty' "$OUT" 2>/dev/null)
v D1.infrastructure "$([ -n "$INFRA" ]; echo $?)" "POST /infrastructures → $c"
PROJET="" CONN="" JOB="" RUN="" st=""
if [ -n "$INFRA" ]; then
  c=$(call POST /projects project "$(jq -nc --arg n "$NOM" --arg o "$OWNER" '{name:$n, description:"preuve dlt natif", owner:$o}')")
  PROJET=$(jq -r '.id // empty' "$OUT" 2>/dev/null)
  v D2.projet "$([ -n "$PROJET" ]; echo $?)" "POST /projects → $c"
fi
if [ -n "$PROJET" ]; then
  # Connexion ÉPINGLÉE (`address`, RunConnections.Pinned) : k3d n'a pas Cilium, et une connexion `http` par FQDN y répond
  # 501 `run-egress/fqdn`. L'adresse est celle que résout le poste au moment de la preuve.
  IP=$(getent ahostsv4 github.com | awk 'NR == 1 {print $1}')
  c=$(call POST "/projects/$PROJET/connections" json "$(jq -nc --arg a "$IP" '{name:"github", type:"http", base_url:"https://github.com",
    address:$a, auth_type:"none", description:"sortie du clone git (preuve dlt natif)"}')")
  CONN=$(jq -r '.id // empty' "$OUT" 2>/dev/null)
  v D3.connexion "$([ -n "$CONN" ]; echo $?)" "POST connections → $c $( [ -z "$CONN" ] && head -c 300 "$OUT")"
fi
if [ -n "$CONN" ]; then
  c=$(call POST "/projects/$PROJET/jobs" job "$(jq -nc --arg o "$OWNER" --arg d "$DEPOT" --arg r "$REVISION" --arg c "$CONN" \
    '{name:"natif_dlt", description:"preuve dlt natif", owner:$o, timeout_seconds:900, max_retries:0, parameters:[],
      options:{type:"dlt", instance_type:"Standard_Development_D0_v1", repository:{type:"git", url:$d, revision:$r},
        project_dir:"dlt/_workspace/_templates/_single_file_templates", python_path:"docs",
        file:"fruitshop_pipeline.py", pipeline_name:"fruitshop", connections:[$c]}}')")
  JOB=$(jq -r '.id // empty' "$OUT" 2>/dev/null)
  v D4.job "$([ -n "$JOB" ]; echo $?)" "POST jobs → $c $( [ -z "$JOB" ] && head -c 400 "$OUT")"
fi
if [ -n "$JOB" ]; then
  t0=$SECONDS
  c=$(call POST "/jobs/$JOB/runs" jobrun "$(jq -nc --arg i "$INFRA" --arg o "$OWNER" '{name:"natif-dlt", infrastructure_id:$i, owner:$o}')")
  RUN=$(jq -r '.id // empty' "$OUT" 2>/dev/null)
  v D5.lancement "$([ -n "$RUN" ]; echo $?)" "POST runs → $c $( [ -z "$RUN" ] && head -c 400 "$OUT")"
  fin=""
  while [ -n "$RUN" ] && [ $((SECONDS - t0)) -lt ${RUN_SECONDS:-600} ]; do
    call GET "/jobs/$JOB/runs/$RUN" jobrun >/dev/null; st=$(jq -r .status "$OUT")
    case "$st" in complete|completed|failed|cancelled|canceled)
      fin=${fin:-$SECONDS}
      # Les résultats sont relus par le watcher à la fin du Job : quelques secondes après l'état final.
      { [ "$(jq -c '.metadata.results // empty' "$OUT")" != "" ] || [ $((SECONDS - fin)) -gt 30 ]; } && break ;;
    esac; sleep 3
  done
  R=$(jq -c '.metadata.results // {}' "$OUT")
  v D6.run "$([ "$st" = complete ] || [ "$st" = completed ]; echo $?)" "run $RUN → $st en $((SECONDS - t0)) s"
  attendu='{"customers":13,"inventory":6,"inventory_categories":3,"purchases":100}'
  v D7.resultats "$([ "$(jq -c '[.type, .status, (.tables | to_entries | sort_by(.key) | from_entries)]' <<<"$R")" = "[\"dlt\",\"success\",$attendu]" ]; echo $?)" "results $(jq -c '{type,status,rows_loaded,tables,runs}' <<<"$R")"
  c=$(call GET "/jobs/$JOB/runs/$RUN/measures" json)
  total=$(jq -r '[.. | objects | select(.name? == "dlt.rows_loaded") | .value] | first // empty' "$OUT" 2>/dev/null)
  v D8.mesures "$([ "$c" = 200 ] && [ "${total%.*}" = 122 ]; echo $?)" "measures → $c, dlt.rows_loaded = ${total:-absent} $( [ -z "$total" ] && head -c 300 "$OUT")"
  c=$(call GET "/jobs/$JOB/runs/$RUN/report" json)
  etapes=$(jq -r '.steps | length' "$OUT" 2>/dev/null)
  v D9.rapport "$([ "$c" = 200 ] && [ "${etapes:-0}" -ge 12 ]; echo $?)" "report → $c, ${etapes:-0} étapes, producteur $(jq -r .producer "$OUT" 2>/dev/null) $( [ "${etapes:-0}" -lt 12 ] && head -c 300 "$OUT")"
  c=$(call GET "/jobs/$JOB/runs/$RUN/logs" "")
  v D10.journal "$(grep -q 'fruitshop' "$OUT"; echo $?)" "logs → $c $(grep -o 'dlt : dépôt [^"\\]*' "$OUT" | head -1)"
  if [ "$st" != complete ] && [ "$st" != completed ]; then
    kubectl --context "$CTX" -n graal-run get jobs,pods -o wide 2>&1 | head -10
    kubectl --context "$CTX" -n graal-run get events --sort-by=.lastTimestamp 2>&1 | tail -12 | cut -c1-220
  fi
fi
[ -n "$PROJET" ] && { c=$(call DELETE "/projects/$PROJET" ""); v D11.suppression-projet "$([ "${c:0:1}" = 2 ]; echo $?)" "DELETE projet → $c"; }
[ -n "$INFRA" ] && { c=$(call DELETE "/infrastructures/$INFRA" ""); v D12.suppression-infra "$([ "${c:0:1}" = 2 ]; echo $?)" "DELETE infrastructure → $c"; }
echo "DLT NATIF : $ROUGES rouge(s)"; exit $((ROUGES > 0))
