#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke rstudio — PSA restricted simulé (--cap-drop=ALL, no-new-privileges, SANS --user),
# racine en lecture seule (--read-only + tmpfs sur /tmp, /workspace et HOME, comme les
# emptyDir du pod), puis :
#   1. calcul R réel : Rscript -e 'cat(6*7)' -> 42 ;
#   2. rserver démarré NON-ROOT avec la commande par défaut, HTTP sur 127.0.0.1:8787
#      seulement ;
#   3. JAMAIS sans authentification (ADR 0028) : sans GRAAL_TOOL_CREDENTIAL le conteneur refuse
#      de démarrer ; GET / renvoie vers la connexion ; un mauvais mot de passe est refusé ;
#   4. connexion avec l'identifiant (comme graal-api), puis RPC client_init ; une rsession doit
#      tourner sous l'uid 10001 (aucun changement d'identité possible).
# Usage : runtime-images/rstudio/smoke.sh [image]   (défaut graal-rt-test/rstudio:4.6.1)
set -euo pipefail

IMG="${1:-graal-rt-test/rstudio:4.6.1}"
NAME="graal-rt-smoke-rstudio-$$"
PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RO=(--read-only
    --tmpfs /tmp:rw,exec,mode=1777
    --tmpfs /workspace:rw,exec,mode=1777
    --tmpfs /home/graal:rw,exec,mode=1777)
BASE=http://127.0.0.1:8787
# rserver renvoie tout client qu'il ne reconnaît pas comme navigateur vers
# /unsupported_browser.htm, sans poser aucun cookie (mesuré le 2026-09-28 : c'est ce qui
# faisait échouer l'étape 3 avec l'agent par défaut de curl). guard relaie l'agent du
# vrai navigateur ; le smoke en présente un.
UA='Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0 Safari/537.36'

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

echo "== identité par défaut (sans --user) et calcul R"
uid=$(docker run --rm "${PSA[@]}" "$IMG" id -u)
[ "$uid" = 10001 ] || fail "id -u = $uid, attendu 10001"
docker run --rm "${PSA[@]}" "$IMG" sh -c 'id; curl --version | head -1; test -x /usr/bin/tini && echo "tini: /usr/bin/tini"; /usr/lib/rstudio-server/bin/rserver --version 2>/dev/null | head -1'
r=$(docker run --rm "${PSA[@]}" "${RO[@]}" "$IMG" Rscript -e 'cat(6*7)')
[ "$r" = 42 ] || fail "Rscript a rendu '$r'"
echo "Rscript -> $r"

echo "== démarrage rserver non-root, commande par défaut (racine en lecture seule)"
echo "== sans identifiant : refus de démarrer"
if docker run --rm "${PSA[@]}" "${RO[@]}" "$IMG" >/dev/null 2>&1; then fail "rserver a démarré sans GRAAL_TOOL_CREDENTIAL"; fi
echo "refusé"
CRED=$(od -An -N32 -tx1 /dev/urandom | tr -d ' \n')
docker run -d --name "$NAME" "${PSA[@]}" "${RO[@]}" -e GRAAL_TOOL_CREDENTIAL="$CRED" "$IMG" >/dev/null
pid1=$(x cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1, attendu tini"
echo "PID 1 = $pid1"

for _ in $(seq 1 60); do
  c=$(x curl -s -A "$UA" -o /dev/null -w '%{http_code}' "$BASE/" 2>/dev/null || true)
  case "$c" in 200|302) ready=1; break ;; esac
  sleep 2
done
[ "${ready:-0}" = 1 ] || fail "rserver ne répond pas après 120 s"
echo "GET / : HTTP $c"

echo "== écoute"
L=$(listeners); echo "$L"
grep -Eqx '(127\.0\.0\.1|\[::ffff:127\.0\.0\.1\]):8787' <<<"$L" || fail "8787 pas sur 127.0.0.1"
if grep -Eq '^(0\.0\.0\.0|\[::\]):8787$' <<<"$L"; then fail "8787 exposé hors loopback"; fi

