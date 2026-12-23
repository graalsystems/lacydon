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
# The PROBE of ADR 0084: Lakekeeper, OpenFGA, the OPA bridge and Trino 483, configured EXACTLY as the
# deploy/graal chart renders them, on an RGW 20.2.4 with STS (rgw.sh), as containers, without k3d or
# graal-api (its OIDC issuer is imitated by probe/issuer.py, same token shape).
#
#   dev/k3d/lakekeeper/probe.sh            # brings up the stack, replays the proofs, writes the report
#   dev/k3d/lakekeeper/probe.sh --down     # removes the stack (the RGW stays: rgw.sh --down)
#   dev/k3d/lakekeeper/probe.sh --security # on the running stack: the questions of the lot 1 security review (probe/security.py)
#
# Why a probe outside k3d: what it proves does not depend on graal-api: that Lakekeeper trusts a
# single issuer for `<tenant>~<id>` subjects, that it VENDS credentials bounded to the table on
# the RGW of the `data` version, that the OPA bridge (chart policies) decides for the session
# user, that Trino 483 reads in `type=rest` + OAuth2 + vended credentials. It runs in a few
# minutes, without the stack A locks, and isolates an integration defect from a graal-api defect.
# The proof WITH graal-api (run tokens, JDBC impersonation, RBAC projection) is that of
# poc-k3d.sh.
#
# Report: dev/data/lakekeeper-probe/report-<date>.txt. Secrets drawn at the first launch:
# dev/data/lakekeeper-probe/probe.env (gitignored, chmod 600). Images: those of the Harbor copies,
# pulled by the upstream DIGEST (graal-lakekeeper:v0.14.1, graal-openfga:v1.14.2, graal-opa:1.19.1-static).
set -euo pipefail
# shellcheck source=../../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../../lib/common.sh"

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
NET=graal-rgw-poc
DATA="$REPO_ROOT/dev/data/lakekeeper-probe"
PY_IMAGE="python:3.12-slim-bookworm"
TRINO_IMAGE="trinodb/trino:483"
LK_DIGEST="quay.io/lakekeeper/catalog@sha256:db8c0c28e9b2fdaa09996619e12f471bde78079158c8f298bd6259c8b2cad683"
FGA_DIGEST="openfga/openfga@sha256:46c17e971bc63e15a861f5e3b7976998622d4dc03372098a13c77b57c14f5a84"
OPA_DIGEST="openpolicyagent/opa@sha256:a9d5c5f39bb05a7c62ed2d5708ced2bfcbc63f21c784edcf35a6de633a8a3438"
CONTAINERS=(lk-poc-trino lk-poc-opa lk-poc-lakekeeper lk-poc-openfga lk-poc-pg lk-poc-issuer)

need docker openssl
ok() { printf '%s\n' "${C_GREEN}✔${C_OFF} $*"; }

if [ "${1:-}" = "--down" ]; then
  docker rm -f "${CONTAINERS[@]}" >/dev/null 2>&1 || true
  ok "probe removed (the RGW stays: dev/k3d/lakekeeper/rgw.sh --down)"
  exit 0
fi

MODE="${1:-}"   # read BEFORE the `set --` of the image loop, which overwrite $1
mkdir -p "$DATA"
if [ ! -s "$DATA/probe.env" ]; then
  umask 077
  pg="$(openssl rand -hex 12)"; fga="$(openssl rand -hex 16)"; enc="$(openssl rand -hex 16)"
  trino="$(openssl rand -hex 16)"; opa="$(openssl rand -hex 16)"
  {
    echo "PROBE_PG=${pg}"
    echo "PROBE_FGA=${fga}"
    echo "PROBE_ENC=${enc}"
    echo "PROBE_TRINO_SECRET=${trino}"
    echo "PROBE_OPA_SECRET=${opa}"
  } > "$DATA/probe.env"
fi
# shellcheck disable=SC1091
. "$DATA/probe.env"

"$HERE/rgw.sh"
# shellcheck disable=SC1091
. "$REPO_ROOT/dev/data/rgw-poc/keys.env"

for pair in "$LK_DIGEST graal-lakekeeper:v0.14.1" "$FGA_DIGEST graal-openfga:v1.14.2" "$OPA_DIGEST graal-opa:1.19.1-static"; do
  set -- $pair
  docker image inspect "$2" >/dev/null 2>&1 || { docker pull -q "$1" >/dev/null && docker tag "$1" "$2"; }
