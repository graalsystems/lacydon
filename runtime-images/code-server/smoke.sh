#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke code-server — PSA restricted simulé (--cap-drop=ALL, no-new-privileges, SANS --user : on
# prouve l'identité PAR DÉFAUT de l'image), racine en lecture seule (--read-only + tmpfs sur
# /tmp, /workspace, HOME et /home/coder/projects, comme les emptyDir du pod), puis :
#   1. uid:gid 10001:10001, tini, curl ; plus de règle sudo NOPASSWD, fixuid absent, shell-quote 1.11.0 ;
#   2. serveur démarré avec l'ENTRYPOINT et la CMD de l'image (commande du §4.2) : PID 1 = tini,
#      /healthz → 200, la page de l'éditeur → 200, écoute sur 127.0.0.1:8080 seulement ;
#   3. args du scheduler legacy (`/home/coder/projects/ --auth none`, qui remplacent CMD) :
#      le serveur démarre et écoute sur 127.0.0.1:8080, où relaie l'oauth2-proxy legacy.
# Usage : runtime-images/code-server/smoke.sh [image]   (défaut graal-rt-test/code-server:4.141.0)
set -euo pipefail

IMG="${1:-graal-rt-test/code-server:4.141.0}"
NAME="graal-rt-smoke-code-server-$$"
PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RO=(--read-only
    --tmpfs /tmp:rw,exec,mode=1777
    --tmpfs /workspace:rw,exec,mode=1777
    --tmpfs /home/coder:rw,exec,mode=1777
    --tmpfs /home/coder/projects:rw,exec,mode=1777)

fail() { echo "ÉCHEC: $*" >&2; docker logs --tail 60 "$NAME" >&2 2>/dev/null || true; exit 1; }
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

# Démarre le conteneur $NAME (args éventuels = CMD remplacée), attend /healthz, vérifie PID 1 et
# l'écoute sur 127.0.0.1:8080 seulement.
serve() {
  docker rm -f "$NAME" >/dev/null 2>&1 || true
  docker run -d --name "$NAME" "${PSA[@]}" "${RO[@]}" "$IMG" "$@" >/dev/null
  local pid1 ready=0
  pid1=$(x cat /proc/1/comm)
  [ "$pid1" = tini ] || fail "PID 1 = $pid1, attendu tini"
  echo "PID 1 = $pid1"
  for _ in $(seq 1 60); do
    if x curl -fsS -o /dev/null http://127.0.0.1:8080/healthz 2>/dev/null; then ready=1; break; fi
    sleep 2
  done
  [ "$ready" = 1 ] || fail "serveur non prêt après 120 s"
  echo "/healthz : $(x curl -s -w ' HTTP %{http_code}' http://127.0.0.1:8080/healthz)"
  local L; L=$(listeners); echo "$L"
  grep -Eq '^(127\.0\.0\.1|\[::ffff:127\.0\.0\.1\]):8080$' <<<"$L" || fail "8080 pas sur 127.0.0.1"
  if grep -Eq '^(0\.0\.0\.0|\[::\]):8080$' <<<"$L"; then fail "8080 exposé hors loopback"; fi
}

echo "== identité par défaut (sans --user)"
uid=$(docker run --rm "${PSA[@]}" --entrypoint id "$IMG" -u)
gid=$(docker run --rm "${PSA[@]}" --entrypoint id "$IMG" -g)
[ "$uid" = 10001 ] || fail "id -u = $uid, attendu 10001"
[ "$gid" = 10001 ] || fail "id -g = $gid, attendu 10001"
ep=$(docker image inspect -f '{{json .Config.Entrypoint}}' "$IMG")
[ "$ep" = '["/usr/bin/tini","-g","--","/usr/bin/code-server"]' ] || fail "ENTRYPOINT = $ep"
# set -e : un curl absent ou cassé (init unseal, §6.4) fait échouer le smoke, pas seulement un message.
docker run --rm "${PSA[@]}" --entrypoint sh "$IMG" -c '
  set -e; id; curl --version >/dev/null; curl --version | head -1; /usr/bin/tini --version; echo "code-server $(code-server --version | head -1)"
  if [ -e /usr/local/bin/fixuid ]; then echo "fixuid encore présent" >&2; exit 1; fi; echo "fixuid : absent"; grep -q "\"version\": \"1.11.0\"" /usr/lib/code-server/lib/vscode/node_modules/shell-quote/package.json; echo "shell-quote 1.11.0"' \
  || fail "curl, tini ou fixuid non conformes"
# Contenu de /etc/sudoers.d (0750 root) : lisible par root seulement. Lecture statique, qui ne
# change rien à ce que prouvent les autres étapes (toutes sans --user).
docker run --rm "${PSA[@]}" --user 0 --entrypoint sh "$IMG" -c \
  'if grep -rqsE "^[^#]*NOPASSWD" /etc/sudoers /etc/sudoers.d; then echo "règle NOPASSWD présente" >&2; exit 1; fi; echo "sudo : aucune règle NOPASSWD"' \
  || fail "sudo NOPASSWD encore présent"

echo "== serveur : ENTRYPOINT + CMD de l'image (racine en lecture seule)"
serve
page=$(x curl -sL -o /dev/null -w '%{http_code}' http://127.0.0.1:8080/)
[ "$page" = 200 ] || fail "page de l'éditeur : HTTP $page"
echo "page de l'éditeur : HTTP $page"

echo "== args du scheduler legacy"
serve /home/coder/projects/ --auth none

echo "SMOKE code-server OK : uid 10001:10001, tini PID 1, racine RO, sans sudo ni fixuid, 127.0.0.1:8080, HTTP 200 (commande §4.2 et args legacy)"
