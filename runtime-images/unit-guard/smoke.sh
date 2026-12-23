#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh — unit-guard (Envoy + jwt_authn), under a simulated PSA restricted constraint.
#
#   runtime-images/unit-guard/smoke.sh [image]      (default: graal-rt-test/unit-guard:1.39.1)
#
# Never --user: we prove the DEFAULT identity (10001). Always
# --cap-drop=ALL --security-opt=no-new-privileges; `guard` runs with --read-only.
#
# Staging of an exposed pod (§4.1): an "app" container (the same image, Envoy
# in a second role) holds the pod’s network namespace and serves, on 127.0.0.1 only,
# the application (which returns the received headers) and the "graal-api" JWKS;
# `guard` joins that network namespace with envoy.example.yaml rendered (REMOTE JWKS,
# as in production); a client, on the Docker network, calls <pod ip>:8443.
# The ES256 JWTs are signed on the host with a throwaway key (openssl).
#
# What is verified: identity, tini as PID 1, Envoy version, validation of the
# configuration; without a JWT -> 401; valid JWT -> 200, identity = `sub`, assertion
# not forwarded, identity header forged by the client overwritten (and removed when the JWT
# has no `sub`); JWT expired, without exp,
# wrong issuer, wrong key, or presented in Authorization or as a URL
# parameter -> 401; wrong
# audience -> 403; application port and administration port unreachable from
# outside the pod.
#
# Host dependencies: docker, openssl, python3 (standard library only).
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
expect() { if [ "$2" = "$3" ]; then pass "$1 = $3"; else ko "$1: expected [$2], got [$3]"; fi; }
run() { docker run --rm "${PSA[@]}" "$@"; }

echo "== $IMAGE"

# 1. Identity, PID 1, version -----------------------------------------------------
expect "id -u (default)" 10001 "$(run "$IMAGE" id -u)"
expect "id -g (default)" 10001 "$(run "$IMAGE" id -g)"
expect "PID 1" tini "$(run "$IMAGE" cat /proc/1/comm)"
v="$(run "$IMAGE" curl --version | head -1 | cut -d' ' -f2)"
if [ -n "$v" ]; then pass "curl present ($v)"; else ko "curl missing"; fi
expect "version Envoy" 1.39.1 "$(run "$IMAGE" envoy --version | sed -nE 's#.*/([0-9]+\.[0-9]+\.[0-9]+)/.*#\1#p')"

# 2. Keys and tokens (host) -----------------------------------------------------
openssl ecparam -name prime256v1 -genkey -noout -out "$WORK/key.pem" 2>/dev/null
openssl ecparam -name prime256v1 -genkey -noout -out "$WORK/other.pem" 2>/dev/null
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
    # ECDSA-Sig-Value DER (SEQUENCE { INTEGER r, INTEGER s }) -> r || s on 32 bytes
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

x, y = point(f"{work}/key.pem")
with open(f"{work}/jwks.json", "w") as f:
    json.dump({"keys": [{"kty": "EC", "crv": "P-256", "alg": "ES256", "use": "sig",
                         "kid": "gw-1", "x": b64u(x), "y": b64u(y)}]}, f)

now = int(time.time())
base = {"iss": "graal-apps-gateway", "aud": aud, "sub": "alice", "iat": now, "exp": now + 60}
key_name, other = f"{work}/key.pem", f"{work}/other.pem"
tokens = {
    "OK": jwt(key_name, base),
    "AUD": jwt(key_name, {**base, "aud": "unit:other"}),
    "EXP": jwt(key_name, {**base, "iat": now - 700, "exp": now - 600}),
    "NOEXP": jwt(key_name, {k: v for k, v in base.items() if k != "exp"}),
    "ISS": jwt(key_name, {**base, "iss": "someone-else"}),
    "KEY": jwt(other, base),
    "NOSUB": jwt(key_name, {k: v for k, v in base.items() if k != "sub"}),
}
with open(f"{work}/tokens.env", "w") as f:
    for k, v in tokens.items():
        f.write(f"JWT_{k}={v}\n")
EOF

# 3. Configurations: guard = envoy.example.yaml rendered; app = test Envoy -------
mkdir -p "$WORK/guard" "$WORK/app"
sed -e "s/__AUDIENCE__/$AUD/g" \
    -e "s/__APP_PORT__/$APP_PORT/g" \
    -e "s/__IDENTITY_HEADER__/x-graal-user/g" \
    -e "s/__JWKS_HOST__/127.0.0.1/g" \
    -e "s/__JWKS_PORT__/$JWKS_PORT/g" \
    "$HERE/envoy.example.yaml" > "$WORK/guard/envoy.yaml"
if grep -q '__[A-Z_]*__' "$WORK/guard/envoy.yaml"; then ko "placeholder not replaced in the template"; fi

