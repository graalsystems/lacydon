#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Custom domain of a tenant on the k3d platform (F9.11, 2026-10-11): INSTALL.md §12.
#
#   dev/lock.sh stack-a 30m -- dev/k3d/platform/checks/custom-domain.sh [--domain console.acme.test]
#
# K1  `customDomains` in the chart values → a `Valid` VirtualServer for the host, and a
#     Certificate issued by cert-manager (Issuer `graal-issuer` of the namespace) that carries this name
# K2  through the ingress, under THIS name: the served certificate carries it, the console (`/env.js`) and
#     the API (public lookup) answer
# K3  before declaration: `GET /api/v1/domains/<host>` → 404, and Keycloak REFUSES the redirect
#     `https://<host>/` of the `graal-ui` client of the tenant's realm (400)
# K4  the administrator declares the domain (`PATCH /style`, key `custom_domain`) → the lookup returns the
#     tenant and its realm, and Keycloak ACCEPTS the redirect (login form, 200)
# K5  removal: the key emptied → the redirect is refused again, the lookup returns 404; the chart
#     goes back to its previous revision (VirtualServer deleted)
#
# Tenant: `graal-admin` (the only one of the k3d platform), `platform-admin` acts as administrator
# (password read from dev/.env, never displayed nor passed as an argument). Ephemeral port-forwards;
# k3d-graal context only. The release is put back to its previous revision, even on failure.
set -euo pipefail
# shellcheck source=../../../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../../../lib/common.sh"
wait_for_lock stack-a
need kubectl helm curl openssl python3

K3D_CONTEXT="${K3D_CONTEXT:-k3d-graal}"
NS=graal
DOMAIN="${GRAAL_K3D_DOMAIN:-graal.localhost}"
HOST_NAME="console.acme.test"
TENANT=graal-admin
while [ $# -gt 0 ]; do
  case "$1" in
    --domain) HOST_NAME="$2"; shift 2 ;;
    *) die "unknown option: $1" ;;
  esac
done
kx() { kubectl --context "$K3D_CONTEXT" "$@"; }
h() { helm --kube-context "$K3D_CONTEXT" "$@"; }

TMP="$(mktemp -d)"
PIDS="$TMP/pids"; : > "$PIDS"
VALUES_BEFORE="$TMP/values-before.yaml"
h -n "$NS" get values graal -o yaml > "$VALUES_BEFORE"
REVISION_BEFORE="$(h -n "$NS" history graal -o json | python3 -c 'import json,sys; print(json.load(sys.stdin)[-1]["revision"])')"
restore() {
  # The release goes back EXACTLY to the previous revision (templates AND values: it may have been
  # installed from another tree than this one).
  h -n "$NS" rollback graal "$REVISION_BEFORE" --wait --timeout 10m >/dev/null 2>&1 \
    || warn "release NOT put back to revision $REVISION_BEFORE: helm -n $NS rollback graal $REVISION_BEFORE"
}
clean_up() {
  [ -s "$PIDS" ] && xargs -r kill 2>/dev/null < "$PIDS"
  if [ -n "${TOKEN:-}" ] && [ -n "${lp_api:-}" ]; then
    remove_domain >/dev/null 2>&1 || true
  fi
  [ "${CHART_TOUCHED:-0}" = 1 ] && restore
  rm -rf "$TMP"
}
trap clean_up EXIT

kpf() { # <target> <port> [ns] → local port (same contract as two-replicas.sh)
  local target=$1 port=$2 ns=${3:-$NS} lp
  lp="$(python3 -c 'import socket;s=socket.socket();s.bind(("127.0.0.1",0));print(s.getsockname()[1]);s.close()')"
  setsid kubectl --context "$K3D_CONTEXT" -n "$ns" port-forward "$target" "$lp:$port" >/dev/null 2>&1 9>&- &
  printf '%s\n' "$!" >> "$PIDS"
  for _ in $(seq 1 50); do
    if ( exec 3<>"/dev/tcp/127.0.0.1/$lp" ) 2>/dev/null; then printf '%s' "$lp"; return 0; fi
    sleep 0.2
  done
  return 1
}
PASSES=0 FAILURE_COUNT=0
verdict() {
  if [ "$1" = 0 ]; then PASSES=$((PASSES + 1)); printf '%s\n' "${C_GREEN}✔${C_OFF} $2"
  else FAILURE_COUNT=$((FAILURE_COUNT + 1)); printf '%s\n' "${C_RED}✘${C_OFF} $2"; fi
}
slug() { printf '%s' "$1" | tr '.' '-'; }

