#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke grafana — PSA restricted simulé (--cap-drop=ALL, no-new-privileges, SANS --user),
# racine en lecture seule (--read-only + tmpfs sur /tmp, /workspace et HOME, comme les
# emptyDir du pod), puis :
#   1. serveur démarré avec la commande par défaut, /api/health répond 200, écoute sur
#      127.0.0.1:3000 seulement ;
#   2. authentification JWT native (§4.2), configurée comme le ferait le déploiement :
#      clé ES256 jetable, JWKS monté en fichier (en production : l'URL JWKS de graal-api),
#      en-tête X-Graal-Assertion, iss/aud attendus. Un JWT valide ouvre /api/user sous le
#      `sub` ; sans jeton, avec une autre audience ou expiré : 401.
# Prérequis hôte : openssl, xxd, base64.
# Usage : runtime-images/grafana/smoke.sh [image]   (défaut graal-rt-test/grafana:13.2.2)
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

fail() { echo "ÉCHEC: $*" >&2; docker logs --tail 40 "$NAME" >&2 2>/dev/null || true; exit 1; }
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

# --- JWT ES256 avec openssl seul -----------------------------------------------------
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
code() { # $1 = jeton ('' = aucun) -> code HTTP de /api/user
  if [ -n "$1" ]; then
    docker exec "$NAME" curl -s -o /dev/null -w '%{http_code}' -H "X-Graal-Assertion: $1" http://127.0.0.1:3000/api/user
  else
    docker exec "$NAME" curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:3000/api/user
  fi
}

echo "== identité par défaut (sans --user)"
uid=$(docker run --rm "${PSA[@]}" "$IMG" id -u)
[ "$uid" = 10001 ] || fail "id -u = $uid, attendu 10001"
# set -e : un curl absent ou cassé (init unseal, §6.4) fait échouer le smoke, pas seulement un message.
docker run --rm "${PSA[@]}" "$IMG" sh -c 'set -e; id; curl --version >/dev/null; curl --version | head -1; test -x /usr/bin/tini; echo "tini: /usr/bin/tini"; grafana --version' || fail "curl, tini ou grafana absent"

echo "== démarrage, commande par défaut + JWT natif (racine en lecture seule)"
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
[ "$pid1" = tini ] || fail "PID 1 = $pid1, attendu tini"
echo "PID 1 = $pid1"

for _ in $(seq 1 60); do
  if docker exec "$NAME" curl -fsS -o /dev/null http://127.0.0.1:3000/api/health 2>/dev/null; then
    ready=1; break
  fi
  sleep 2
done
[ "${ready:-0}" = 1 ] || fail "serveur non prêt après 120 s"
echo "/api/health : $(docker exec "$NAME" curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:3000/api/health)"

echo "== écoute"
L=$(listeners); echo "$L"
grep -qx '127.0.0.1:3000' <<<"$L" || fail "3000 pas sur 127.0.0.1"
if grep -Eq '^(0\.0\.0\.0|\[::\]):3000$' <<<"$L"; then fail "3000 exposé hors loopback"; fi

echo "== JWT natif"
now=$(date +%s)
ok=$(jwt "$AUD" $((now + 60))); other=$(jwt "unit:autre" $((now + 60))); old=$(jwt "$AUD" $((now - 120)))
c_ok=$(code "$ok"); c_none=$(code ""); c_other=$(code "$other"); c_old=$(code "$old")
echo "valide=$c_ok sans=$c_none autre-aud=$c_other expiré=$c_old"
[ "$c_ok" = 200 ] || fail "JWT valide refusé ($c_ok)"
[ "$c_none" = 401 ] && [ "$c_other" = 401 ] && [ "$c_old" = 401 ] || fail "un JWT invalide a été accepté"
login=$(docker exec "$NAME" curl -s -H "X-Graal-Assertion: $ok" http://127.0.0.1:3000/api/user \
        | sed -n 's/.*"login":"\([^"]*\)".*/\1/p')
[ "$login" = alice ] || fail "login '$login', attendu alice"
echo "utilisateur : $login"

echo "OK grafana : uid 10001, tini PID 1, racine RO, 127.0.0.1:3000, HTTP 200, JWT natif (1 accepté, 3 refusés)"
