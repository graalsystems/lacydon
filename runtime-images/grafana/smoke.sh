#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke grafana: simulated PSA restricted (--cap-drop=ALL, no-new-privileges, WITHOUT --user),
# read-only root (--read-only + tmpfs on /tmp, /workspace and HOME, like the
# pod's emptyDirs), then:
#   1. server started with the default command, /api/health answers 200, listening on
#      127.0.0.1:3000 only;
#   2. native JWT authentication (§4.2), configured as the deployment would:
#      throwaway ES256 key, JWKS mounted as a file (in production: graal-api's JWKS URL),
#      X-Graal-Assertion header, expected iss/aud. A valid JWT opens /api/user under the
#      `sub`; without token, with another audience or expired: 401.
# Host prerequisites: openssl, xxd, base64.
# Usage: runtime-images/grafana/smoke.sh [image]   (default graal-rt-test/grafana:13.2.2)
set -euo pipefail

IMG="${1:-graal-rt-test/grafana:13.2.2}"
NAME="graal-rt-smoke-grafana-$$"
W=$(mktemp -d)
PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RO=(--read-only
    --tmpfs /tmp:rw,exec,mode=1777
    --tmpfs /workspace:rw,exec,mode=1777
    --tmpfs /home/graal:rw,exec,mode=1777)
AUD="unit:smoke"
ISS="graal-apps-gateway"

fail() { echo "FAILED: $*" >&2; docker logs --tail 40 "$NAME" >&2 2>/dev/null || true; exit 1; }
cleanup() { docker rm -f "$NAME" >/dev/null 2>&1 || true; rm -rf "$W"; }
trap cleanup EXIT

listeners() {
  docker exec "$NAME" sh -c 'cat /proc/net/tcp /proc/net/tcp6 2>/dev/null' \
    | awk '$4 == "0A" { print $2 }' | sort -u | while IFS=: read -r ip port; do
      p=$((16#$port))
      case ${#ip} in
        8) a="$((16#${ip:6:2})).$((16#${ip:4:2})).$((16#${ip:2:2})).$((16#${ip:0:2}))" ;;
        *) case $ip in
             00000000000000000000000000000000) a="[::]" ;;
             00000000000000000000000001000000) a="[::1]" ;;
             0000000000000000FFFF00000100007F) a="[::ffff:127.0.0.1]" ;;
             *) a="[$ip]" ;;
           esac ;;
      esac
      echo "$a:$p"
    done
}

# --- ES256 JWT with openssl only -----------------------------------------------------
b64url() { base64 -w0 | tr '+/' '-_' | tr -d '='; }
openssl ecparam -name prime256v1 -genkey -noout -out "$W/key.pem" 2>/dev/null
pub=$(openssl ec -in "$W/key.pem" -pubout -outform DER 2>/dev/null | tail -c 64 | xxd -p -c 64)
X=$(printf '%s' "${pub:0:64}" | xxd -r -p | b64url)
Y=$(printf '%s' "${pub:64:64}" | xxd -r -p | b64url)
printf '{"keys":[{"kty":"EC","crv":"P-256","use":"sig","alg":"ES256","kid":"smoke","x":"%s","y":"%s"}]}' \
  "$X" "$Y" > "$W/jwks.json"
chmod 0644 "$W/jwks.json"
jwt() { # $1 = aud, $2 = exp (epoch)
  local h p ints r s
  h=$(printf '{"alg":"ES256","typ":"JWT","kid":"smoke"}' | b64url)
  p=$(printf '{"iss":"%s","aud":"%s","sub":"alice","iat":%s,"exp":%s}' "$ISS" "$1" "$(date +%s)" "$2" | b64url)
  ints=$(printf '%s.%s' "$h" "$p" | openssl dgst -sha256 -sign "$W/key.pem" \
         | openssl asn1parse -inform DER | awk -F: '/INTEGER/ { print $NF }')
  r=$(sed -n 1p <<<"$ints"); s=$(sed -n 2p <<<"$ints")
  printf '%s.%s.%s' "$h" "$p" "$(printf '%064s%064s' "$r" "$s" | tr ' ' 0 | xxd -r -p | b64url)"
}
code() { # $1 = token ('' = none) -> HTTP code of /api/user
  if [ -n "$1" ]; then
    docker exec "$NAME" curl -s -o /dev/null -w '%{http_code}' -H "X-Graal-Assertion: $1" http://127.0.0.1:3000/api/user
  else
    docker exec "$NAME" curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:3000/api/user
  fi
}

