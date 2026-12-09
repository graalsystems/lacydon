#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh — unit-guard (Envoy + jwt_authn), sous contrainte PSA restricted simulée.
#
#   runtime-images/unit-guard/smoke.sh [image]      (défaut : graal-rt-test/unit-guard:1.39.1)
#
# Jamais de --user : on prouve l'identité PAR DÉFAUT (10001). Toujours
# --cap-drop=ALL --security-opt=no-new-privileges ; `guard` tourne en --read-only.
#
# Mise en scène d'un pod exposé (§4.1) : un conteneur « app » (la même image, Envoy
# en second rôle) tient l'espace réseau du pod et sert, sur 127.0.0.1 seulement,
# l'application (qui renvoie les en-têtes reçus) et la JWKS « de graal-api » ;
# `guard` rejoint cet espace réseau avec envoy.example.yaml rendu (JWKS DISTANTE,
# comme en production) ; un client, sur le réseau Docker, appelle <ip du pod>:8443.
# Les JWT ES256 sont signés sur l'hôte avec une clé jetable (openssl).
#
# Ce qui est vérifié : identité, tini en PID 1, version d'Envoy, validation de la
# configuration ; sans JWT -> 401 ; JWT valide -> 200, identité = `sub`, assertion
# non relayée, en-tête d'identité forgé par le client écrasé (et retiré quand le JWT
# n'a pas de `sub`) ; JWT expiré, sans exp,
# mauvais émetteur, mauvaise clé, ou présenté dans Authorization ou en paramètre
# d'URL -> 401 ; mauvaise
# audience -> 403 ; port de l'application et port d'administration injoignables de
# l'extérieur du pod.
#
# Dépendances hôte : docker, openssl, python3 (bibliothèque standard seulement).
set -euo pipefail

IMAGE="${1:-graal-rt-test/unit-guard:1.39.1}"
HERE="$(cd "$(dirname "$0")" && pwd)"
PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
AUD="unit:smoke-42"
APP_PORT=8080
JWKS_PORT=18080

WORK="$(mktemp -d)"
TAG="graal-rt-test-unit-guard-$$"
cleanup() {
  docker rm -f "$TAG-guard" "$TAG-app" >/dev/null 2>&1 || true
  rm -rf "$WORK"
}
trap cleanup EXIT

fail=0
pass() { printf 'PASS  %s\n' "$1"; }
ko()   { printf 'FAIL  %s\n' "$1"; fail=1; }
expect() { if [ "$2" = "$3" ]; then pass "$1 = $3"; else ko "$1 : attendu [$2], obtenu [$3]"; fi; }
run() { docker run --rm "${PSA[@]}" "$@"; }

echo "== $IMAGE"

# 1. Identité, PID 1, version -----------------------------------------------------
expect "id -u (défaut)" 10001 "$(run "$IMAGE" id -u)"
expect "id -g (défaut)" 10001 "$(run "$IMAGE" id -g)"
expect "PID 1" tini "$(run "$IMAGE" cat /proc/1/comm)"
v="$(run "$IMAGE" curl --version | head -1 | cut -d' ' -f2)"
if [ -n "$v" ]; then pass "curl présent ($v)"; else ko "curl absent"; fi
expect "version Envoy" 1.39.1 "$(run "$IMAGE" envoy --version | sed -nE 's#.*/([0-9]+\.[0-9]+\.[0-9]+)/.*#\1#p')"

# 2. Clés et jetons (hôte) ------------------------------------------------------
openssl ecparam -name prime256v1 -genkey -noout -out "$WORK/cle.pem" 2>/dev/null
openssl ecparam -name prime256v1 -genkey -noout -out "$WORK/autre.pem" 2>/dev/null
python3 - "$WORK" "$AUD" <<'EOF'
import base64, json, subprocess, sys, time
work, aud = sys.argv[1], sys.argv[2]

def b64u(b):
    return base64.urlsafe_b64encode(b).rstrip(b"=").decode()

def point(pem):
    der = subprocess.run(["openssl", "ec", "-in", pem, "-pubout", "-outform", "DER"],
                         capture_output=True, check=True).stdout
    pt = der[-65:]
    assert pt[0] == 4
    return pt[1:33], pt[33:]

def raw_sig(der):
    # ECDSA-Sig-Value DER (SEQUENCE { INTEGER r, INTEGER s }) -> r || s sur 32 octets
    assert der[0] == 0x30
    i = 2 if der[1] < 0x80 else 2 + (der[1] & 0x7F)
    out = b""
    for _ in range(2):
        assert der[i] == 0x02
        n = der[i + 1]
        out += der[i + 2:i + 2 + n].lstrip(b"\x00").rjust(32, b"\x00")
        i += 2 + n
    return out

def jwt(pem, claims):
    head = b64u(json.dumps({"alg": "ES256", "typ": "JWT", "kid": "gw-1"}).encode())
    body = b64u(json.dumps(claims).encode())
    signing_input = f"{head}.{body}".encode()
    der = subprocess.run(["openssl", "dgst", "-sha256", "-sign", pem],
                         input=signing_input, capture_output=True, check=True).stdout
    return f"{head}.{body}.{b64u(raw_sig(der))}"

