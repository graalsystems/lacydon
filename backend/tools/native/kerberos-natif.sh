#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Le KDC géré et ses confiances inter-realms (ADR 0114, KG1 et KG3) sur le BINAIRE natif, même montage que
# kubernetes-native.sh : l'API du binaire (déjà démarré, $API) enregistre une infrastructure privée kubeconfig vers
# $K8S_CONTEXT, crée le KDC du locataire et attend « running », puis parcourt le cycle de vie d'une confiance « in » :
# création (mot de passe rendu une seule fois, jamais affiché ici), liste sans le mot de passe, doublon 409, sens `out`
# 501, rotation (kvno 2), retrait 204, second retrait 404. C'est un contrôle des ROUTES et du JSON sur le binaire (les
# classes atteintes par réflexion) : le vrai ticket inter-realms est prouvé sur dev par dev/smoke/kg3-dev.sh.
#
# Prérequis : ceux de kubernetes-native.sh, plus l'image du KDC importée dans le nœud et nommée par
# GRAAL_KERBEROS_KDC_IMAGE au démarrage du binaire. Le KDC refuse le namespace des runs (`graal-run`, « no Secret goes
# there ») : le script crée un namespace jetable PSA restricted avec une copie du Role graal-scheduler. KDC,
# infrastructure et namespace sont supprimés à la fin.
set -uo pipefail
API=${API:-http://127.0.0.1:18290}
. "$(cd "$(dirname "$0")" && pwd)/../../../dev/lib/common.sh"
CTX=${K8S_CONTEXT:-k3d-graal-natif} T=graal-admin
PARTENAIRE=${KG3_PARTENAIRE:-AD.PARTENAIRE.TEST}
TOK=$(client_credentials_token admin graal-seed "$(env_get GRAAL_SEED_CLIENT_SECRET)")
[ -n "$TOK" ] || { echo "pas de jeton"; exit 2; }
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
NS=${KG3_NAMESPACE:-graal-kdc-natif}
trap 'rm -f "$OUT" "$KC"; kubectl --context "$CTX" delete ns "$NS" --ignore-not-found --wait=false >/dev/null 2>&1' EXIT

kubectl --context "$CTX" create ns "$NS" >/dev/null || { echo "namespace $NS impossible"; exit 2; }
kubectl --context "$CTX" label ns "$NS" pod-security.kubernetes.io/enforce=restricted >/dev/null
kubectl --context "$CTX" -n "$NS" create sa graal-runner >/dev/null
for objet in role/graal-scheduler rolebinding/graal-scheduler; do
  kubectl --context "$CTX" -n graal-run get "$objet" -o json \
    | jq --arg n "$NS" '.metadata = {name: .metadata.name, namespace: $n}' \
    | kubectl --context "$CTX" apply -f - >/dev/null || { echo "copie de $objet impossible"; exit 2; }
done

write_sa_kubeconfig_lib "$CTX" "$KC" || { echo "kubeconfig du SA impossible"; exit 2; }
B64="base64:$(base64 -w0 < "$KC")"
corps=$(jq -nc --arg n "natif-kg3-$(date +%s)" --arg k "$B64" --arg ns "$NS" '{name:$n, type:"private", country:"fr", location:"k3d",
  description:"preuve KDC du binaire natif (supprimée à la fin)",
  target:{type:"kubernetes", mode:"kubeconfig", kubeconfig:$k, namespace:$ns},
  allowed_instance_types:["Standard_Development_D0_v1"]}')
c=$(call POST "/infrastructures?private_tenant_id=$T" infrastructure "$corps"); unset corps B64
INFRA=$(jq -r '.id // empty' "$OUT" 2>/dev/null)
v K1.infrastructure "$([ -n "$INFRA" ]; echo $?)" "POST /infrastructures → $c, fiable=$(jq -r .trusted "$OUT" 2>/dev/null) $( [ -z "$INFRA" ] && head -c 300 "$OUT")"

KDC="" TRUST=""
if [ -n "$INFRA" ]; then
  c=$(call POST /kerberos/kdc json "$(jq -nc --arg i "$INFRA" '{infrastructure_id:$i}')")
  KDC=$(jq -r '.id // empty' "$OUT" 2>/dev/null)
  v K2.kdc "$([ "$c" = 201 ] && [ -n "$KDC" ]; echo $?)" "POST /kerberos/kdc → $c $( [ "$c" != 201 ] && head -c 300 "$OUT")"
fi
if [ -n "$KDC" ]; then
  st="" t0=$SECONDS
  while [ $((SECONDS - t0)) -lt "${KDC_SECONDS:-240}" ]; do
    call GET /kerberos/kdc json >/dev/null; st=$(jq -r '.state // empty' "$OUT" 2>/dev/null)
    case "$st" in running|failed) break ;; esac; sleep 3
  done
  v K3.kdc-running "$([ "${st,,}" = running ]; echo $?)" "KDC → $st en $((SECONDS - t0)) s"

  c=$(call POST /kerberos/kdc/trusts json "$(jq -nc --arg p "$PARTENAIRE" '{partner_realm:$p, direction:"in"}')")
  TRUST=$(jq -r '.trust.id // empty' "$OUT" 2>/dev/null); lg=$(jq -r '.trust_password // "" | length' "$OUT" 2>/dev/null)
  v K4.confiance "$([ "$c" = 201 ] && [ -n "$TRUST" ] && [ "${lg:-0}" = 64 ] && [ "$(jq -r .trust.kvno "$OUT")" = 1 ]; echo $?)" "POST trusts → $c, mot de passe rendu ($lg car., non affiché), kvno $(jq -r .trust.kvno "$OUT" 2>/dev/null) $( [ "$c" != 201 ] && head -c 300 "$OUT")"
  c=$(call GET /kerberos/kdc/trusts json)
  v K5.liste "$([ "$c" = 200 ] && [ "$(jq -r --arg i "$TRUST" '[.. | objects | select(.id? == $i)] | length' "$OUT")" -ge 1 ] && ! grep -q 'trust_password' "$OUT"; echo $?)" "GET trusts → $c, sans le mot de passe"
  c=$(call POST /kerberos/kdc/trusts json "$(jq -nc --arg p "$PARTENAIRE" '{partner_realm:$p, direction:"in"}')")
  v K6.doublon "$([ "$c" = 409 ]; echo $?)" "doublon → $c"
  c=$(call POST /kerberos/kdc/trusts json "$(jq -nc '{partner_realm:"AUTRE.TEST", direction:"out"}')")
  v K7.sens-out "$([ "$c" = 501 ] && grep -q 'kerberos.trust.outbound' "$OUT"; echo $?)" "direction out → $c"
  if [ -n "$TRUST" ]; then
    c=$(call POST "/kerberos/kdc/trusts/$TRUST/rotate" json)
    v K8.rotation "$([ "${c:0:1}" = 2 ] && [ "$(jq -r .trust.kvno "$OUT" 2>/dev/null)" = 2 ]; echo $?)" "rotate → $c, kvno $(jq -r .trust.kvno "$OUT" 2>/dev/null) $( [ "${c:0:1}" != 2 ] && head -c 300 "$OUT")"
    c=$(call DELETE "/kerberos/kdc/trusts/$TRUST" "")
    v K9.retrait "$([ "$c" = 204 ]; echo $?)" "DELETE → $c"
    c=$(call DELETE "/kerberos/kdc/trusts/$TRUST" "")
    v K10.second-retrait "$([ "$c" = 404 ]; echo $?)" "second DELETE → $c"
  fi
  c=$(call DELETE /kerberos/kdc "")
  v K11.suppression-kdc "$([ "${c:0:1}" = 2 ]; echo $?)" "DELETE /kerberos/kdc → $c"
fi
[ -n "$INFRA" ] && { c=$(call DELETE "/infrastructures/$INFRA" ""); v K12.suppression-infra "$([ "${c:0:1}" = 2 ]; echo $?)" "DELETE infrastructure → $c"; }
echo "KERBEROS NATIF : $ROUGES rouge(s)"; exit $((ROUGES > 0))
