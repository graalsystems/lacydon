#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh — image dlt, sous contrainte PSA restricted simulée (toutes capacités retirées,
# no-new-privileges), rootfs en lecture seule, SANS --user (identité par défaut).
# Usage : runtime-images/dlt/smoke.sh [image]     (défaut : graal-rt-test/dlt:1.29.1)
set -euo pipefail
IMG=${1:-graal-rt-test/dlt:1.29.1}

PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
# --network none : un pipeline dlt vers DuckDB ne doit rien aller chercher dehors (télémétrie).
RUN=(docker run --rm -i "${PSA[@]}" --network none)
RO=("${RUN[@]}" --read-only
    --tmpfs /tmp:rw,exec,nosuid,size=512m
    --tmpfs /workspace:rw,exec,nosuid,uid=10001,gid=10001,mode=0770
    --tmpfs /home/graal:rw,nosuid,uid=10001,gid=10001,mode=0770)
step() { printf '\n== %s\n' "$*"; }
ok()   { printf '   OK  %s\n' "$*"; }
die()  { printf '   ÉCHEC  %s\n' "$*" >&2; exit 1; }
cid=""
trap '[ -n "$cid" ] && docker rm -f "$cid" >/dev/null 2>&1' EXIT

step "identité par défaut (sans --user)"
ids=$("${RUN[@]}" "$IMG" sh -c 'echo "$(id -u):$(id -g)"')
[ "$ids" = "10001:10001" ] || die "uid:gid = $ids, attendu 10001:10001"
ok "uid:gid = $ids"

step "tini en PID 1, curl et git présents"
"${RUN[@]}" "$IMG" sh -c 'set -e; [ "$(cat /proc/1/comm)" = tini ] || { echo "PID 1 = $(cat /proc/1/comm)"; exit 1; }
  /usr/bin/tini --version; curl --version | head -1; git --version' || die "tini/curl/git"
ok "PID 1 = tini"

step "commande du gabarit : tini -g -- /bin/sh …, code de sortie relayé"
rc=0; "${RUN[@]}" --entrypoint /usr/bin/tini "$IMG" -g -- /bin/sh -c 'exit 3' || rc=$?
[ "$rc" = 3 ] || die "code $rc, attendu 3"
ok "code 3 relayé"

step "git clone d'un dépôt local, rootfs en lecture seule"
"${RO[@]}" "$IMG" sh -c 'set -e; cd /tmp && git init -q src && cd src && git -c user.email=s@t -c user.name=s commit -q --allow-empty -m init \
  && git clone -q --depth 1 file:///tmp/src /workspace/repo && test -d /workspace/repo/.git' || die "git clone"
ok "clone"

step "pipeline dlt réel vers DuckDB (rootfs en lecture seule, sans réseau), puis la trace"
out=$("${RO[@]}" "$IMG" python - <<'PY'
import dlt
@dlt.resource(name="ventes", write_disposition="append")
def ventes():
    yield from ({"id": i, "montant": i * 1.5} for i in range(100))
pipe = dlt.pipeline(pipeline_name="smoke", destination="duckdb", dataset_name="raw")
info = pipe.run(ventes())
rows = pipe.last_trace.last_normalize_info.row_counts
print("rows", rows.get("ventes"))
assert not info.has_failed_jobs
PY
) || die "pipeline dlt"
echo "$out" | grep -q '^rows 100$' || die "lignes chargées : $out"
ok "100 lignes chargées, trace lue"

step "client postgres et bibliothèques des sources"
"${RUN[@]}" "$IMG" python -c 'import psycopg, httpx, requests, click, cryptography, openpyxl, defusedxml, pyarrow, duckdb; print(psycopg.__version__)' >/dev/null || die "imports"
ok "imports"

step "SIGTERM relayé par tini"
cid=$(docker run -d "${PSA[@]}" "$IMG" python3 -c 'import time; time.sleep(600)')
sleep 2; docker stop -t 10 "$cid" >/dev/null
rc=$(docker inspect -f '{{.State.ExitCode}}' "$cid"); docker rm "$cid" >/dev/null; cid=""
[ "$rc" = 143 ] || [ "$rc" = 0 ] || die "code $rc après SIGTERM"
ok "arrêt propre (code $rc)"

printf '\nSMOKE dlt OK\n'
