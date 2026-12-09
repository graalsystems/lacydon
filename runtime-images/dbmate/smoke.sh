#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh — image dbmate, sous contrainte PSA restricted simulée (toutes capacités retirées,
# no-new-privileges), rootfs en lecture seule, SANS --user (identité par défaut).
# Usage : runtime-images/dbmate/smoke.sh [image]     (défaut : graal-rt-test/dbmate:2.37.0)
# Une vraie migration est jouée contre un Postgres jetable (réseau Docker dédié, supprimé en sortie).
set -euo pipefail
IMG=${1:-graal-rt-test/dbmate:2.37.0}
PGIMG=${SMOKE_POSTGRES_IMAGE:-postgres:17-alpine}

PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RUN=(docker run --rm -i "${PSA[@]}" --network none)
step() { printf '\n== %s\n' "$*"; }
ok()   { printf '   OK  %s\n' "$*"; }
die()  { printf '   ÉCHEC  %s\n' "$*" >&2; exit 1; }
net="dbmate-smoke-$$"; pg="dbmate-smoke-pg-$$"; work=$(mktemp -d); cid=""
cleanup() {
  [ -n "$cid" ] && docker rm -f "$cid" >/dev/null 2>&1 || true
  docker rm -f "$pg" >/dev/null 2>&1 || true
  docker network rm "$net" >/dev/null 2>&1 || true
  rm -rf "$work"
}
trap cleanup EXIT

step "identité par défaut (sans --user)"
ids=$("${RUN[@]}" "$IMG" sh -c 'echo "$(id -u):$(id -g)"')
[ "$ids" = "10001:10001" ] || die "uid:gid = $ids, attendu 10001:10001"
ok "uid:gid = $ids"

step "tini en PID 1, curl présent, git absent (le clone est fait par l'init-container)"
"${RUN[@]}" "$IMG" sh -c 'set -e; [ "$(cat /proc/1/comm)" = tini ] || { echo "PID 1 = $(cat /proc/1/comm)"; exit 1; }
  /usr/bin/tini --version; curl --version | head -1; ! command -v git' || die "tini/curl/git"
ok "PID 1 = tini"

step "dbmate 2.37.0 et psycopg 3"
v=$("${RUN[@]}" "$IMG" dbmate --version) || die "dbmate --version"
echo "$v" | grep -q '2\.37\.0' || die "version : $v"
"${RUN[@]}" "$IMG" python3 -c 'import psycopg; print(psycopg.__version__)' >/dev/null || die "import psycopg"
ok "$v"

step "commande du gabarit : tini -g -- /bin/sh …, code de sortie relayé"
rc=0; "${RUN[@]}" --entrypoint /usr/bin/tini "$IMG" -g -- /bin/sh -c 'exit 3' || rc=$?
[ "$rc" = 3 ] || die "code $rc, attendu 3"
ok "code 3 relayé"

step "migrations réelles contre Postgres, rootfs en lecture seule, dépôt monté en lecture seule"
mkdir -p "$work/repo/db/migrations"
printf -- '-- migrate:up\ncreate table a(id int);\n-- migrate:down\ndrop table a;\n' > "$work/repo/db/migrations/001_a.sql"
printf -- '-- migrate:up\ncreate table b(id int);\n-- migrate:down\ndrop table b;\n' > "$work/repo/db/migrations/002_b.sql"
chmod -R a+rX "$work"
docker network create "$net" >/dev/null
docker run -d --name "$pg" --network "$net" -e POSTGRES_PASSWORD=pw "$PGIMG" >/dev/null
for _ in $(seq 1 30); do docker exec "$pg" pg_isready -U postgres >/dev/null 2>&1 && break; sleep 1; done
docker exec "$pg" pg_isready -U postgres >/dev/null 2>&1 || die "Postgres ne répond pas"
sleep 2
BASE=(docker run --rm -i "${PSA[@]}" --network "$net" --read-only
    --tmpfs /tmp:rw,exec,nosuid,size=64m
    --tmpfs /home/graal:rw,nosuid,uid=10001,gid=10001,mode=0770
    -v "$work/repo:/workspace/repo:ro"
    -e 'DATABASE_URL=postgresql://postgres:pw@'"$pg"':5432/postgres?sslmode=disable')
DM=("${BASE[@]}" "$IMG" dbmate --env-file /dev/null --migrations-dir /workspace/repo/db/migrations --no-dump-schema)
out=$("${DM[@]}" up 2>&1) || die "dbmate up : $out"
[ "$(echo "$out" | grep -c '^Applied: .* in ')" = 2 ] || die "2 migrations appliquées attendues : $out"
out=$("${DM[@]}" up 2>&1) || die "dbmate up (2e passe) : $out"
[ "$(echo "$out" | grep -c '^Applied: .* in ')" = 0 ] || die "2e passe : rien à appliquer attendu : $out"
ok "2 migrations appliquées, 2e passe idempotente"

step "script « après » en Python (psycopg) sur la même base"
"${BASE[@]}" "$IMG" python3 - <<'PY' >/dev/null || die "psycopg vers Postgres"
import os, psycopg
with psycopg.connect(os.environ["DATABASE_URL"]) as c:
    n = c.execute("select count(*) from information_schema.tables where table_name in ('a','b')").fetchone()[0]
    assert n == 2, n
PY
ok "tables a et b présentes"

step "échec : dossier de migrations absent => code non nul"
rc=0; "${BASE[@]}" "$IMG" dbmate --env-file /dev/null --migrations-dir /nope up >/dev/null 2>&1 || rc=$?
[ "$rc" != 0 ] || die "un dossier absent doit échouer"
ok "code $rc"

step "SIGTERM relayé par tini"
cid=$(docker run -d "${PSA[@]}" "$IMG" python3 -c 'import time; time.sleep(600)')
sleep 2; docker stop -t 10 "$cid" >/dev/null
rc=$(docker inspect -f '{{.State.ExitCode}}' "$cid"); docker rm "$cid" >/dev/null; cid=""
[ "$rc" = 143 ] || [ "$rc" = 0 ] || die "code $rc après SIGTERM"
ok "arrêt propre (code $rc)"

printf '\nSMOKE dbmate OK\n'
