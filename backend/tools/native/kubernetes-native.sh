#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Preuve du client Kubernetes du BINAIRE natif (reprise §3 ligne 2b) : l'API du binaire (déjà démarré, $API)
# enregistre une infrastructure kubeconfig vers k3d-graal-rt (SA graal:graal-api, namespace graal-run),
# vérifie ses droits (SelfSubjectAccessReview), lit sa capacité (nodes), lance un run bash réel et le suit
# jusqu'à l'état final (RunEventWatcher), puis supprime projet et infrastructure. Locataire graal-admin,
# jeton graal-seed. Aucun secret affiché : kubeconfig écrit par write_sa_kubeconfig_lib (600, hors du dépôt).
#
# Prérequis : le binaire (ou le jar, pour la parité) démarré sur $API contre le Keycloak de dev, comme pour
# flags-native.sh ; GRAAL_DEV_ENV = le dev/.env qui porte GRAAL_SEED_CLIENT_SECRET ; sur le cluster ($K8S_CONTEXT) :
# dev/k3d/manifests/ À JOUR (le Role de graal-rt datait d'avant `get serviceaccounts` : K1 en 400
# KUBECONFIG_INSUFFICIENT_RIGHTS), les images toolbox:3.21 et pause:3.6 importées (`k3d image import -c graal-rt …`),
# et un nœud sans `disk-pressure` (sinon le pod reste Pending et K7 échoue : disque Docker du poste à 94 %, 2026-11-07).
# K8 (journal du run, archivé par RunLogArchiver) exige le STOCKAGE OBJET du locataire graal-admin, que le seed Liquibase
# ne pose pas : `POST /api/v1/tenants/graal-admin/storage` (jeton graal-seed) une fois, sinon 400
# TENANT_CONFIGURATION_ERROR — sur la JVM aussi (2026-11-07). Vert le 2026-11-08 avec lui (ADR 0107, tour 28).
# Délais : CALL_TIMEOUT (60 s par appel), RUN_SECONDS (300 s pour l'état final du run).
set -uo pipefail
API=${API:-http://127.0.0.1:18290}
. "$(cd "$(dirname "$0")" && pwd)/../../../dev/lib/common.sh"
CTX=${K8S_CONTEXT:-k3d-graal-rt} T=graal-admin
TOK=$(client_credentials_token admin graal-seed "$(env_get GRAAL_SEED_CLIENT_SECRET)")
[ -n "$TOK" ] || { echo "pas de jeton"; exit 2; }
OWNER=$(jwt_payload "$TOK" | jq -r .azp)
VND() { printf 'application/vnd.graal.systems.v1.%s+json' "$1"; }
call() { # méthode chemin type [corps] → code ; corps de la réponse dans $OUT
  local args=(-s -m "${CALL_TIMEOUT:-60}" -o "$OUT" -w '%{http_code}' -X "$1" -H "Authorization: Bearer $TOK" -H "X-Tenant: $T")
  [ -n "${3:-}" ] && args+=(-H "Accept: $(VND "$3")")
  [ -n "${4:-}" ] && args+=(-H "Content-Type: $(VND "$3")" --data-binary "$4")
  curl --noproxy '*' "${args[@]}" "$API/api/v1$2"
}
OUT=$(mktemp) KC=$(mktemp)
ROUGES=0
v() { if [ "$2" = 0 ]; then echo "ok    $1 · $3"; else echo "ÉCHEC $1 · $3"; ROUGES=$((ROUGES + 1)); fi; }
trap 'rm -f "$OUT" "$KC"' EXIT

write_sa_kubeconfig_lib "$CTX" "$KC" || { echo "kubeconfig du SA impossible"; exit 2; }
B64="base64:$(base64 -w0 < "$KC")"
NOM="natif-k8s-$(date +%s)"
corps=$(jq -nc --arg n "$NOM" --arg k "$B64" '{name:$n, type:"private", country:"fr", location:"k3d-graal-rt",
  description:"preuve client Kubernetes du binaire natif (supprimée à la fin)",
  target:{type:"kubernetes", mode:"kubeconfig", kubeconfig:$k, namespace:"graal-run"},
  allowed_instance_types:["Standard_Development_D0_v1"]}')
c=$(call POST /infrastructures infrastructure "$corps"); unset corps B64
INFRA=$(jq -r '.id // empty' "$OUT" 2>/dev/null)
v K1.infrastructure "$([ -n "$INFRA" ]; echo $?)" "POST /infrastructures → $c ${INFRA:-$(head -c 300 "$OUT")}"
PROJET="" JOB=""
if [ -n "$INFRA" ]; then
  c=$(call POST "/infrastructures/$INFRA/check" "")
  v K2.droits "$([ "$c" = 200 ] && [ "$(jq -r .ready "$OUT")" = true ]; echo $?)" "check → $c, ready=$(jq -r .ready "$OUT" 2>/dev/null), $(jq -r '[.checks[]? | select(.allowed)] | length' "$OUT" 2>/dev/null)/$(jq -r '.checks | length' "$OUT" 2>/dev/null) droits accordés"
  c=$(call GET "/infrastructures/$INFRA/capacity" "")
  v K3.capacite "$([ "$c" = 200 ]; echo $?)" "capacity → $c $(head -c 200 "$OUT" | tr '\n' ' ')"
  c=$(call POST /projects project "$(jq -nc --arg n "$NOM" --arg o "$OWNER" '{name:$n, description:"preuve natif", owner:$o}')")
  PROJET=$(jq -r '.id // empty' "$OUT" 2>/dev/null)
  v K4.projet "$([ -n "$PROJET" ]; echo $?)" "POST /projects → $c"
fi
if [ -n "$PROJET" ]; then
  c=$(call POST "/projects/$PROJET/jobs" job "$(jq -nc --arg o "$OWNER" '{name:"natif_bash", description:"preuve natif", owner:$o,
    timeout_seconds:600, max_retries:0, parameters:[], options:{type:"bash", instance_type:"Standard_Development_D0_v1",
    lines:["echo \"graal natif : pod $(hostname)\"", "echo GRAAL_RUN_RESULTS {\\\"natif\\\": 1}"]}}')")
  JOB=$(jq -r '.id // empty' "$OUT" 2>/dev/null)
  v K5.job "$([ -n "$JOB" ]; echo $?)" "POST jobs → $c $( [ -z "$JOB" ] && head -c 300 "$OUT")"
fi
if [ -n "$JOB" ]; then
  t0=$SECONDS
  c=$(call POST "/jobs/$JOB/runs" jobrun "$(jq -nc --arg i "$INFRA" --arg o "$OWNER" '{name:"natif", infrastructure_id:$i, owner:$o}')")
  RUN=$(jq -r '.id // empty' "$OUT" 2>/dev/null)
  v K6.lancement "$([ -n "$RUN" ]; echo $?)" "POST runs → $c $( [ -z "$RUN" ] && head -c 300 "$OUT")"
  st=""
  while [ -n "$RUN" ] && [ $((SECONDS - t0)) -lt ${RUN_SECONDS:-300} ]; do
    call GET "/jobs/$JOB/runs/$RUN" jobrun >/dev/null; st=$(jq -r .status "$OUT")
    case "$st" in complete|completed|failed|cancelled|canceled) break ;; esac; sleep 3
  done
  # Les résultats DÉCLARÉS (ligne GRAAL_RUN_RESULTS) relus par le watcher à la fin du Job : le JVM les rend.
  v K7.run "$({ [ "$st" = complete ] || [ "$st" = completed ]; } && [ "$(jq -c '.metadata.results.natif // empty' "$OUT")" = 1 ]; echo $?)" "run $RUN → $st en $((SECONDS - t0)) s, results $(jq -c '.metadata.results // null' "$OUT")"
  c=$(call GET "/jobs/$JOB/runs/$RUN/logs" "")
  v K8.journal "$(grep -q 'graal natif' "$OUT"; echo $?)" "logs → $c $(grep -o 'graal natif[^"\\]*' "$OUT" | head -1)"
  if [ "$st" != complete ] && [ "$st" != completed ]; then
    kubectl --context $CTX -n graal-run get jobs,pods -o wide 2>&1 | head -10
    kubectl --context $CTX -n graal-run get events --sort-by=.lastTimestamp 2>&1 | tail -12 | cut -c1-220
  fi