x, y = point(f"{work}/cle.pem")
with open(f"{work}/jwks.json", "w") as f:
    json.dump({"keys": [{"kty": "EC", "crv": "P-256", "alg": "ES256", "use": "sig",
                         "kid": "gw-1", "x": b64u(x), "y": b64u(y)}]}, f)

now = int(time.time())
base = {"iss": "graal-apps-gateway", "aud": aud, "sub": "alice", "iat": now, "exp": now + 60}
cle, autre = f"{work}/cle.pem", f"{work}/autre.pem"
jetons = {
    "OK": jwt(cle, base),
    "AUD": jwt(cle, {**base, "aud": "unit:autre"}),
    "EXP": jwt(cle, {**base, "iat": now - 700, "exp": now - 600}),
    "NOEXP": jwt(cle, {k: v for k, v in base.items() if k != "exp"}),
    "ISS": jwt(cle, {**base, "iss": "quelqu-un-d-autre"}),
    "CLE": jwt(autre, base),
    "NOSUB": jwt(cle, {k: v for k, v in base.items() if k != "sub"}),
}
with open(f"{work}/jetons.env", "w") as f:
    for k, v in jetons.items():
        f.write(f"JWT_{k}={v}\n")
EOF

# 3. Configurations : guard = envoy.example.yaml rendu ; app = Envoy de test ------
mkdir -p "$WORK/guard" "$WORK/app"
sed -e "s/__AUDIENCE__/$AUD/g" \
    -e "s/__APP_PORT__/$APP_PORT/g" \
    -e "s/__IDENTITY_HEADER__/x-graal-user/g" \
    -e "s/__JWKS_HOST__/127.0.0.1/g" \
    -e "s/__JWKS_PORT__/$JWKS_PORT/g" \
    "$HERE/envoy.example.yaml" > "$WORK/guard/envoy.yaml"
if grep -q '__[A-Z_]*__' "$WORK/guard/envoy.yaml"; then ko "jeton non remplacé dans le gabarit"; fi

JWKS_JSON="$(cat "$WORK/jwks.json")"
cat > "$WORK/app/envoy.yaml" <<EOF
# « Application » et « graal-api » du pod de test, sur 127.0.0.1 seulement.
static_resources:
  listeners:
  - name: app
    address: { socket_address: { address: 127.0.0.1, port_value: $APP_PORT } }
    filter_chains:
    - filters:
      - name: envoy.filters.network.http_connection_manager
        typed_config:
          "@type": type.googleapis.com/envoy.extensions.filters.network.http_connection_manager.v3.HttpConnectionManager
          stat_prefix: app
          route_config:
            virtual_hosts:
            - name: app
              domains: ["*"]
              routes:
              - match: { prefix: "/" }
                direct_response: { status: 200, body: { inline_string: "app" } }
                response_headers_to_add:
                - header: { key: x-echo-user, value: "[%REQ(x-graal-user)%]" }
                - header: { key: x-echo-assertion, value: "[%REQ(x-graal-assertion)%]" }
          http_filters:
          - name: envoy.filters.http.router
            typed_config: { "@type": type.googleapis.com/envoy.extensions.filters.http.router.v3.Router }
  - name: jwks
    address: { socket_address: { address: 127.0.0.1, port_value: $JWKS_PORT } }
    filter_chains:
    - filters:
      - name: envoy.filters.network.http_connection_manager
        typed_config:
          "@type": type.googleapis.com/envoy.extensions.filters.network.http_connection_manager.v3.HttpConnectionManager
          stat_prefix: jwks
          route_config:
            virtual_hosts:
            - name: jwks
              domains: ["*"]
              routes:
              - match: { path: "/.well-known/graal-gateway-jwks.json" }
                direct_response: { status: 200, body: { inline_string: '$JWKS_JSON' } }
                response_headers_to_add:
                - header: { key: content-type, value: application/json }
          http_filters:
          - name: envoy.filters.http.router
            typed_config: { "@type": type.googleapis.com/envoy.extensions.filters.http.router.v3.Router }
EOF
chmod 0755 "$WORK" "$WORK/guard" "$WORK/app"
chmod 0644 "$WORK/guard/envoy.yaml" "$WORK/app/envoy.yaml"

# 4. Validation du gabarit rendu -----------------------------------------------
if out="$(run --read-only -v "$WORK/guard:/etc/envoy:ro" "$IMAGE" \
            envoy --mode validate -c /etc/envoy/envoy.yaml 2>&1)"; then
  pass "envoy --mode validate (gabarit rendu)"
else
  ko "envoy --mode validate"; printf '%s\n' "$out" | tail -20
fi

# 5. Le « pod » : app (tient l'espace réseau), puis guard, puis un client externe ---
docker run -d --name "$TAG-app" "${PSA[@]}" --read-only \
  -v "$WORK/app:/etc/envoy:ro" "$IMAGE" >/dev/null
