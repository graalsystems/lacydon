#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Domaine personnalisé d'un locataire sur la plateforme k3d (F9.11, 2026-10-11) — INSTALL.md §12.
#
#   dev/verrou.sh pile-a 30m -- dev/k3d/platform/checks/domaine-personnalise.sh [--domaine console.acme.test]
#
# K1  `customDomains` dans les valeurs du chart → un VirtualServer `Valid` pour l'hôte, et un
#     Certificate émis par cert-manager (Issuer `graal-issuer` du namespace) qui porte ce nom
# K2  à travers l'ingress, sous CE nom : le certificat servi le porte, la console (`/env.js`) et
#     l'API (lookup public) répondent
# K3  avant déclaration : `GET /api/v1/domains/<hôte>` → 404, et Keycloak REFUSE la redirection
#     `https://<hôte>/` du client `graal-ui` du realm du locataire (400)
# K4  l'administrateur déclare le domaine (`PATCH /style`, clé `custom_domain`) → le lookup rend le
#     locataire et son realm, et Keycloak ACCEPTE la redirection (formulaire de connexion, 200)
# K5  retrait : la clé vidée → la redirection est de nouveau refusée, le lookup rend 404 ; le chart
#     revient à sa révision d'avant (VirtualServer supprimé)
#
# Locataire : `graal-admin` (le seul de la plateforme k3d), `platform-admin` agit en administrateur
# (mot de passe lu dans dev/.env, jamais affiché ni passé en argument). Port-forwards éphémères ;
# contexte k3d-graal seul. La release est remise à sa révision d'avant, même en cas d'échec.
set -euo pipefail
# shellcheck source=../../../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../../../lib/common.sh"
verrou_attendu pile-a
need kubectl helm curl openssl python3

K3D_CONTEXT="${K3D_CONTEXT:-k3d-graal}"
NS=graal
DOMAIN="${GRAAL_K3D_DOMAIN:-graal.localhost}"
HOTE="console.acme.test"
TENANT=graal-admin
while [ $# -gt 0 ]; do
  case "$1" in
    --domaine) HOTE="$2"; shift 2 ;;
    *) die "option inconnue : $1" ;;
  esac
done
kx() { kubectl --context "$K3D_CONTEXT" "$@"; }
h() { helm --kube-context "$K3D_CONTEXT" "$@"; }

TMP="$(mktemp -d)"
PIDS="$TMP/pids"; : > "$PIDS"
VALEURS_AVANT="$TMP/valeurs-avant.yaml"
h -n "$NS" get values graal -o yaml > "$VALEURS_AVANT"
REVISION_AVANT="$(h -n "$NS" history graal -o json | python3 -c 'import json,sys; print(json.load(sys.stdin)[-1]["revision"])')"
remettre() {
  # La release revient EXACTEMENT à la révision d'avant (gabarits ET valeurs : elle a pu être
  # installée depuis un autre arbre que celui-ci).
  h -n "$NS" rollback graal "$REVISION_AVANT" --wait --timeout 10m >/dev/null 2>&1 \
    || warn "release NON remise à la révision $REVISION_AVANT : helm -n $NS rollback graal $REVISION_AVANT"
}
nettoyer() {
  [ -s "$PIDS" ] && xargs -r kill 2>/dev/null < "$PIDS"
  if [ -n "${JETON:-}" ] && [ -n "${lp_api:-}" ]; then
    retirer_domaine >/dev/null 2>&1 || true
  fi
  [ "${CHART_TOUCHE:-0}" = 1 ] && remettre
  rm -rf "$TMP"
}
trap nettoyer EXIT