fi
# Un second gabarit : job `docker` ponctuel (image de la plateforme, commande), sans bibliothèque ni stockage.
if [ -n "$PROJET" ] && [ -n "$INFRA" ]; then
  c=$(call POST "/projects/$PROJET/jobs" job "$(jq -nc --arg o "$OWNER" '{name:"natif_docker", description:"preuve natif", owner:$o,
    timeout_seconds:600, max_retries:0, parameters:[], options:{type:"docker", instance_type:"Standard_Development_D0_v1",
    image:"registry.example.com/graal-runtime/toolbox:3.21", command:"echo graal natif docker"}}')")
  JOB2=$(jq -r '.id // empty' "$OUT" 2>/dev/null) st2="" RUN2=""
  if [ -n "$JOB2" ]; then
    t0=$SECONDS
    call POST "/jobs/$JOB2/runs" jobrun "$(jq -nc --arg i "$INFRA" --arg o "$OWNER" '{name:"natif-docker", infrastructure_id:$i, owner:$o}')" >/dev/null
    RUN2=$(jq -r '.id // empty' "$OUT" 2>/dev/null)
    while [ -n "$RUN2" ] && [ $((SECONDS - t0)) -lt ${RUN_SECONDS:-300} ]; do
      call GET "/jobs/$JOB2/runs/$RUN2" jobrun >/dev/null; st2=$(jq -r .status "$OUT")
      case "$st2" in complete|completed|failed|cancelled|canceled) break ;; esac; sleep 3
    done
  fi
  v K11.run-docker "$([ "$st2" = complete ] || [ "$st2" = completed ]; echo $?)" "job $c, run ${RUN2:-$(head -c 200 "$OUT")} → ${st2:-?} en $((SECONDS - t0)) s"
fi
[ -n "$PROJET" ] && { c=$(call DELETE "/projects/$PROJET" ""); v K9.suppression-projet "$([ "${c:0:1}" = 2 ]; echo $?)" "DELETE projet → $c"; }
[ -n "$INFRA" ] && { c=$(call DELETE "/infrastructures/$INFRA" ""); v K10.suppression-infra "$([ "${c:0:1}" = 2 ]; echo $?)" "DELETE infrastructure → $c"; }
echo "restes dans graal-run : $(kubectl --context $CTX -n graal-run get jobs,pods,configmaps,secrets,networkpolicies --no-headers 2>/dev/null | grep -vc 'kube-root-ca')"
echo "K8S NATIF : $ROUGES rouge(s)"; exit $((ROUGES > 0))
