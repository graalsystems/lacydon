#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke metabase — PSA restricted simulé (--cap-drop=ALL, no-new-privileges, SANS --user),
# racine en lecture seule (--read-only + tmpfs sur /tmp, /workspace et HOME, comme les
# emptyDir du pod), puis :
#   1. commande par défaut, /api/health rend {"status":"ok"} (HTTP 200), écoute sur
#      127.0.0.1:3000 seulement ;
#   2. amorçage du compte local (§4.2) : jeton de setup lu dans /api/session/properties,
#      POST /api/setup avec un mot de passe jetable, puis /api/user/current avec la session.
# Usage : runtime-images/metabase/smoke.sh [image]   (défaut graal-rt-test/metabase:0.63.18.2)
set -euo pipefail

IMG="${1:-graal-rt-test/metabase:0.63.18.2}"
NAME="graal-rt-smoke-metabase-$$"
PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RO=(--read-only
    --tmpfs /tmp:rw,exec,mode=1777
    --tmpfs /workspace:rw,exec,mode=1777
    --tmpfs /home/graal:rw,exec,mode=1777)
BASE=http://127.0.0.1:3000

fail() { echo "ÉCHEC: $*" >&2; docker logs --tail 40 "$NAME" >&2 2>/dev/null || true; exit 1; }
cleanup() { docker rm -f "$NAME" >/dev/null 2>&1 || true; }
trap cleanup EXIT
x() { docker exec "$NAME" "$@"; }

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

echo "== identité par défaut (sans --user)"
uid=$(docker run --rm "${PSA[@]}" "$IMG" id -u)
[ "$uid" = 10001 ] || fail "id -u = $uid, attendu 10001"
# set -e : un curl absent ou cassé (init unseal, §6.4) fait échouer le smoke, pas seulement un message.
docker run --rm "${PSA[@]}" "$IMG" sh -c 'set -e; id; curl --version >/dev/null; curl --version | head -1; test -x /usr/bin/tini; echo "tini: /usr/bin/tini"' || fail "curl ou tini absent"

echo "== démarrage, commande par défaut (racine en lecture seule)"
docker run -d --name "$NAME" "${PSA[@]}" "${RO[@]}" "$IMG" >/dev/null
pid1=$(x cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1, attendu tini"
echo "PID 1 = $pid1"

for _ in $(seq 1 120); do
  if x curl -fsS "$BASE/api/health" 2>/dev/null | grep -q '"ok"'; then ready=1; break; fi
  sleep 3
done
[ "${ready:-0}" = 1 ] || fail "serveur non prêt après 360 s"
echo "/api/health : $(x curl -s -w ' (HTTP %{http_code})' "$BASE/api/health")"

echo "== écoute"
L=$(listeners); echo "$L"
grep -Eqx '(127\.0\.0\.1|\[::ffff:127\.0\.0\.1\]):3000' <<<"$L" || fail "3000 pas sur 127.0.0.1"
if grep -Eq '^(0\.0\.0\.0|\[::\]):3000$' <<<"$L"; then fail "3000 exposé hors loopback"; fi

echo "== amorçage du compte local (/api/setup)"
token=$(x curl -fsS "$BASE/api/session/properties" | sed -n 's/.*"setup-token":"\([^"]*\)".*/\1/p')
[ -n "$token" ] || fail "pas de setup-token"
pw="Smk-$(od -An -N12 -tx1 /dev/urandom | tr -d ' \n')"
sess=$(x curl -fsS -H 'Content-Type: application/json' -X POST "$BASE/api/setup" \
  -d "{\"token\":\"$token\",\"user\":{\"email\":\"alice@example.invalid\",\"first_name\":\"Alice\",\"last_name\":\"Smoke\",\"password\":\"$pw\",\"site_name\":\"smoke\"},\"prefs\":{\"site_name\":\"smoke\",\"allow_tracking\":false}}" \
  | sed -n 's/.*"id":"\([^"]*\)".*/\1/p')
[ -n "$sess" ] || fail "setup sans session"
me=$(x curl -fsS -H "X-Metabase-Session: $sess" "$BASE/api/user/current")
grep -q '"email":"alice@example.invalid"' <<<"$me" || fail "utilisateur courant inattendu"
echo "compte local créé, session ouverte pour alice@example.invalid"

echo "OK metabase : uid 10001, tini PID 1, racine RO, 127.0.0.1:3000, /api/health ok, compte local amorcé"