done

running() { docker ps --format '{{.Names}}' | grep -qx "$1"; }

# ── OIDC issuer (imitates graal-api), PostgreSQL, OpenFGA, Lakekeeper ─────────────────────────────
running lk-poc-issuer || docker run -d --name lk-poc-issuer --network "$NET" --ip 10.231.77.20 \
  -e PROBE_TRINO_SECRET="${PROBE_TRINO_SECRET}" -e PROBE_OPA_SECRET="${PROBE_OPA_SECRET}" -v "$HERE/probe:/app:ro" "$PY_IMAGE" \
  sh -c 'pip install -q pyjwt cryptography >/dev/null 2>&1 && cd /tmp && python /app/issuer.py http://10.231.77.20:18555/iceberg/oidc 0.0.0.0 18555' >/dev/null
if ! running lk-poc-pg; then
  docker run -d --name lk-poc-pg --network "$NET" --ip 10.231.77.30 -e POSTGRES_PASSWORD="${PROBE_PG}" postgres:17-alpine >/dev/null
  for _ in $(seq 1 30); do docker exec lk-poc-pg pg_isready -q -h 127.0.0.1 2>/dev/null && break; sleep 1; done
  docker exec -e P="${PROBE_PG}" lk-poc-pg sh -c 'psql -q -U postgres -c "create role lakekeeper login password '"'"'$P'"'"'" -c "create database lakekeeper owner lakekeeper" -c "create role openfga login password '"'"'$P'"'"'" -c "create database openfga owner openfga"'
fi
fga_env=(-e OPENFGA_DATASTORE_ENGINE=postgres -e "OPENFGA_DATASTORE_URI=postgres://10.231.77.30:5432/openfga?sslmode=disable"
         -e OPENFGA_DATASTORE_USERNAME=openfga -e "OPENFGA_DATASTORE_PASSWORD=${PROBE_PG}")
if ! running lk-poc-openfga; then
  docker run --rm --network "$NET" "${fga_env[@]}" --user 65532 --read-only graal-openfga:v1.14.2 migrate >/dev/null 2>&1
  docker run -d --name lk-poc-openfga --network "$NET" --ip 10.231.77.31 "${fga_env[@]}" -e OPENFGA_AUTHN_METHOD=preshared \
    -e "OPENFGA_AUTHN_PRESHARED_KEYS=${PROBE_FGA}" -e OPENFGA_PLAYGROUND_ENABLED=false -e OPENFGA_LOG_FORMAT=json \
    --user 65532 --read-only graal-openfga:v1.14.2 run >/dev/null
fi
# The environment of `graal.lakekeeperEnv` (deploy/graal/templates/_helpers.tpl), probe addresses.
lk_env=(-e LAKEKEEPER__PG_HOST_W=10.231.77.30 -e LAKEKEEPER__PG_PORT=5432 -e LAKEKEEPER__PG_DATABASE=lakekeeper
        -e LAKEKEEPER__PG_SSL_MODE=disable -e LAKEKEEPER__PG_USER=lakekeeper -e "LAKEKEEPER__PG_PASSWORD=${PROBE_PG}"
        -e LAKEKEEPER__SECRET_BACKEND=postgres -e "LAKEKEEPER__PG_ENCRYPTION_KEY=${PROBE_ENC}" -e LAKEKEEPER__AUTHZ_BACKEND=openfga
        -e LAKEKEEPER__OPENFGA__ENDPOINT=http://10.231.77.31:8081 -e "LAKEKEEPER__OPENFGA__API_KEY=${PROBE_FGA}"
        -e LAKEKEEPER__OPENID_PROVIDER_URI=http://10.231.77.20:18555/iceberg/oidc -e LAKEKEEPER__OPENID_AUDIENCE=lakekeeper
        -e LAKEKEEPER__OPENID_SCOPE=lakekeeper -e LAKEKEEPER__OPENID_SUBJECT_CLAIM=sub
        -e 'LAKEKEEPER__INSTANCE_ADMINS=["oidc~graal-api"]' -e LAKEKEEPER__ENABLE_DEFAULT_PROJECT=true
        -e LAKEKEEPER__LISTEN_PORT=8181 -e LAKEKEEPER__BASE_URI=http://10.231.77.40:8181 -e LAKEKEEPER__USE_X_FORWARDED_HEADERS=false
        -e LAKEKEEPER__SERVE_SWAGGER_UI=false -e LAKEKEEPER__UI__ENABLE_SURVEYS=false -e RUST_LOG=info)