IMAGE="$(kx -n "$NS" get deploy graal-api -o jsonpath='{.spec.template.spec.containers[0].image}')"
log "graal-api: $IMAGE; domain: $HOST_NAME; chart revision before: $REVISION_BEFORE"

# ── K1 : chart → VirtualServer + Certificate ────────────────────────────────────────────────────
CHART_TOUCHED=1
h -n "$NS" upgrade graal "$REPO_ROOT/deploy/graal" -f "$VALUES_BEFORE" \
  --set-string "customDomains[0].host=$HOST_NAME" --wait --timeout 10m >/dev/null
VS="graal-domain-$(slug "$HOST_NAME")"
state=""
for _ in $(seq 1 60); do
  state="$(kx -n "$NS" get virtualserver "$VS" -o jsonpath='{.status.state}' 2>/dev/null || true)"
  [ "$state" = Valid ] && break
  sleep 2
done
CERT="graal-domain-$(slug "$HOST_NAME")-certificate-secret"
ready=""
for _ in $(seq 1 90); do
  ready="$(kx -n "$NS" get certificate "$CERT" -o jsonpath='{.status.conditions[?(@.type=="Ready")].status}' 2>/dev/null || true)"
  [ "$ready" = True ] && break
  sleep 2
done
names="$(kx -n "$NS" get certificate "$CERT" -o jsonpath='{.spec.dnsNames}' 2>/dev/null || true)"
verdict "$([ "$state" = Valid ] && [ "$ready" = True ] && printf '%s' "$names" | grep -q "$HOST_NAME" && echo 0 || echo 1)" \
  "K1 VirtualServer $VS : $state ; Certificate $CERT : Ready=$ready, dnsNames=$names (Issuer $(kx -n "$NS" get certificate "$CERT" -o jsonpath='{.spec.issuerRef.name}' 2>/dev/null))"