echo "== authentification exigée"
loc=$(x curl -s -A "$UA" -o /dev/null -w '%{redirect_url}' "$BASE/")
case "$loc" in *auth-sign-in*) echo "GET / -> connexion" ;; *) fail "GET / sans session ne renvoie pas vers la connexion ($loc)" ;; esac
# Le formulaire exige le jeton CSRF que pose la page de connexion (cookie rs-csrf-token).
signin() {
  x rm -f "$1"
  x curl -s -A "$UA" -o /dev/null -c "$1" "$BASE/auth-sign-in?appUri=%2F"
  local token; token=$(x awk '$6 == "rs-csrf-token" { print $7 }' "$1")
  x curl -s -A "$UA" -o /dev/null -w '%{redirect_url}' -b "$1" -c "$1" -X POST "$BASE/auth-do-sign-in" \
    --data-urlencode "username=graal" --data-urlencode "password=$2" --data-urlencode "persist=0" \
    --data-urlencode "appUri=/" --data-urlencode "rs-csrf-token=$token"
}
bad=$(signin /tmp/cj-bad faux)
case "$bad" in *error=*) echo "mauvais mot de passe refusé" ;; *) fail "mauvais mot de passe accepté ($bad)" ;; esac
echo "== connexion avec l'identifiant, puis session (RPC client_init)"
good=$(signin /tmp/cj "$CRED")
case "$good" in *error=*|*auth-sign-in*) fail "connexion refusée avec le bon identifiant ($good)" ;; esac
x curl -s -A "$UA" -L -o /dev/null -c /tmp/cj -b /tmp/cj "$BASE/"
csrf=$(x awk '$6 == "rs-csrf-token" { print $7 }' /tmp/cj)
[ -n "$csrf" ] || fail "pas de cookie rs-csrf-token"
init=$(x curl -s -A "$UA" -b /tmp/cj -c /tmp/cj -H "X-RS-CSRF-Token: $csrf" -H 'Content-Type: application/json' \
  -d '{"method":"client_init","params":[],"clientId":"33e600bb-c1b1-46bf-b562-ab5cba070b0e","clientVersion":""}' \
  -w ' HTTP %{http_code}' "$BASE/rpc/client_init")
echo "client_init : ${init: -8}"
[ "${init: -3}" = 200 ] || fail "client_init a rendu ${init: -8}"
# 200 ne suffit pas : un refus rend aussi 200, avec une erreur JSON-RPC.
case "$init" in *'"error"'*) fail "client_init refusé : ${init:0:120}" ;; esac
# `; true` : la boucle rend le code du DERNIER test de /proc (1 si ce processus n'est pas une
# rsession) ; sous pipefail, cela faisait sortir le smoke alors que la rsession était trouvée.
# Le verdict reste la comparaison de $sess ci-dessous.
for _ in $(seq 1 30); do
  sess=$(x sh -c 'for p in /proc/[0-9]*; do [ "$(cat $p/comm 2>/dev/null)" = rsession ] && awk "/^Uid:/ {print \$2}" $p/status; done; true' | head -1)
  [ -n "$sess" ] && break
  sleep 2
done
[ "${sess:-}" = 10001 ] || fail "aucune rsession sous l'uid 10001 (trouvé '${sess:-}')"
echo "rsession en cours, uid $sess"
echo "== l'identifiant n'est pas dans l'environnement de la session R"
leak=$(x sh -c 'for p in /proc/[0-9]*; do [ "$(cat $p/comm 2>/dev/null)" = rsession ] && tr "\0" "\n" < $p/environ | grep -c GRAAL_TOOL_CREDENTIAL; done; true' | head -1)
[ "${leak:-0}" = 0 ] || fail "GRAAL_TOOL_CREDENTIAL visible dans l'environnement de rsession"
echo "absent"
echo "== une option --auth-* est refusée"
if docker run --rm "${PSA[@]}" "${RO[@]}" -e GRAAL_TOOL_CREDENTIAL="$CRED" "$IMG" /usr/local/bin/graal-rstudio-start --auth-none=1 >/dev/null 2>&1; then
  fail "graal-rstudio-start a accepté --auth-none=1"
fi
echo "refusée"

echo "OK rstudio : uid 10001, tini PID 1, racine RO, R calcule, rserver non-root sur 127.0.0.1:8787, authentification exigée, rsession uid 10001"