if ! running lk-poc-lakekeeper; then
  # The OIDC provider is REQUIRED at startup (primary provider): we wait for the issuer.
  for _ in $(seq 1 30); do
    docker exec lk-poc-issuer python -c 'import urllib.request;urllib.request.urlopen("http://127.0.0.1:18555/iceberg/oidc/jwks")' >/dev/null 2>&1 && break
    sleep 2
  done
  docker run --rm --network "$NET" "${lk_env[@]}" --user 65532 --read-only --tmpfs /tmp graal-lakekeeper:v0.14.1 migrate >/dev/null 2>&1
  docker run -d --name lk-poc-lakekeeper --network "$NET" --ip 10.231.77.40 "${lk_env[@]}" --user 65532 --read-only --tmpfs /tmp \
    graal-lakekeeper:v0.14.1 serve >/dev/null
  sleep 5
fi
ok "Lakekeeper started (non root 65532, read-only rootfs)"

# ── OPA bridge: the policies of the CHART, mounted like the ConfigMap (upstream/ + graal/) ─────────────
rm -rf "$DATA/opa" && mkdir -p "$DATA/opa/upstream" "$DATA/opa/graal"
cp -r "$REPO_ROOT/deploy/graal/files/opa-bridge/lakekeeper-v0.14.1/"{configuration.rego,lakekeeper,trino} "$DATA/opa/upstream/"
cp "$REPO_ROOT/deploy/graal/files/opa-bridge/graal/"*.rego "$DATA/opa/graal/"
docker rm -f lk-poc-opa >/dev/null 2>&1 || true
docker run -d --name lk-poc-opa --network "$NET" --ip 10.231.77.50 --user 1000:1000 --read-only -v "$DATA/opa:/policies:ro" \
  -e LAKEKEEPER_URL=http://10.231.77.40:8181 -e LAKEKEEPER_TOKEN_ENDPOINT=http://10.231.77.20:18555/iceberg/oidc/token \
  -e LAKEKEEPER_CLIENT_ID=opa-bridge -e "LAKEKEEPER_CLIENT_SECRET=${PROBE_OPA_SECRET}" -e LAKEKEEPER_SCOPE=lakekeeper \
  -e TRINO_DEV_CATALOG_NAME=iceberg -e LAKEKEEPER_DEV_WAREHOUSE=graal -e TRINO_PROD_CATALOG_NAME=__graal_absent_prod \
  -e TRINO_DEMO_CATALOG_NAME=__graal_absent_demo -e TRINO_LAKEKEEPER_CATALOG_NAME=__graal_absent_lakekeeper \
  -e TRINO_ALLOW_UNMANAGED_CATALOGS=false \
  graal-opa:1.19.1-static run --server --addr=0.0.0.0:8181 --log-format=json --log-level=info --skip-version-check /policies >/dev/null

report="$DATA/report-$(date +%Y%m%d-%H%M%S).txt"
py() { docker run --rm --network "$NET" -e "AK=${POC_S3_ACCESS_KEY}" -e "SK=${POC_S3_SECRET_KEY}" -v "$HERE/probe:/app:ro" "$PY_IMAGE" \
         sh -c "pip install -q 'pyiceberg[pyarrow,sql-sqlite]==0.10.0' requests boto3 pyjwt cryptography >/dev/null 2>&1; python /app/$1" 2>&1 \
       | grep -vE '^\[notice\]|^WARNING: Running pip'; }