kpf() { # <cible> <port> [ns] → port local (même contrat que deux-repliques.sh)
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
VERTS=0 ROUGES=0
verdict() {
  if [ "$1" = 0 ]; then VERTS=$((VERTS + 1)); printf '%s\n' "${C_GREEN}✔${C_OFF} $2"
  else ROUGES=$((ROUGES + 1)); printf '%s\n' "${C_RED}✘${C_OFF} $2"; fi
}
slug() { printf '%s' "$1" | tr '.' '-'; }

IMAGE="$(kx -n "$NS" get deploy graal-api -o jsonpath='{.spec.template.spec.containers[0].image}')"
log "graal-api : $IMAGE ; domaine : $HOTE ; révision du chart avant : $REVISION_AVANT"

# ── K1 : chart → VirtualServer + Certificate ────────────────────────────────────────────────────
CHART_TOUCHE=1
h -n "$NS" upgrade graal "$REPO_ROOT/deploy/graal" -f "$VALEURS_AVANT" \
  --set-string "customDomains[0].host=$HOTE" --wait --timeout 10m >/dev/null
VS="graal-domain-$(slug "$HOTE")"
etat=""
for _ in $(seq 1 60); do
  etat="$(kx -n "$NS" get virtualserver "$VS" -o jsonpath='{.status.state}' 2>/dev/null || true)"
  [ "$etat" = Valid ] && break
  sleep 2
done
CERT="graal-domain-$(slug "$HOTE")-certificate-secret"
pret=""
for _ in $(seq 1 90); do
  pret="$(kx -n "$NS" get certificate "$CERT" -o jsonpath='{.status.conditions[?(@.type=="Ready")].status}' 2>/dev/null || true)"
  [ "$pret" = True ] && break
  sleep 2
done
noms="$(kx -n "$NS" get certificate "$CERT" -o jsonpath='{.spec.dnsNames}' 2>/dev/null || true)"
verdict "$([ "$etat" = Valid ] && [ "$pret" = True ] && printf '%s' "$noms" | grep -q "$HOTE" && echo 0 || echo 1)" \
  "K1 VirtualServer $VS : $etat ; Certificate $CERT : Ready=$pret, dnsNames=$noms (Issuer $(kx -n "$NS" get certificate "$CERT" -o jsonpath='{.spec.issuerRef.name}' 2>/dev/null))"

# ── K2 : à travers l'ingress, sous le nom du locataire ──────────────────────────────────────────
INGRESS_SVC="$(kx get svc -A -l app.kubernetes.io/name=nginx-ingress -o jsonpath='{.items[0].metadata.namespace}/{.items[0].metadata.name}')"
lp_ing="$(kpf "svc/${INGRESS_SVC#*/}" 443 "${INGRESS_SVC%/*}")" || die "port-forward vers l'ingress impossible"
via() { # <hôte> <chemin> [curl…] → code HTTP, à travers l'ingress
  local hote=$1 chemin=$2; shift 2
  curl -sk -o "$TMP/corps" -w '%{http_code}' --max-time 20 --resolve "$hote:$lp_ing:127.0.0.1" "$@" "https://$hote:$lp_ing$chemin" || echo 000
}
san="$(openssl s_client -connect "127.0.0.1:$lp_ing" -servername "$HOTE" </dev/null 2>/dev/null \
  | openssl x509 -noout -ext subjectAltName 2>/dev/null | tr -d ' \n' || true)"
c_env="$(via "$HOTE" /env.js)"
c_lookup="$(via "$HOTE" "/api/v1/tenants/$TENANT?attribute=realm")"
REALM="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1])).get("realm",""))' "$TMP/corps" 2>/dev/null || true)"
verdict "$(printf '%s' "$san" | grep -q "DNS:$HOTE" && [ "$c_env" = 200 ] && [ "$c_lookup" = 200 ] && echo 0 || echo 1)" \
  "K2 sous $HOTE : certificat servi $san ; /env.js $c_env ; lookup public $c_lookup (realm $REALM)"
[ -n "$REALM" ] || die "realm du locataire $TENANT illisible"

# ── Jeton d'administrateur (platform-admin), par l'hôte d'identité de k3d ───────────────────────
umask 077
MDP="$(env_get PLATFORM_ADMIN_PASSWORD)"
[ -n "$MDP" ] || die "PLATFORM_ADMIN_PASSWORD absent de dev/.env"
printf 'grant_type=password&client_id=graal-ui&username=platform-admin&password=%s' \
  "$(python3 -c 'import sys,urllib.parse; print(urllib.parse.quote(sys.stdin.read().strip()))' <<< "$MDP")" > "$TMP/grant"
unset MDP
c_tok="$(via "identity.$DOMAIN" "/realms/$REALM/protocol/openid-connect/token" --data-binary "@$TMP/grant" \
  -H 'Content-Type: application/x-www-form-urlencoded')"
rm -f "$TMP/grant"
JETON="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["access_token"])' "$TMP/corps" 2>/dev/null || true)"
[ "$c_tok" = 200 ] && [ -n "$JETON" ] || die "jeton platform-admin refusé (HTTP $c_tok)"
lp_api="$(kpf svc/graal-api-svc 80)" || die "port-forward vers graal-api-svc impossible"
api() { # <méthode> <chemin> [corps JSON Patch] → code HTTP (corps dans $TMP/corps)
  local args=(-s -o "$TMP/corps" -w '%{http_code}' --max-time 60 -X "$1" -H "X-Tenant: $TENANT"
    -H 'Accept: application/vnd.graal.systems.v1.style+json' -K -)
  [ -n "${3:-}" ] && args+=(-H 'Content-Type: application/json-patch+json' --data-binary "$3")
  # Le jeton passe par un fichier de configuration curl sur l'entrée standard, jamais en argument.
  printf 'header = "Authorization: Bearer %s"\n' "$JETON" | curl "${args[@]}" "http://127.0.0.1:$lp_api$2" || echo 000
}
retirer_domaine() { api PATCH /api/v1/style '[{"op":"remove","path":"/metadata/custom_domain"}]'; }
autoriser() { # <redirect_uri> → code HTTP de la demande d'autorisation (200 formulaire, 400 refusée)
  local verif defi
  verif="$(openssl rand -hex 32)"
  defi="$(printf '%s' "$verif" | openssl dgst -sha256 -binary | openssl base64 -A | tr '+/' '-_' | tr -d '=')"
  via "identity.$DOMAIN" "/realms/$REALM/protocol/openid-connect/auth?client_id=graal-ui&response_type=code&scope=openid&code_challenge_method=S256&code_challenge=$defi&redirect_uri=$(python3 -c 'import sys,urllib.parse;print(urllib.parse.quote(sys.argv[1],safe=""))' "$1")"
}
lookup() { via "$HOTE" "/api/v1/domains/$HOTE"; }

# ── K3 : avant déclaration ──────────────────────────────────────────────────────────────────────
c_style="$(api GET /api/v1/style)"
deja="$(python3 -c 'import json,sys; print((json.load(open(sys.argv[1])).get("metadata") or {}).get("custom_domain",""))' "$TMP/corps" 2>/dev/null || true)"
[ -z "$deja" ] || die "le locataire $TENANT déclare déjà un domaine ($deja) : rien n'est modifié"
c_l0="$(lookup)"; c_a0="$(autoriser "https://$HOTE/")"
verdict "$([ "$c_style" = 200 ] && [ "$c_l0" = 404 ] && [ "$c_a0" = 400 ] && echo 0 || echo 1)" \
  "K3 avant déclaration : lookup $c_l0 (attendu 404), redirection https://$HOTE/ → Keycloak $c_a0 (attendu 400)"

# ── K4 : déclaration par l'administrateur ───────────────────────────────────────────────────────
op="add"; python3 -c 'import json,sys; sys.exit(0 if json.load(open(sys.argv[1])).get("metadata") else 1)' "$TMP/corps" 2>/dev/null \
  && corps="[{\"op\":\"add\",\"path\":\"/metadata/custom_domain\",\"value\":\"$HOTE\"}]" \
  || corps="[{\"op\":\"$op\",\"path\":\"/metadata\",\"value\":{\"custom_domain\":\"$HOTE\"}}]"
c_patch="$(api PATCH /api/v1/style "$corps")"
c_l1="$(lookup)"; trouve="$(tr -d '\n' < "$TMP/corps" | cut -c1-160)"
c_a1="$(autoriser "https://$HOTE/")"
grep -q 'kc-form-login\|id="kc-form\|name="username"' "$TMP/corps" && formulaire=oui || formulaire=non
verdict "$([ "$c_patch" = 200 ] && [ "$c_l1" = 200 ] && printf '%s' "$trouve" | grep -q "\"$TENANT\"" && [ "$c_a1" = 200 ] && [ "$formulaire" = oui ] && echo 0 || echo 1)" \
  "K4 PATCH /style $c_patch ; lookup $c_l1 $trouve ; redirection https://$HOTE/ → Keycloak $c_a1 (formulaire de connexion : $formulaire)"

# ── K5 : retrait ────────────────────────────────────────────────────────────────────────────────
c_del="$(retirer_domaine)"
c_l2="$(lookup)"; c_a2="$(autoriser "https://$HOTE/")"
JETON=""
remettre; CHART_TOUCHE=0
absent="$(kx -n "$NS" get virtualserver "$VS" -o name 2>/dev/null || true)"
verdict "$([ "$c_del" = 200 ] && [ "$c_l2" = 404 ] && [ "$c_a2" = 400 ] && [ -z "$absent" ] && echo 0 || echo 1)" \
  "K5 retrait : PATCH $c_del ; lookup $c_l2 ; redirection → Keycloak $c_a2 ; VirtualServer ${absent:-supprimé} (release remise à la révision $REVISION_AVANT)"

printf '\n%s verts, %s rouges (%s, %s)\n' "$VERTS" "$ROUGES" "$IMAGE" "$HOTE"
[ "$ROUGES" -eq 0 ]