docker run -d --name "$TAG-guard" "${PSA[@]}" --read-only \
  --network "container:$TAG-app" -v "$WORK/guard:/etc/envoy:ro" "$IMAGE" >/dev/null
IP="$(docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' "$TAG-app")"
expect "guard : PID 1" tini "$(docker exec "$TAG-guard" cat /proc/1/comm)"
expect "guard : uid du processus envoy" 10001 "$(docker exec "$TAG-guard" sh -c '
  for p in /proc/[0-9]*; do
    [ "$(cat "$p/comm" 2>/dev/null)" = envoy ] && awk "/^Uid:/ { print \$2 }" "$p/status"
  done' | head -1)"

# shellcheck disable=SC2016
CLIENT='
req() { # req <nom> [en-têtes curl…]
  n=$1; shift
  h=$(curl -s -o /dev/null -D - --max-time 5 "$@" "http://$IP:8443/w/42/" | tr -d "\r")
  code=$(printf "%s\n" "$h" | sed -n "1s/^HTTP[^ ]* \([0-9]*\).*/\1/p")
  user=$(printf "%s\n" "$h" | sed -n "s/^x-echo-user: //Ip")
  assertion=$(printf "%s\n" "$h" | sed -n "s/^x-echo-assertion: //Ip")
  echo "$n=${code:-000}|$user|$assertion"
}
for _ in $(seq 1 50); do
  c=$(curl -s -o /dev/null -w "%{http_code}" --max-time 2 "http://$IP:8443/" || true)
  [ "$c" = 401 ] && break; sleep 0.2
done
req sans_jwt
req valide       -H "X-Graal-Assertion: $JWT_OK"
req valide_forge -H "X-Graal-Assertion: $JWT_OK" -H "X-Graal-User: mallory"
req forge_seul   -H "X-Graal-User: mallory"
req sans_sub     -H "X-Graal-Assertion: $JWT_NOSUB" -H "X-Graal-User: mallory"
req audience     -H "X-Graal-Assertion: $JWT_AUD"
req expire       -H "X-Graal-Assertion: $JWT_EXP"
req sans_exp     -H "X-Graal-Assertion: $JWT_NOEXP"
req emetteur     -H "X-Graal-Assertion: $JWT_ISS"
req autre_cle    -H "X-Graal-Assertion: $JWT_CLE"
req bearer       -H "Authorization: Bearer $JWT_OK"
echo "query=$(curl -s -o /dev/null -w "%{http_code}" --max-time 5 "http://$IP:8443/w/42/?access_token=$JWT_OK" || true)"
echo "port_app=$(curl -s -o /dev/null -w "%{http_code}" --max-time 3 "http://$IP:'"$APP_PORT"'/" || true)"
echo "port_admin=$(curl -s -o /dev/null -w "%{http_code}" --max-time 3 "http://$IP:9901/" || true)"
'
out="$(run --env-file "$WORK/jetons.env" -e IP="$IP" "$IMAGE" sh -c "$CLIENT")"
get() { printf '%s\n' "$out" | sed -n "s/^$1=//p"; }

expect "sans JWT -> 401" "401||" "$(get sans_jwt)"
expect "JWT valide -> 200, identité = sub, assertion retirée" "200|[alice]|[]" "$(get valide)"
expect "JWT valide + X-Graal-User forgé -> identité = sub" "200|[alice]|[]" "$(get valide_forge)"
expect "X-Graal-User forgé sans JWT -> 401" "401||" "$(get forge_seul)"
# JWT valide mais sans `sub` : claim_to_headers n'écrit rien, et l'en-tête forgé ne doit
# pas atteindre l'application. Contrôle négatif fait le 2026-09-28 : sans le filtre
# header_mutation, ce cas passe aussi (jwt_authn 1.39 retire de lui-même les en-têtes
# de claim_to_headers reçus du client) ; header_mutation est une seconde barrière.
expect "JWT sans sub + X-Graal-User forgé -> aucune identité relayée" "200|[]|[]" "$(get sans_sub)"
expect "mauvaise audience -> 403" "403||" "$(get audience)"
expect "JWT expiré -> 401" "401||" "$(get expire)"
expect "JWT sans exp -> 401" "401||" "$(get sans_exp)"
expect "mauvais émetteur -> 401" "401||" "$(get emetteur)"
expect "signé par une autre clé -> 401" "401||" "$(get autre_cle)"
expect "JWT dans Authorization (et non X-Graal-Assertion) -> 401" "401||" "$(get bearer)"
expect "JWT en paramètre d'URL (access_token) -> 401" 401 "$(get query)"
expect "port de l'application ($APP_PORT) injoignable hors du pod" 000 "$(get port_app)"
expect "pas d'interface d'administration (9901)" 000 "$(get port_admin)"

if [ "$fail" -ne 0 ]; then
  echo "--- journaux guard"; docker logs "$TAG-guard" 2>&1 | tail -20
fi

echo
if [ "$fail" -eq 0 ]; then echo "SMOKE OK  $IMAGE"; else echo "SMOKE KO  $IMAGE"; fi
exit "$fail"
