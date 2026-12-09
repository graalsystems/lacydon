#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke mlflow — PSA restricted simulé (--cap-drop=ALL, no-new-privileges, SANS --user),
# racine en lecture seule (--read-only + tmpfs sur /tmp et HOME, comme les emptyDir du pod).
#
# Deux passes :
#   1. magasin PostgreSQL RÉEL (conteneur postgres:16-alpine jetable), mot de passe par
#      PGPASSWORD seulement — l'URI du magasin n'en porte pas, comme dans le chart ;
#      artefacts dans /tmp (le chemin S3 est prouvé par la preuve de bout en bout, derrière
#      graal-api) ;
#   2. REDÉMARRAGE sur la même base : la migration `mlflow db upgrade` est jouée (base
#      existante) et le serveur repart, l'expérience créée à la passe 1 est relue.
# Chaque passe : identité 10001, tini PID 1, /health 200, une expérience, un run, un
# paramètre, une métrique et un artefact par l'API REST, puis relecture.
# Usage : runtime-images/mlflow/smoke.sh [image]   (défaut graal-rt-test/mlflow:3.16.1)
set -euo pipefail

IMG="${1:-graal-rt-test/mlflow:3.16.1}"
PG_IMG="postgres:16-alpine"
NET="graal-rt-smoke-mlflow-$$"
PG="graal-rt-smoke-mlflow-pg-$$"
NAME="graal-rt-smoke-mlflow-$$"
PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RO=(--read-only
    --tmpfs /tmp:rw,exec,mode=1777
    --tmpfs /home/graal:rw,exec,mode=1777)
PGPW="smoke-$$-$RANDOM"

fail() { echo "ÉCHEC: $*" >&2; docker logs --tail 60 "$NAME" >&2 2>/dev/null || true; exit 1; }
cleanup() {
  docker rm -f "$NAME" "$PG" >/dev/null 2>&1 || true
  docker network rm "$NET" >/dev/null 2>&1 || true
}
trap cleanup EXIT

echo "== identité par défaut (sans --user)"
uid=$(docker run --rm "${PSA[@]}" "$IMG" id -u)
[ "$uid" = 10001 ] || fail "id -u = $uid, attendu 10001"
docker run --rm "${PSA[@]}" "$IMG" sh -c 'set -e; id; curl --version | head -1; test -x /usr/bin/tini && echo "tini: /usr/bin/tini"; mlflow --version'

echo "== PostgreSQL jetable"
docker network create "$NET" >/dev/null
docker run -d --name "$PG" --network "$NET" -e POSTGRES_USER=mlflow -e POSTGRES_PASSWORD="$PGPW" \
  -e POSTGRES_DB=mlflow "$PG_IMG" >/dev/null
for _ in $(seq 1 60); do
  docker exec "$PG" pg_isready -U mlflow -d mlflow >/dev/null 2>&1 && break
  sleep 1
done
docker exec "$PG" pg_isready -U mlflow -d mlflow >/dev/null || fail "PostgreSQL pas prêt"
sleep 2

start() {
  docker rm -f "$NAME" >/dev/null 2>&1 || true
  docker run -d --name "$NAME" --network "$NET" "${PSA[@]}" "${RO[@]}" \
    -e MLFLOW_BACKEND_STORE_URI="postgresql://mlflow@$PG:5432/mlflow" \
    -e PGPASSWORD="$PGPW" \
    -e MLFLOW_ARTIFACTS_DESTINATION=/tmp/artifacts \
    -e MLFLOW_SERVER_ALLOWED_HOSTS="localhost:5000,127.0.0.1:5000" \
    "$IMG" >/dev/null
  for _ in $(seq 1 90); do
    if docker exec "$NAME" curl -fsS -o /dev/null http://127.0.0.1:5000/health 2>/dev/null; then
      return 0
    fi
    docker inspect -f '{{.State.Running}}' "$NAME" 2>/dev/null | grep -qx true || fail "le conteneur s'est arrêté"
    sleep 2
  done
  fail "serveur non prêt après 180 s"
}