echo "== default identity (without --user)"
uid=$(docker run --rm "${PSA[@]}" "$IMG" id -u)
[ "$uid" = 10001 ] || fail "id -u = $uid, expected 10001"
# set -e: a missing or broken curl (unseal init, §6.4) makes the smoke fail, not just print a message.
docker run --rm "${PSA[@]}" "$IMG" sh -c 'set -e; id; curl --version >/dev/null; curl --version | head -1; test -x /usr/bin/tini; echo "tini: /usr/bin/tini"; grafana --version' || fail "curl, tini or grafana missing"

echo "== startup, default command + native JWT (read-only root)"
docker run -d --name "$NAME" "${PSA[@]}" "${RO[@]}" \
  -v "$W/jwks.json:/etc/graal/jwks.json:ro" \
  -e GF_AUTH_JWT_ENABLED=true \
  -e GF_AUTH_JWT_HEADER_NAME=X-Graal-Assertion \
  -e GF_AUTH_JWT_JWK_SET_FILE=/etc/graal/jwks.json \
  -e GF_AUTH_JWT_USERNAME_CLAIM=sub \
  -e GF_AUTH_JWT_EMAIL_CLAIM=sub \
  -e "GF_AUTH_JWT_EXPECT_CLAIMS={\"iss\":\"$ISS\",\"aud\":\"$AUD\"}" \
  -e GF_AUTH_JWT_AUTO_SIGN_UP=true \
  "$IMG" >/dev/null
pid1=$(docker exec "$NAME" cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1, expected tini"
echo "PID 1 = $pid1"

for _ in $(seq 1 60); do
  if docker exec "$NAME" curl -fsS -o /dev/null http://127.0.0.1:3000/api/health 2>/dev/null; then
    ready=1; break
  fi
  sleep 2
done
[ "${ready:-0}" = 1 ] || fail "server not ready after 120 s"
echo "/api/health : $(docker exec "$NAME" curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:3000/api/health)"

echo "== listening"
L=$(listeners); echo "$L"
grep -qx '127.0.0.1:3000' <<<"$L" || fail "3000 not on 127.0.0.1"
if grep -Eq '^(0\.0\.0\.0|\[::\]):3000$' <<<"$L"; then fail "3000 exposed beyond loopback"; fi

echo "== JWT native"
now=$(date +%s)
ok=$(jwt "$AUD" $((now + 60))); other=$(jwt "unit:other" $((now + 60))); old=$(jwt "$AUD" $((now - 120)))
c_ok=$(code "$ok"); c_none=$(code ""); c_other=$(code "$other"); c_old=$(code "$old")
echo "valid=$c_ok without=$c_none other-aud=$c_other expired=$c_old"
[ "$c_ok" = 200 ] || fail "valid JWT refused ($c_ok)"
[ "$c_none" = 401 ] && [ "$c_other" = 401 ] && [ "$c_old" = 401 ] || fail "an invalid JWT was accepted"
login=$(docker exec "$NAME" curl -s -H "X-Graal-Assertion: $ok" http://127.0.0.1:3000/api/user \
        | sed -n 's/.*"login":"\([^"]*\)".*/\1/p')
[ "$login" = alice ] || fail "login '$login', expected alice"
echo "user: $login"

echo "OK grafana: uid 10001, tini PID 1, RO root, 127.0.0.1:3000, HTTP 200, native JWT (1 accepted, 3 refused)"
