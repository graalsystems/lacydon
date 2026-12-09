#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke pulsar — PSA restricted simulé (--cap-drop=ALL, no-new-privileges, SANS --user),
# racine en lecture seule (--read-only ; tmpfs sur /tmp, /workspace et HOME comme les
# emptyDir du pod, et sur /pulsar/data à la place du volume persistant du StatefulSet).
# Puis :
#   1. standalone démarré avec la commande par défaut, API admin HTTP (8080) répond ;
#   2. un message envoyé puis reçu (pulsar-client, 6650) ;
#   3. fonction (§3.26) : `pulsar-admin functions localrun` de l'exemple
#      ExclamationFunction livré dans l'image, entrée -> sortie avec "!" ajouté.
# Usage : runtime-images/pulsar/smoke.sh [image]   (défaut graal-rt-test/pulsar:4.0.14)
set -euo pipefail

IMG="${1:-graal-rt-test/pulsar:4.0.14}"
NAME="graal-rt-smoke-pulsar-$$"
PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RO=(--read-only
    --tmpfs /tmp:rw,exec,mode=1777
    --tmpfs /workspace:rw,exec,mode=1777
    --tmpfs /home/graal:rw,exec,mode=1777
    --tmpfs /pulsar/data:rw,exec,mode=1777)
NS=persistent://public/default

fail() { echo "ÉCHEC: $*" >&2; docker logs --tail 60 "$NAME" >&2 2>/dev/null || true; exit 1; }
cleanup() { docker rm -f "$NAME-fn" "$NAME" >/dev/null 2>&1 || true; }
trap cleanup EXIT
x() { docker exec "$NAME" "$@"; }

echo "== identité par défaut (sans --user)"
uid=$(docker run --rm "${PSA[@]}" "$IMG" id -u)
[ "$uid" = 10001 ] || fail "id -u = $uid, attendu 10001"
docker run --rm "${PSA[@]}" "$IMG" sh -c 'id; curl --version | head -1; test -x /usr/bin/tini && echo "tini: /usr/bin/tini"'

echo "== démarrage standalone, commande par défaut (racine en lecture seule)"
docker run -d --name "$NAME" "${PSA[@]}" "${RO[@]}" "$IMG" >/dev/null
pid1=$(x cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1, attendu tini"
echo "PID 1 = $pid1"

for _ in $(seq 1 90); do
  # prêt = namespace public/default créé (l'API répond avant sa création)
  if x curl -fsS http://127.0.0.1:8080/admin/v2/namespaces/public 2>/dev/null | grep -q 'public/default'; then
    ready=1; break
  fi
  sleep 2
done
[ "${ready:-0}" = 1 ] || fail "standalone non prêt après 180 s"
echo "admin HTTP : $(x curl -fsS http://127.0.0.1:8080/admin/v2/clusters)"

echo "== envoi puis réception"
MSG="graal-smoke-$(date +%s)"
x bin/pulsar-admin topics create-subscription -s smoke "$NS/smoke"
x bin/pulsar-client produce -m "$MSG" -n 1 "$NS/smoke" >/dev/null
got=$(x bin/pulsar-client consume -s smoke -n 1 "$NS/smoke" 2>/dev/null | sed -n 's/.*content:\(.*\)$/\1/p')
[ "$got" = "$MSG" ] || fail "reçu '$got', attendu '$MSG'"
echo "reçu : $got"

echo "== fonction (§3.26) : functions localrun dans un 2e conteneur (autre unité, même réseau)"
# Conteneur séparé, racine RO, /tmp vierge : c'est le pod d'une unité `pulsar` qui joint
# le stream sur 6650. L'exemple ExclamationFunction est livré dans l'image.
x bin/pulsar-admin topics create-subscription -s smoke "$NS/fn-out"
docker run -d --name "$NAME-fn" --network "container:$NAME" "${PSA[@]}" \
  --read-only --tmpfs /tmp:rw,exec,mode=1777 --tmpfs /home/graal:rw,exec,mode=1777 \
  "$IMG" bin/pulsar-admin functions localrun \
    --broker-service-url pulsar://127.0.0.1:6650 \
    --jar /pulsar/examples/api-examples.jar \
    --classname org.apache.pulsar.functions.api.examples.ExclamationFunction \
    --inputs "$NS/fn-in" --output "$NS/fn-out" --name exclamation >/dev/null
for _ in $(seq 1 60); do
  if x curl -fsS "http://127.0.0.1:8080/admin/v2/persistent/public/default/fn-in/subscriptions" 2>/dev/null \
       | grep -q 'public/default/exclamation'; then
    fnready=1; break
  fi
  sleep 2
done
[ "${fnready:-0}" = 1 ] || { docker logs --tail 40 "$NAME-fn" >&2; fail "fonction non abonnée après 120 s"; }
x bin/pulsar-client produce -m "$MSG" -n 1 "$NS/fn-in" >/dev/null
fn=$(x bin/pulsar-client consume -s smoke -n 1 "$NS/fn-out" 2>/dev/null | sed -n 's/.*content:\(.*\)$/\1/p')
[ "$fn" = "$MSG!" ] || { docker logs --tail 40 "$NAME-fn" >&2; fail "sortie de la fonction '$fn', attendu '$MSG!'"; }
echo "fonction : $MSG -> $fn"
if docker logs "$NAME-fn" 2>&1 | grep -q 'Read-only file system'; then
  fail "localrun a tenté d'écrire hors de /tmp"
fi

echo "OK pulsar : uid 10001, tini PID 1, racine RO, standalone 4.0, envoyé puis reçu, localrun OK"