api() { # api <méthode> <chemin> [corps JSON]
  if [ $# -ge 3 ]; then
    docker exec "$NAME" curl -fsS -X "$1" -H 'Content-Type: application/json' -d "$3" "http://127.0.0.1:5000$2"
  else
    docker exec "$NAME" curl -fsS -X "$1" "http://127.0.0.1:5000$2"
  fi
}
field() { python3 -c "import json,sys; d=json.load(sys.stdin); print($1)"; }

echo "== passe 1 : démarrage (racine en lecture seule, base vide)"
start
pid1=$(docker exec "$NAME" cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1, attendu tini"
echo "PID 1 = $pid1"
docker logs "$NAME" 2>&1 | grep -q "base vide" || fail "la base vide n'a pas été détectée"
cmdlines=$(docker exec "$NAME" sh -c 'for f in /proc/[0-9]*/cmdline; do tr "\0" " " < "$f" 2>/dev/null; echo; done')
nproc=$(grep -c . <<<"$cmdlines" || true)
[ "$nproc" -ge 3 ] || fail "lignes de commande non lues ($nproc)"
if grep -q "$PGPW" <<<"$cmdlines"; then
  fail "le mot de passe apparaît dans une ligne de commande"
fi
echo "mot de passe absent des $nproc lignes de commande"

exp=$(api POST /api/2.0/mlflow/experiments/create '{"name":"smoke","tags":[{"key":"graal.project","value":"p1"}]}' | field 'd["experiment_id"]')
run=$(api POST /api/2.0/mlflow/runs/create "{\"experiment_id\":\"$exp\"}" | field 'd["run"]["info"]["run_id"]')
api POST /api/2.0/mlflow/runs/log-parameter "{\"run_id\":\"$run\",\"key\":\"alpha\",\"value\":\"0.5\"}" >/dev/null
api POST /api/2.0/mlflow/runs/log-metric "{\"run_id\":\"$run\",\"key\":\"rmse\",\"value\":0.25,\"timestamp\":1,\"step\":0}" >/dev/null
uri=$(api GET "/api/2.0/mlflow/runs/get?run_id=$run" | field 'd["run"]["info"]["artifact_uri"]')
case "$uri" in mlflow-artifacts:/*) ;; *) fail "artifact_uri = $uri, attendu mlflow-artifacts:/… (artefacts servis)";; esac
path="${uri#mlflow-artifacts:/}/hello.txt"
docker exec "$NAME" sh -c "printf 'bonjour graal' | curl -fsS -X PUT --data-binary @- http://127.0.0.1:5000/api/2.0/mlflow-artifacts/artifacts/$path" >/dev/null
got=$(api GET "/api/2.0/mlflow-artifacts/artifacts/$path")
[ "$got" = "bonjour graal" ] || fail "artefact relu = '$got'"
readback=$(api GET "/api/2.0/mlflow/runs/get?run_id=$run" | field 'd["run"]["data"]["params"][0]["value"], d["run"]["data"]["metrics"][0]["value"]')
[ "$readback" = "0.5 0.25" ] || fail "relecture = $readback"
echo "expérience $exp, run $run : paramètre, métrique et artefact relus"

echo "== passe 2 : redémarrage sur la même base (migration jouée)"
start
docker logs "$NAME" 2>&1 | grep -q "base existante, mlflow db upgrade" || fail "la migration n'a pas été jouée"
name=$(api GET "/api/2.0/mlflow/experiments/get?experiment_id=$exp" | field 'd["experiment"]["name"]')
[ "$name" = smoke ] || fail "expérience relue : $name"

echo "SMOKE mlflow OK : uid 10001, tini PID 1, racine RO, PostgreSQL par PGPASSWORD, migration au redémarrage, run relu"
