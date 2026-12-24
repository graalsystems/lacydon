#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# ┌─ HISTORICAL (ADR 0084) ───────────────────────────────────────────────────────────────────────────┐
# │ No longer works since the Polaris lot (ADR 0087): Lakekeeper, OpenFGA and the OPA bridge are      │
# │ removed from the chart (deploy/graal/files/opa-bridge/**, lakekeeper templates deleted). Kept as  │
# │ a record of the measurements of ADR 0084; see dev/k3d/polaris/ for the current POC. Still         │
# │ useful here: rgw.sh, rgw-session-policy.py, mirror-bucket.py.                                  │
# └───────────────────────────────────────────────────────────────────────────────────────────────────┘
printf '%s\n' "[$(basename "$0")] FAILED: historical (ADR 0084), no longer works since the Polaris lot (ADR 0087) — see dev/k3d/polaris/" >&2
exit 1
# Criterion 9 of ADR 0084, on the PROBE stack (probe.sh): restore the `lakekeeper` and `openfga`
# databases to ONE SAME point, then `lakekeeper openfga reconcile`: same grants, same tables.
#
#   dev/k3d/lakekeeper/restore.sh
#
# What this script replays: the upstream rule ("back up the catalog database and OpenFGA TOGETHER;
# after a restore, `lakekeeper openfga reconcile`"). The common snapshot is a
# pg_dump of both databases taken at the same instant; between the snapshot and the restore, we create a
# table and a grant: they must DISAPPEAR, the rest must be identical.
# What it does NOT replay: WAL-G and the point-in-time recovery of the Zalando cluster
# (runbook docs/runbooks/postgres-restore.md, proof dev/k3d/pitr/proof-restore.sh): in
# prod, both databases live in that cluster, under the same WAL-G: a single recovery point serves them
# both. Only `openfga reconcile` is specific to the catalog.
set -euo pipefail
# shellcheck source=../../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../../lib/common.sh"
DATA="$REPO_ROOT/dev/data/lakekeeper-probe"
ok() { printf '%s\n' "${C_GREEN}✔${C_OFF} $*"; }
# shellcheck disable=SC1091
. "$DATA/probe.env"
docker ps --format '{{.Names}}' | grep -qx lk-poc-lakekeeper || die "probe missing: dev/k3d/lakekeeper/probe.sh"

state() {  # the tables of t_energie_demo and the grants of its namespace, through the Lakekeeper API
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

mute() {  # between the snapshot and the restore: one more table and grant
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
call("POST", f"/catalog/v1/{prefix}/namespaces/t_energie_demo/tables", {"name": "after_instantane",
     "schema": {"type": "struct", "schema-id": 0, "fields": [{"id": 1, "name": "x", "type": "long", "required": False}]}})
call("POST", f"/management/v1/permissions/namespace/{ns}/assignments", {"writes": [{"type": "select", "user": "oidc~energie-demo~intrus"}], "deletes": []})
EOF
}

before="$(state)"
[ -n "$before" ] || die "state unreadable (Lakekeeper API)"
log "common snapshot of the lakekeeper and openfga databases"
docker exec lk-poc-pg pg_dump -U postgres -Fc lakekeeper > "$DATA/lakekeeper.dump"
docker exec lk-poc-pg pg_dump -U postgres -Fc openfga > "$DATA/openfga.dump"
mute
while_running="$(state)"
[ "$while_running" != "$before" ] || die "the mutation after the snapshot changed nothing: the proof would prove nothing"

log "restoring both databases to the snapshot point"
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
after="$(state)"
printf 'before     : %s\nduring     : %s\nrestored   : %s\nreconcile  : %s\n' "$before" "$while_running" "$after" "$reconcile" | tee "$DATA/restauration-$(date +%Y%m%d-%H%M%S).txt"
[ "$after" = "$before" ] || die "after restore + reconcile, the state differs from the snapshot"
ok "criterion 9 (without WAL-G): same tables, same grants as at the restore point"