if [ "$MODE" = "--security" ]; then
  running lk-poc-lakekeeper || die "probe missing: dev/k3d/lakekeeper/probe.sh first"
  report="$DATA/security-$(date +%Y%m%d-%H%M%S).txt"
  {
    py security.py
    # Through Trino (OPA): does DESCRIBE OUTPUT go through SelectFromColumns? Is the CTAS of a SQL jobs principal
    # bounded to ITS namespace? (Trino talks to Lakekeeper under the trino-catalog identity: only OPA bounds the session.)
    t() { echo "• Trino, $1 : $2 → $(docker exec lk-poc-trino trino --server localhost:8080 --user "$1" --execute "$2" 2>&1 | grep -v '^$' | tail -1)"; }
    t "energie-demo~u-a" "PREPARE q FROM SELECT * FROM iceberg.t_energie_demo.proof_lakekeeper; DESCRIBE OUTPUT q"
    t "other~u-b" "PREPARE q FROM SELECT * FROM iceberg.t_energie_demo.proof_lakekeeper; DESCRIBE OUTPUT q"
    t "energie-demo~graal-sql-jobs" "CREATE TABLE iceberg.t_energie_demo.ctas_probe_$$ AS SELECT 1 AS x"
    t "energie-demo~graal-sql-jobs" "DROP TABLE iceberg.t_energie_demo.ctas_probe_$$"
    t "energie-demo~graal-sql-jobs" "CREATE TABLE iceberg.t_other.ctas_probe_$$ AS SELECT 1 AS x"
    t "other~u-b" "CREATE TABLE iceberg.t_energie_demo.ctas_probe_b_$$ AS SELECT 1 AS x"
    t "other~u-b" "DROP TABLE iceberg.t_energie_demo.proof_lakekeeper"
  } | tee "$report"
  ok "report: $report"
  exit 0
fi
{
  echo "== ADR 0084 probe, $(date -Iseconds) — RGW $(docker exec graal-rgw-poc ceph --version | awk '{print $3}')"
  echo "== criteria 2, 3, 5: Lakekeeper, vended credentials, register"
  py probe.py
  echo "== criterion 4 (decision): OPA bridge"
  py opa_probe.py
} | tee "$report"

# ── Trino 483 in type=rest, OAuth2 (client trino-catalog), vended credentials, OPA control ────
docker rm -f lk-poc-trino >/dev/null 2>&1 || true
docker run -d --name lk-poc-trino --network "$NET" --ip 10.231.77.60 --memory 2g --user 1000:1000 \
  -e "TRINO_CATALOG_CREDENTIAL=trino-catalog:${PROBE_TRINO_SECRET}" -v "$HERE/probe/trino:/etc/trino:ro" --tmpfs /tmp:exec \
  "$TRINO_IMAGE" >/dev/null
for _ in $(seq 1 60); do
  docker exec lk-poc-trino curl -s http://localhost:8080/v1/info 2>/dev/null | grep -q '"starting":false' && break; sleep 3
done
T() { docker exec lk-poc-trino trino --server localhost:8080 --user "$1" --output-format CSV --execute "$2" 2>&1 | tail -2 | tr '\n' ' '; echo; }
{
  echo "== criterion 4: Trino 483 type=rest + OAuth2 + vended credentials + OPA, WITHOUT graal-api's EXPLAIN check"
  echo "A  SHOW SCHEMAS            : $(T energie-demo~u-a 'SHOW SCHEMAS FROM iceberg')"
  echo "A  SELECT its table         : $(T energie-demo~u-a 'SELECT count(*), sum(value) FROM iceberg.t_energie_demo.proof_lakekeeper')"
  echo "B  SHOW SCHEMAS            : $(T other~u-b 'SHOW SCHEMAS FROM iceberg')"
  echo "B  SELECT A's table         : $(T other~u-b 'SELECT count(*) FROM iceberg.t_energie_demo.proof_lakekeeper')"
  echo "B  SHOW TABLES of A         : $(T other~u-b 'SHOW TABLES FROM iceberg.t_energie_demo')"
  echo "B  information_schema       : $(T other~u-b "SELECT table_schema, table_name FROM iceberg.information_schema.tables WHERE table_schema LIKE 't_%'")"
  echo "graal-query (no grant)      : $(T graal-query 'SELECT count(*) FROM iceberg.t_energie_demo.proof_lakekeeper')"
  echo "== criterion 7: footprint at rest"
  docker stats --no-stream --format '{{.Name}} {{.CPUPerc}} {{.MemUsage}}' lk-poc-lakekeeper lk-poc-openfga lk-poc-opa lk-poc-trino
} | tee -a "$report"
ok "report: $report"