# ── K2: through the ingress, under the tenant's name ──────────────────────────────────────────
INGRESS_SVC="$(kx get svc -A -l app.kubernetes.io/name=nginx-ingress -o jsonpath='{.items[0].metadata.namespace}/{.items[0].metadata.name}')"
lp_ing="$(kpf "svc/${INGRESS_SVC#*/}" 443 "${INGRESS_SVC%/*}")" || die "port-forward to the ingress impossible"
via() { # <host> <path> [curl…] → HTTP code, through the ingress
  local host_name=$1 file_or_url_path=$2; shift 2
  curl -sk -o "$TMP/body" -w '%{http_code}' --max-time 20 --resolve "$host_name:$lp_ing:127.0.0.1" "$@" "https://$host_name:$lp_ing$file_or_url_path" || echo 000
}
san="$(openssl s_client -connect "127.0.0.1:$lp_ing" -servername "$HOST_NAME" </dev/null 2>/dev/null \
  | openssl x509 -noout -ext subjectAltName 2>/dev/null | tr -d ' \n' || true)"
c_env="$(via "$HOST_NAME" /env.js)"
c_lookup="$(via "$HOST_NAME" "/api/v1/tenants/$TENANT?attribute=realm")"
REALM="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1])).get("realm",""))' "$TMP/body" 2>/dev/null || true)"
verdict "$(printf '%s' "$san" | grep -q "DNS:$HOST_NAME" && [ "$c_env" = 200 ] && [ "$c_lookup" = 200 ] && echo 0 || echo 1)" \
  "K2 under $HOST_NAME: served certificate $san; /env.js $c_env; public lookup $c_lookup (realm $REALM)"
[ -n "$REALM" ] || die "realm of tenant $TENANT unreadable"

# ── Administrator token (platform-admin), through the k3d identity host ───────────────────────
umask 077
MDP="$(env_get PLATFORM_ADMIN_PASSWORD)"
[ -n "$MDP" ] || die "PLATFORM_ADMIN_PASSWORD missing from dev/.env"
printf 'grant_type=password&client_id=graal-ui&username=platform-admin&password=%s' \
  "$(python3 -c 'import sys,urllib.parse; print(urllib.parse.quote(sys.stdin.read().strip()))' <<< "$MDP")" > "$TMP/grant"
unset MDP
c_tok="$(via "identity.$DOMAIN" "/realms/$REALM/protocol/openid-connect/token" --data-binary "@$TMP/grant" \
  -H 'Content-Type: application/x-www-form-urlencoded')"
rm -f "$TMP/grant"
TOKEN="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["access_token"])' "$TMP/body" 2>/dev/null || true)"
[ "$c_tok" = 200 ] && [ -n "$TOKEN" ] || die "platform-admin token refused (HTTP $c_tok)"
lp_api="$(kpf svc/graal-api-svc 80)" || die "port-forward to graal-api-svc impossible"
api() { # <method> <path> [JSON Patch body] → HTTP code (body in $TMP/body)
  local args=(-s -o "$TMP/body" -w '%{http_code}' --max-time 60 -X "$1" -H "X-Tenant: $TENANT"
    -H 'Accept: application/vnd.graal.systems.v1.style+json' -K -)
  [ -n "${3:-}" ] && args+=(-H 'Content-Type: application/json-patch+json' --data-binary "$3")
  # The token goes through a curl configuration file on standard input, never as an argument.
  printf 'header = "Authorization: Bearer %s"\n' "$TOKEN" | curl "${args[@]}" "http://127.0.0.1:$lp_api$2" || echo 000
}
remove_domain() { api PATCH /api/v1/style '[{"op":"remove","path":"/metadata/custom_domain"}]'; }
authorize() { # <redirect_uri> → HTTP code of the authorization request (200 form, 400 refused)
  local verif challenge
  verif="$(openssl rand -hex 32)"
  challenge="$(printf '%s' "$verif" | openssl dgst -sha256 -binary | openssl base64 -A | tr '+/' '-_' | tr -d '=')"
  via "identity.$DOMAIN" "/realms/$REALM/protocol/openid-connect/auth?client_id=graal-ui&response_type=code&scope=openid&code_challenge_method=S256&code_challenge=$challenge&redirect_uri=$(python3 -c 'import sys,urllib.parse;print(urllib.parse.quote(sys.argv[1],safe=""))' "$1")"
}
lookup() { via "$HOST_NAME" "/api/v1/domains/$HOST_NAME"; }

# ── K3: before declaration ──────────────────────────────────────────────────────────────────────
c_style="$(api GET /api/v1/style)"
already="$(python3 -c 'import json,sys; print((json.load(open(sys.argv[1])).get("metadata") or {}).get("custom_domain",""))' "$TMP/body" 2>/dev/null || true)"
[ -z "$already" ] || die "tenant $TENANT already declares a domain ($already): nothing is modified"
c_l0="$(lookup)"; c_a0="$(authorize "https://$HOST_NAME/")"
verdict "$([ "$c_style" = 200 ] && [ "$c_l0" = 404 ] && [ "$c_a0" = 400 ] && echo 0 || echo 1)" \
  "K3 before declaration: lookup $c_l0 (expected 404), redirect https://$HOST_NAME/ → Keycloak $c_a0 (expected 400)"

# ── K4: declaration by the administrator ───────────────────────────────────────────────────────
op="add"; python3 -c 'import json,sys; sys.exit(0 if json.load(open(sys.argv[1])).get("metadata") else 1)' "$TMP/body" 2>/dev/null \
  && body="[{\"op\":\"add\",\"path\":\"/metadata/custom_domain\",\"value\":\"$HOST_NAME\"}]" \
  || body="[{\"op\":\"$op\",\"path\":\"/metadata\",\"value\":{\"custom_domain\":\"$HOST_NAME\"}}]"
c_patch="$(api PATCH /api/v1/style "$body")"
c_l1="$(lookup)"; found="$(tr -d '\n' < "$TMP/body" | cut -c1-160)"
c_a1="$(authorize "https://$HOST_NAME/")"
grep -q 'kc-form-login\|id="kc-form\|name="username"' "$TMP/body" && form=oui || form=non
verdict "$([ "$c_patch" = 200 ] && [ "$c_l1" = 200 ] && printf '%s' "$found" | grep -q "\"$TENANT\"" && [ "$c_a1" = 200 ] && [ "$form" = oui ] && echo 0 || echo 1)" \
  "K4 PATCH /style $c_patch ; lookup $c_l1 $found ; redirect https://$HOST_NAME/ → Keycloak $c_a1 (login form: $form)"

# ── K5 : removal ────────────────────────────────────────────────────────────────────────────────
c_del="$(remove_domain)"
c_l2="$(lookup)"; c_a2="$(authorize "https://$HOST_NAME/")"
TOKEN=""
restore; CHART_TOUCHED=0
absent="$(kx -n "$NS" get virtualserver "$VS" -o name 2>/dev/null || true)"
verdict "$([ "$c_del" = 200 ] && [ "$c_l2" = 404 ] && [ "$c_a2" = 400 ] && [ -z "$absent" ] && echo 0 || echo 1)" \
  "K5 removal: PATCH $c_del; lookup $c_l2; redirect → Keycloak $c_a2; VirtualServer ${absent:-deleted} (release put back to revision $REVISION_BEFORE)"

printf '\n%s green, %s red (%s, %s)\n' "$PASSES" "$FAILURE_COUNT" "$IMAGE" "$HOST_NAME"
[ "$FAILURE_COUNT" -eq 0 ]
