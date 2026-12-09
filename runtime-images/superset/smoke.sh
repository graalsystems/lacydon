#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke superset — PSA restricted simulé (--cap-drop=ALL, no-new-privileges, SANS --user),
# racine en lecture seule (--read-only + tmpfs sur /tmp, /workspace et HOME, comme les
# emptyDir du pod), puis :
#   1. commande par défaut (db upgrade, init, gunicorn), /health répond 200, écoute sur
#      127.0.0.1:8088 seulement ; aucune SUPERSET_SECRET_KEY fournie (générée au démarrage) ;
#   2. identité par en-tête (§4.2) : /login/ avec X-Graal-User: alice ouvre une session,
#      /api/v1/me/ rend alice ; sans l'en-tête, /api/v1/me/ rend 401.
# Usage : runtime-images/superset/smoke.sh [image]   (défaut graal-rt-test/superset:6.1.0)
set -euo pipefail

IMG="${1:-graal-rt-test/superset:6.1.0}"
NAME="graal-rt-smoke-superset-$$"
PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RO=(--read-only
    --tmpfs /tmp:rw,exec,mode=1777
    --tmpfs /workspace:rw,exec,mode=1777
    --tmpfs /home/graal:rw,exec,mode=1777)
BASE=http://127.0.0.1:8088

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

echo "== démarrage, commande par défaut (racine en lecture seule, sans SECRET_KEY fournie)"
docker run -d --name "$NAME" "${PSA[@]}" "${RO[@]}" "$IMG" >/dev/null
pid1=$(x cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1, attendu tini"
echo "PID 1 = $pid1"

for _ in $(seq 1 90); do
  if x curl -fsS -o /dev/null "$BASE/health" 2>/dev/null; then ready=1; break; fi
  sleep 2
done
[ "${ready:-0}" = 1 ] || fail "serveur non prêt après 180 s"
echo "/health : $(x curl -s -w ' (HTTP %{http_code})' "$BASE/health")"

echo "== écoute"
L=$(listeners); echo "$L"
grep -qx '127.0.0.1:8088' <<<"$L" || fail "8088 pas sur 127.0.0.1"
if grep -Eq '^(0\.0\.0\.0|\[::\]):8088$' <<<"$L"; then fail "8088 exposé hors loopback"; fi

echo "== identité par en-tête (AUTH_REMOTE_USER)"
anon=$(x curl -s -o /dev/null -w '%{http_code}' "$BASE/api/v1/me/")
[ "$anon" = 401 ] || fail "/api/v1/me/ sans identité = $anon, attendu 401"
x curl -s -o /dev/null -c /tmp/cj -H 'X-Graal-User: alice' "$BASE/login/"
me=$(x curl -s -b /tmp/cj -H 'X-Graal-User: alice' "$BASE/api/v1/me/")
echo "$me"
grep -q '"username": *"alice"' <<<"$me" || fail "session alice non ouverte"

echo "OK superset : uid 10001, tini PID 1, racine RO, 127.0.0.1:8088, /health 200, AUTH_REMOTE_USER (401 sans en-tête, alice avec)"
