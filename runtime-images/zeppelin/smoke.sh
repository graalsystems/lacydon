#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke zeppelin — PSA restricted simulé (--cap-drop=ALL, no-new-privileges, SANS --user),
# racine en lecture seule (--read-only + tmpfs sur /tmp, /workspace et HOME, comme les
# emptyDir du pod), puis :
#   1. commande par défaut, /api/version répond 200, serveur sur 127.0.0.1:8080 seulement ;
#   2. calcul réel par l'API REST : une note, un paragraphe %sh (echo $((6*7))) et un
#      paragraphe %python (print(6*7)), exécutés de façon synchrone -> "42" chacun
#      (interprètes lancés en processus locaux, mode local).
# Usage : runtime-images/zeppelin/smoke.sh [image]   (défaut graal-rt-test/zeppelin:0.12.1)
set -euo pipefail

IMG="${1:-graal-rt-test/zeppelin:0.12.1}"
NAME="graal-rt-smoke-zeppelin-$$"
PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RO=(--read-only
    --tmpfs /tmp:rw,exec,mode=1777
    --tmpfs /workspace:rw,exec,mode=1777
    --tmpfs /home/graal:rw,exec,mode=1777)
BASE=http://127.0.0.1:8080

fail() { echo "ÉCHEC: $*" >&2; docker logs --tail 40 "$NAME" >&2 2>/dev/null || true; exit 1; }
cleanup() { docker rm -f "$NAME" >/dev/null 2>&1 || true; }
trap cleanup EXIT
x() { docker exec "$NAME" "$@"; }
xi() { docker exec -i "$NAME" "$@"; }
jget() { xi python3 -c "import json,sys; d=json.load(sys.stdin); print(eval(sys.argv[1]))" "$1"; }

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
docker run --rm "${PSA[@]}" "$IMG" sh -c 'id; curl --version | head -1; test -x /usr/bin/tini && echo "tini: /usr/bin/tini"; ls /opt/zeppelin/interpreter'

echo "== démarrage, commande par défaut (racine en lecture seule)"
docker run -d --name "$NAME" "${PSA[@]}" "${RO[@]}" "$IMG" >/dev/null
pid1=$(x cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1, attendu tini"
echo "PID 1 = $pid1"

for _ in $(seq 1 90); do
  if x curl -fsS -o /dev/null "$BASE/api/version" 2>/dev/null; then ready=1; break; fi
  sleep 2
done
[ "${ready:-0}" = 1 ] || fail "serveur non prêt après 180 s"
echo "/api/version : $(x curl -s -w ' (HTTP %{http_code})' "$BASE/api/version")"

echo "== calcul réel (note + paragraphes %sh et %python)"
note=$(x curl -fsS -X POST -H 'Content-Type: application/json' -d '{"name":"smoke"}' \
       "$BASE/api/notebook" | jget 'd["body"]')
run_para() { # $1 = texte du paragraphe -> sortie
  local pid out
  pid=$(x curl -fsS -X POST -H 'Content-Type: application/json' \
        -d "$(printf '{"title":"smoke","text":%s}' "$(printf '%s' "$1" | xi python3 -c 'import json,sys; print(json.dumps(sys.stdin.read()))')")" \
        "$BASE/api/notebook/$note/paragraph" | jget 'd["body"]')
  out=$(x curl -sS -X POST "$BASE/api/notebook/run/$note/$pid")
  printf '%s' "$out" | jget 'd["body"]["code"] + ":" + "".join(m["data"] for m in d["body"].get("msg", [])).strip()'
}
r_sh=$(run_para '%sh echo $((6*7))')
r_py=$(run_para "%python print(6*7)")
echo "sh -> $r_sh ; python -> $r_py"
[ "$r_sh" = "SUCCESS:42" ] || fail "%sh a rendu '$r_sh'"
[ "$r_py" = "SUCCESS:42" ] || fail "%python a rendu '$r_py'"

echo "== écoute"
L=$(listeners); echo "$L"
grep -Eqx '(127\.0\.0\.1|\[::ffff:127\.0\.0\.1\]):8080' <<<"$L" || fail "8080 pas sur 127.0.0.1"
if grep -Eq '^(0\.0\.0\.0|\[::\]):8080$' <<<"$L"; then fail "8080 exposé hors loopback"; fi
# TOUTES les sockets en écoute (serveur, serveur d'événements Thrift, un serveur Thrift par
# interpréteur, passerelle py4j de python), relevées APRÈS les paragraphes %sh et %python, donc
# interpréteurs vivants : aucune ne doit écouter hors de la boucle locale — ni sur [::] / 0.0.0.0,
# ni sur l'IP du conteneur (mesuré avant correctif le 2026-09-28 : 3 sur [::], 1 sur l'IP).
# Lu dans /proc/net/tcp{,6} : l'image n'a ni ss ni netstat.
n=$(wc -l <<<"$L")
[ "$n" -ge 4 ] || fail "seulement $n sockets en écoute : interpréteurs non démarrés ?"
hors=$(grep -Evx '(127\.0\.0\.1|\[::ffff:127\.0\.0\.1\]|\[::1\]):[0-9]+' <<<"$L" || true)
[ -z "$hors" ] || fail "sockets hors boucle locale : $(tr '\n' ' ' <<<"$hors")"
echo "$n sockets en écoute, toutes sur la boucle locale"

echo "OK zeppelin : uid 10001, tini PID 1, racine RO, 127.0.0.1:8080, %sh et %python = 42 en local, $n sockets toutes sur la boucle locale"