JWKS_JSON="$(cat "$WORK/jwks.json")"
cat > "$WORK/app/envoy.yaml" <<EOF
# "Application" and "graal-api" of the test pod, on 127.0.0.1 only.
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

# 4. Validation of the rendered template ---------------------------------------
if out="$(run --read-only -v "$WORK/guard:/etc/envoy:ro" "$IMAGE" \
            envoy --mode validate -c /etc/envoy/envoy.yaml 2>&1)"; then
  pass "envoy --mode validate (rendered template)"
else
  ko "envoy --mode validate"; printf '%s\n' "$out" | tail -20
fi

# 5. The "pod": app (holds the network namespace), then guard, then an external client ---
docker run -d --name "$TAG-app" "${PSA[@]}" --read-only \
  -v "$WORK/app:/etc/envoy:ro" "$IMAGE" >/dev/null
docker run -d --name "$TAG-guard" "${PSA[@]}" --read-only \
  --network "container:$TAG-app" -v "$WORK/guard:/etc/envoy:ro" "$IMAGE" >/dev/null
IP="$(docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' "$TAG-app")"
expect "guard: PID 1" tini "$(docker exec "$TAG-guard" cat /proc/1/comm)"
expect "guard: uid of the envoy process" 10001 "$(docker exec "$TAG-guard" sh -c '
  for p in /proc/[0-9]*; do
    [ "$(cat "$p/comm" 2>/dev/null)" = envoy ] && awk "/^Uid:/ { print \$2 }" "$p/status"
  done' | head -1)"

# shellcheck disable=SC2016
CLIENT='
req() { # req <name> [curl headers…]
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
req without_jwt
req valid       -H "X-Graal-Assertion: $JWT_OK"
req valid_forge -H "X-Graal-Assertion: $JWT_OK" -H "X-Graal-User: mallory"
req forge_alone   -H "X-Graal-User: mallory"
req without_sub     -H "X-Graal-Assertion: $JWT_NOSUB" -H "X-Graal-User: mallory"
req audience     -H "X-Graal-Assertion: $JWT_AUD"
req expire       -H "X-Graal-Assertion: $JWT_EXP"
req without_exp     -H "X-Graal-Assertion: $JWT_NOEXP"
req emetteur     -H "X-Graal-Assertion: $JWT_ISS"
req other_key    -H "X-Graal-Assertion: $JWT_KEY"
req bearer       -H "Authorization: Bearer $JWT_OK"
echo "query=$(curl -s -o /dev/null -w "%{http_code}" --max-time 5 "http://$IP:8443/w/42/?access_token=$JWT_OK" || true)"
echo "port_app=$(curl -s -o /dev/null -w "%{http_code}" --max-time 3 "http://$IP:'"$APP_PORT"'/" || true)"
echo "port_admin=$(curl -s -o /dev/null -w "%{http_code}" --max-time 3 "http://$IP:9901/" || true)"
'
out="$(run --env-file "$WORK/tokens.env" -e IP="$IP" "$IMAGE" sh -c "$CLIENT")"
get() { printf '%s\n' "$out" | sed -n "s/^$1=//p"; }

expect "without JWT -> 401" "401||" "$(get without_jwt)"
expect "valid JWT -> 200, identity = sub, assertion stripped" "200|[alice]|[]" "$(get valid)"
expect "valid JWT + forged X-Graal-User -> identity = sub" "200|[alice]|[]" "$(get valid_forge)"
expect "forged X-Graal-User without JWT -> 401" "401||" "$(get forge_alone)"
# Valid JWT but without `sub`: claim_to_headers writes nothing, and the forged header must
# not reach the application. Negative control done on 2026-09-28: without the
# header_mutation filter, this case passes too (jwt_authn 1.39 strips by itself the
# claim_to_headers headers received from the client); header_mutation is a second barrier.
expect "JWT without sub + forged X-Graal-User -> no identity forwarded" "200|[]|[]" "$(get without_sub)"
expect "bad audience -> 403" "403||" "$(get audience)"
expect "expired JWT -> 401" "401||" "$(get expire)"
expect "JWT without exp -> 401" "401||" "$(get without_exp)"
expect "wrong issuer -> 401" "401||" "$(get emetteur)"
expect "signed by another key -> 401" "401||" "$(get other_key)"
expect "JWT in Authorization (and not X-Graal-Assertion) -> 401" "401||" "$(get bearer)"
expect "JWT as a URL parameter (access_token) -> 401" 401 "$(get query)"
expect "application port ($APP_PORT) unreachable from outside the pod" 000 "$(get port_app)"
expect "no administration interface (9901)" 000 "$(get port_admin)"

if [ "$fail" -ne 0 ]; then
  echo "--- logs guard"; docker logs "$TAG-guard" 2>&1 | tail -20
fi

echo
if [ "$fail" -eq 0 ]; then echo "SMOKE OK  $IMAGE"; else echo "SMOKE KO  $IMAGE"; fi
exit "$fail"
