#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# ┌─ HISTORIQUE (ADR 0084) ─────────────────────────────────────────────────────────────────────────┐
# │ Ne fonctionne plus depuis le lot Polaris (ADR 0087) : Lakekeeper, OpenFGA et le pont OPA sont     │
# │ retirés du chart (deploy/graal/files/opa-bridge/**, gabarits lakekeeper supprimés). Gardé pour    │
# │ la trace des mesures de l'ADR 0084 — voir dev/k3d/polaris/ pour le POC actuel. Restent utiles     │
# │ ici : rgw.sh, politique-session-rgw.py, miroir-bucket.py.                                         │
# └───────────────────────────────────────────────────────────────────────────────────────────────────┘
printf '%s\n' "[$(basename "$0")] ÉCHEC : historique (ADR 0084), ne fonctionne plus depuis le lot Polaris (ADR 0087) — voir dev/k3d/polaris/" >&2
exit 1
# Critère 9 de l'ADR 0084, sur la pile de la SONDE (sonde.sh) : restaurer les bases `lakekeeper` et
# `openfga` à UN MÊME point, puis `lakekeeper openfga reconcile` — mêmes grants, mêmes tables.
#
#   dev/k3d/lakekeeper/restauration.sh
#
# Ce que ce script rejoue : la règle de l'amont (« sauvegarder ENSEMBLE la base du catalogue et
# OpenFGA ; après restauration, `lakekeeper openfga reconcile` »). L'instantané commun est un
# pg_dump des deux bases pris au même instant ; entre l'instantané et la restauration, on crée une
# table et un grant — ils doivent DISPARAÎTRE, le reste être identique.
# Ce qu'il ne rejoue PAS : WAL-G et la restauration à un point dans le temps du cluster Zalando
# (runbook docs/runbooks/restauration-postgres.md, preuve dev/k3d/pitr/preuve-restauration.sh) — en
# prod, les deux bases vivent dans ce cluster, sous le même WAL-G : un même point de reprise les sert
# toutes les deux. Seul `openfga reconcile` est propre au catalogue.
set -euo pipefail
# shellcheck source=../../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../../lib/common.sh"
DATA="$REPO_ROOT/dev/data/lakekeeper-sonde"
ok() { printf '%s\n' "${C_GREEN}✔${C_OFF} $*"; }
# shellcheck disable=SC1091
. "$DATA/sonde.env"
docker ps --format '{{.Names}}' | grep -qx lk-poc-lakekeeper || die "sonde absente : dev/k3d/lakekeeper/sonde.sh"

etat() {  # les tables de t_energie_demo et les grants de son namespace, par l'API de Lakekeeper
  docker exec -i lk-poc-issuer python - <<'EOF'
import json, urllib.request
ISS, LK = "http://127.0.0.1:18555", "http://10.231.77.40:8181"
t = json.load(urllib.request.urlopen(f"{ISS}/mint/graal-api"))["access_token"]
def get(p):
    return json.load(urllib.request.urlopen(urllib.request.Request(LK + p, headers={"Authorization": "Bearer " + t})))
prefix = get("/catalog/v1/config?warehouse=graal")["defaults"]["prefix"]
ns = get(f"/catalog/v1/{prefix}/namespaces/t_energie_demo?returnUuid=true")["namespace-uuid"]
tables = sorted(i["name"] for i in get(f"/catalog/v1/{prefix}/namespaces/t_energie_demo/tables")["identifiers"])
grants = sorted(f"{a['type']}|{a.get('user')}" for a in get(f"/management/v1/permissions/namespace/{ns}/assignments")["assignments"])
print(json.dumps({"tables": tables, "grants": grants}))
EOF
}

mute() {  # entre l'instantané et la restauration : une table et un grant de plus
  docker exec -i lk-poc-issuer python - <<'EOF'
import json, urllib.request
ISS, LK = "http://127.0.0.1:18555", "http://10.231.77.40:8181"
t = json.load(urllib.request.urlopen(f"{ISS}/mint/graal-api"))["access_token"]
H = {"Authorization": "Bearer " + t, "Content-Type": "application/json"}
def call(m, p, b=None):
    r = urllib.request.Request(LK + p, method=m, headers=H, data=json.dumps(b).encode() if b is not None else None)
    return json.load(urllib.request.urlopen(r)) if m == "GET" else urllib.request.urlopen(r).status
prefix = call("GET", "/catalog/v1/config?warehouse=graal")["defaults"]["prefix"]
ns = call("GET", f"/catalog/v1/{prefix}/namespaces/t_energie_demo?returnUuid=true")["namespace-uuid"]
call("POST", f"/catalog/v1/{prefix}/namespaces/t_energie_demo/tables", {"name": "apres_instantane",
     "schema": {"type": "struct", "schema-id": 0, "fields": [{"id": 1, "name": "x", "type": "long", "required": False}]}})
call("POST", f"/management/v1/permissions/namespace/{ns}/assignments", {"writes": [{"type": "select", "user": "oidc~energie-demo~intrus"}], "deletes": []})
EOF
}

avant="$(etat)"
[ -n "$avant" ] || die "état illisible (API de Lakekeeper)"
log "instantané commun des bases lakekeeper et openfga"
docker exec lk-poc-pg pg_dump -U postgres -Fc lakekeeper > "$DATA/lakekeeper.dump"
docker exec lk-poc-pg pg_dump -U postgres -Fc openfga > "$DATA/openfga.dump"
mute
pendant="$(etat)"
[ "$pendant" != "$avant" ] || die "la mutation après l'instantané n'a rien changé : la preuve ne prouverait rien"

log "restauration des deux bases au point de l'instantané"
docker stop lk-poc-lakekeeper lk-poc-openfga >/dev/null
for db in lakekeeper openfga; do
  docker exec lk-poc-pg psql -q -U postgres -c "drop database $db with (force)" -c "create database $db owner $db"
  docker exec -i lk-poc-pg pg_restore -U postgres -d "$db" --no-owner --role="$db" < "$DATA/$db.dump"
done
docker start lk-poc-openfga >/dev/null
sleep 3
docker start lk-poc-lakekeeper >/dev/null
sleep 5
reconcile="$(docker run --rm --network graal-rgw-poc $(docker inspect lk-poc-lakekeeper --format '{{range .Config.Env}}-e {{.}} {{end}}') \
  --user 65532 --read-only --tmpfs /tmp graal-lakekeeper:v0.14.1 openfga reconcile 2>&1 | grep -iE 'reconcil|added|missing|drift' | tail -3)"
apres="$(etat)"
printf 'avant      : %s\npendant    : %s\nrestauré   : %s\nreconcile  : %s\n' "$avant" "$pendant" "$apres" "$reconcile" | tee "$DATA/restauration-$(date +%Y%m%d-%H%M%S).txt"
[ "$apres" = "$avant" ] || die "après restauration + reconcile, l'état diffère de l'instantané"
ok "critère 9 (hors WAL-G) : mêmes tables, mêmes grants qu'au point de restauration"
