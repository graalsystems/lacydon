#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# The managed KDC and its inter-realm trusts (ADR 0114, KG1 and KG3) on the native BINARY, same setup as
# kubernetes-native.sh: the binary's API (already started, $API) registers a private kubeconfig infrastructure towards
# $K8S_CONTEXT, creates the tenant's KDC and waits for "running", then walks through the lifecycle of an "in" trust:
# creation (password returned only once, never displayed here), list without the password, duplicate 409, `out`
# direction 501, rotation (kvno 2), removal 204, second removal 404. It is a check of the ROUTES and JSON on the binary
# (the classes reached by reflection): the real inter-realm ticket is proven on dev by dev/smoke/kg3-dev.sh.
#
# Prerequisites: those of kubernetes-native.sh, plus the KDC image imported into the node and named by
# GRAAL_KERBEROS_KDC_IMAGE at the binary's startup. The KDC refuses the run namespace (`graal-run`, "no Secret goes
# there"): the script creates a disposable PSA restricted namespace with a copy of the graal-scheduler Role. KDC,
# infrastructure and namespace are deleted at the end.
set -uo pipefail
API=${API:-http://127.0.0.1:18290}
. "$(cd "$(dirname "$0")" && pwd)/../../../dev/lib/common.sh"
CTX=${K8S_CONTEXT:-k3d-graal-native} T=graal-admin
PARTNER=${KG3_PARTNER:-AD.PARTNER.TEST}
TOK=$(client_credentials_token admin graal-seed "$(env_get GRAAL_SEED_CLIENT_SECRET)")
[ -n "$TOK" ] || { echo "no token"; exit 2; }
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
NS=${KG3_NAMESPACE:-graal-kdc-native}
trap 'rm -f "$OUT" "$KC"; kubectl --context "$CTX" delete ns "$NS" --ignore-not-found --wait=false >/dev/null 2>&1' EXIT

kubectl --context "$CTX" create ns "$NS" >/dev/null || { echo "namespace $NS impossible"; exit 2; }
kubectl --context "$CTX" label ns "$NS" pod-security.kubernetes.io/enforce=restricted >/dev/null
kubectl --context "$CTX" -n "$NS" create sa graal-runner >/dev/null
for obj in role/graal-scheduler rolebinding/graal-scheduler; do
  kubectl --context "$CTX" -n graal-run get "$obj" -o json \
    | jq --arg n "$NS" '.metadata = {name: .metadata.name, namespace: $n}' \
    | kubectl --context "$CTX" apply -f - >/dev/null || { echo "could not copy $obj"; exit 2; }
done

write_sa_kubeconfig_lib "$CTX" "$KC" || { echo "cannot build the SA kubeconfig"; exit 2; }
B64="base64:$(base64 -w0 < "$KC")"
body=$(jq -nc --arg n "native-kg3-$(date +%s)" --arg k "$B64" --arg ns "$NS" '{name:$n, type:"private", country:"fr", location:"k3d",
  description:"KDC proof of the native binary (deleted at the end)",
  target:{type:"kubernetes", mode:"kubeconfig", kubeconfig:$k, namespace:$ns},
  allowed_instance_types:["Standard_Development_D0_v1"]}')
c=$(call POST "/infrastructures?private_tenant_id=$T" infrastructure "$body"); unset body B64
INFRA=$(jq -r '.id // empty' "$OUT" 2>/dev/null)
v K1.infrastructure "$([ -n "$INFRA" ]; echo $?)" "POST /infrastructures → $c, reliable=$(jq -r .trusted "$OUT" 2>/dev/null) $( [ -z "$INFRA" ] && head -c 300 "$OUT")"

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

  c=$(call POST /kerberos/kdc/trusts json "$(jq -nc --arg p "$PARTNER" '{partner_realm:$p, direction:"in"}')")
  TRUST=$(jq -r '.trust.id // empty' "$OUT" 2>/dev/null); lg=$(jq -r '.trust_password // "" | length' "$OUT" 2>/dev/null)
  v K4.trust "$([ "$c" = 201 ] && [ -n "$TRUST" ] && [ "${lg:-0}" = 64 ] && [ "$(jq -r .trust.kvno "$OUT")" = 1 ]; echo $?)" "POST trusts → $c, password returned ($lg chars, not shown), kvno $(jq -r .trust.kvno "$OUT" 2>/dev/null) $( [ "$c" != 201 ] && head -c 300 "$OUT")"
  c=$(call GET /kerberos/kdc/trusts json)
  v K5.list "$([ "$c" = 200 ] && [ "$(jq -r --arg i "$TRUST" '[.. | objects | select(.id? == $i)] | length' "$OUT")" -ge 1 ] && ! grep -q 'trust_password' "$OUT"; echo $?)" "GET trusts → $c, without the password"
  c=$(call POST /kerberos/kdc/trusts json "$(jq -nc --arg p "$PARTNER" '{partner_realm:$p, direction:"in"}')")
  v K6.duplicate "$([ "$c" = 409 ]; echo $?)" "duplicate → $c"
  c=$(call POST /kerberos/kdc/trusts json "$(jq -nc '{partner_realm:"OTHER.TEST", direction:"out"}')")
  v K7.sens-out "$([ "$c" = 501 ] && grep -q 'kerberos.trust.outbound' "$OUT"; echo $?)" "direction out → $c"
  if [ -n "$TRUST" ]; then
    c=$(call POST "/kerberos/kdc/trusts/$TRUST/rotate" json)
    v K8.rotation "$([ "${c:0:1}" = 2 ] && [ "$(jq -r .trust.kvno "$OUT" 2>/dev/null)" = 2 ]; echo $?)" "rotate → $c, kvno $(jq -r .trust.kvno "$OUT" 2>/dev/null) $( [ "${c:0:1}" != 2 ] && head -c 300 "$OUT")"
    c=$(call DELETE "/kerberos/kdc/trusts/$TRUST" "")
    v K9.removal "$([ "$c" = 204 ]; echo $?)" "DELETE → $c"
    c=$(call DELETE "/kerberos/kdc/trusts/$TRUST" "")
    v K10.second-removal "$([ "$c" = 404 ]; echo $?)" "second DELETE → $c"
  fi
  c=$(call DELETE /kerberos/kdc "")
  v K11.suppression-kdc "$([ "${c:0:1}" = 2 ]; echo $?)" "DELETE /kerberos/kdc → $c"
fi
[ -n "$INFRA" ] && { c=$(call DELETE "/infrastructures/$INFRA" ""); v K12.suppression-infra "$([ "${c:0:1}" = 2 ]; echo $?)" "DELETE infrastructure → $c"; }
echo "NATIVE KERBEROS: $FAILURE_COUNT red"; exit $((FAILURE_COUNT > 0))
