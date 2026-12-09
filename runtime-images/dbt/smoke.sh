#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh — image dbt, sous contrainte PSA restricted simulée
# (--cap-drop=ALL --security-opt=no-new-privileges) et SANS --user : c'est l'identité
# par défaut de l'image qui est vérifiée (uid/gid 10001).
# Usage : runtime-images/dbt/smoke.sh [image]     (défaut : graal-rt-test/dbt:1.11.15)
set -euo pipefail
IMG=${1:-graal-rt-test/dbt:1.11.15}

PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
# --network none : le pod n'a pas d'egress hors du run (profil P0, §2.7) ; dbt ne doit
# rien aller chercher dehors (version check, télémétrie) pour --version ni pour parse.
RUN=(docker run --rm -i "${PSA[@]}" --network none)
RO=("${RUN[@]}" --read-only
    --tmpfs /tmp:rw,exec,nosuid,size=512m
    --tmpfs /workspace:rw,exec,nosuid,uid=10001,gid=10001,mode=0770)
step() { printf '\n== %s\n' "$*"; }
ok()   { printf '   OK  %s\n' "$*"; }
die()  { printf '   ÉCHEC  %s\n' "$*" >&2; exit 1; }
cid=""; tmp=$(mktemp -d)
trap '[ -n "$cid" ] && docker rm -f "$cid" >/dev/null 2>&1; rm -rf "$tmp"' EXIT

step "identité par défaut (sans --user)"
ids=$("${RUN[@]}" "$IMG" sh -c 'echo "$(id -u):$(id -g)"')
[ "$ids" = "10001:10001" ] || die "uid:gid = $ids, attendu 10001:10001"
ok "uid:gid = $ids"

step "tini en PID 1, curl présent"
"${RUN[@]}" "$IMG" sh -c '[ "$(cat /proc/1/comm)" = tini ] || { echo "PID 1 = $(cat /proc/1/comm)"; exit 1; }
  /usr/bin/tini --version; curl --version | head -1' || die "tini/curl"
ok "PID 1 = tini"

step "commande du gabarit (§6.4) : tini -g -- /bin/sh …, code de sortie relayé"
rc=0; "${RUN[@]}" --entrypoint /usr/bin/tini "$IMG" -g -- /bin/sh -c 'exit 3' || rc=$?
[ "$rc" = 3 ] || die "code $rc, attendu 3"
ok "code 3 relayé"

step "SIGTERM relayé par tini (python sans gestionnaire)"
cid=$(docker run -d "${PSA[@]}" "$IMG" python3 -c 'import time; time.sleep(600)')
sleep 2; t0=$(date +%s%N); docker stop -t 10 "$cid" >/dev/null; t1=$(date +%s%N)
rc=$(docker inspect -f '{{.State.ExitCode}}' "$cid"); docker rm "$cid" >/dev/null; cid=""
ms=$(( (t1 - t0) / 1000000 ))
[ "$rc" = 143 ] && [ "$ms" -lt 5000 ] || die "code $rc en ${ms} ms (attendu 143, < 5 s)"
ok "arrêt en ${ms} ms, code 143"

step "dbt --version (adaptateurs trino et postgres chargés), sans réseau"
t0=$(date +%s); ver=$("${RUN[@]}" "$IMG" dbt --version 2>&1); dt=$(( $(date +%s) - t0 ))
echo "$ver"
echo "$ver" | grep -qiE 'trino' && echo "$ver" | grep -qiE 'postgres' || die "adaptateur absent"
[ "$dt" -lt 20 ] || die "dbt --version en ${dt} s sans réseau (appel sortant qui attend son délai ?)"
ok "dbt-core + trino + postgres, ${dt} s sans réseau"

# profiles.yml comme le posera la ConfigMap du run (§3.6) : Trino du chart, method jwt,
# jeton lu dans l'environnement (unseal). Monté EN LECTURE SEULE sur /opt/graal/run.
mkdir -p "$tmp/run"
cat > "$tmp/run/profiles.yml" <<'EOF'
graal:
  target: trino
  outputs:
    trino:
      type: trino
      method: jwt
      jwt_token: "{{ env_var('GRAAL_TRINO_TOKEN') }}"
      host: trino.graal.svc.cluster.local
      port: 8443
      http_scheme: https
      database: iceberg
      schema: smoke
      threads: 1
    postgres:
      type: postgres
      host: postgres.example.invalid
      port: 5432
      user: smoke
      password: "{{ env_var('GRAAL_PG_PASSWORD') }}"
      dbname: smoke
      schema: smoke
      threads: 1
EOF
chmod -R a+rX "$tmp/run"

# Projet minimal (deux modèles liés par ref, un test générique), créé dans /workspace
# comme le ferait `fetch` ; `dbt parse` ne se connecte pas à l'entrepôt.
PARSE_SH=$(cat <<'EOF'
set -eu
mkdir -p /workspace/files/proj/models && cd /workspace/files/proj
cat > dbt_project.yml <<'Y'
name: graal_smoke
version: "1.0.0"
profile: graal
model-paths: ["models"]
Y
printf 'select 1 as id\n' > models/base.sql
printf "select id from {{ ref('base') }}\n" > models/derived.sql
cat > models/schema.yml <<'Y'
version: 2
models:
  - name: derived
    columns:
      - name: id
        data_tests: [not_null]
Y
for target in trino postgres; do
  dbt parse --profiles-dir /opt/graal/run --target "$target" >/tmp/parse-$target.log 2>&1 \
    || { cat /tmp/parse-$target.log; exit 1; }
  test -s target/manifest.json
  echo "dbt parse --target $target : manifest.json $(wc -c < target/manifest.json) octets"
done
dbt ls --profiles-dir /opt/graal/run --target trino --quiet --resource-type model --resource-type test | sort
[ "$(dbt ls --profiles-dir /opt/graal/run --target trino --quiet --resource-type model | wc -l)" = 2 ]
EOF
)
ENVS=(-e GRAAL_TRINO_TOKEN=example-jeton -e GRAAL_PG_PASSWORD=factice -v "$tmp/run:/opt/graal/run:ro")

step "dbt parse sur un projet minimal (profils trino jwt et postgres, --profiles-dir en lecture seule)"
"${RUN[@]}" "${ENVS[@]}" "$IMG" sh -s <<<"$PARSE_SH" || die "dbt parse"
ok "parse trino + postgres, 2 modèles + 1 test"

step "racine en lecture seule (/tmp et /workspace seuls inscriptibles)"
"${RO[@]}" "${ENVS[@]}" "$IMG" sh -s <<<"$PARSE_SH" || die "dbt parse en lecture seule"
ok "dbt parse en lecture seule"

printf '\nSMOKE dbt OK (%s)\n' "$IMG"
