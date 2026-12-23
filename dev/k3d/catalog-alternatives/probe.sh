#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# The RED criterion of ADR 0084 (a table's location not bounded to its namespace) put to the ALTERNATIVES
# to Lakekeeper, on the same RGW 20.2.4 with STS as the Lakekeeper probe (../lakekeeper/rgw.sh).
#
#   dev/k3d/catalog-alternatives/probe.sh polaris     # Apache Polaris, default configuration
#   dev/k3d/catalog-alternatives/probe.sh polaris-oidc  # Polaris behind a single issuer (imitates graal-api)
#   dev/k3d/catalog-alternatives/probe.sh polaris-trino # Trino 483 type=rest on Polaris, vended credentials
#   dev/k3d/catalog-alternatives/probe.sh polaris-prod  # the chart's shape: PostgreSQL, bootstrap, external OIDC only
#   dev/k3d/catalog-alternatives/probe.sh gravitino   # Gravitino's Iceberg REST server
#   dev/k3d/catalog-alternatives/probe.sh --down      # removes the containers (the RGW stays)
#
# The Python probes run on the HOST (venv in dev/data/catalog-alternatives/venv) against the published
# ports: the RGW is at 127.0.0.1:7480, the catalogs see it at 10.231.77.10:7480 on the POC network.
# Images: the upstream ones pulled by digest (local measurement, not a deployment). Report:
# dev/data/catalog-alternatives/report-<candidate>-<date>.txt.
set -euo pipefail
# shellcheck source=../../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../../lib/common.sh"

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
NET=graal-rgw-poc
DATA="$REPO_ROOT/dev/data/catalog-alternatives"
# Measured on 2026-10-23 on these upstream digests (`crane digest`). The workstation's Docker daemon no longer
# reaching the registries that day, they were pulled with `crane pull` then `docker load`: hence the tag.
POLARIS_IMAGE="apache/polaris:latest"         # sha256:347615e736cab2c9be0d8c464552ac930be4755302bb0aeb745216bbae99ba5b
GRAVITINO_IMAGE="apache/gravitino-iceberg-rest:latest"  # sha256:80136ae753ee77735153fc1482a389018f8c2638a54f453cb96967c7194584c7
# Trino 483: the local image of the runtimes stack (same version as deploy/graal), for lack of a registry that day.
TRINO_IMAGE="${GRAAL_TRINO_IMAGE:-graal-rt-test/trino:483-netty4218}"
CONTAINERS=(alt-polaris alt-gravitino alt-trino alt-pg)

need docker openssl python3
ok() { printf '%s\n' "${C_GREEN}✔${C_OFF} $*"; }

if [ "${1:-}" = "--down" ]; then
  docker rm -f "${CONTAINERS[@]}" >/dev/null 2>&1 || true
  ok "probes removed (the RGW stays: dev/k3d/lakekeeper/rgw.sh --down)"
  exit 0
fi
CANDIDATE="${1:?usage: $0 polaris|gravitino|--down}"

"$HERE/../lakekeeper/rgw.sh"
# shellcheck disable=SC1091
. "$REPO_ROOT/dev/data/rgw-poc/keys.env"
mkdir -p "$DATA"
if [ ! -s "$DATA/probe.env" ]; then
  drawn="$(openssl rand -hex 16)"
  ( umask 077; printf 'PROBE_POLARIS_ROOT_SECRET=%s\n' "$drawn" > "$DATA/probe.env" )
fi
if ! grep -q '^PROBE_PG_PASSWORD=' "$DATA/probe.env"; then
  drawn="$(openssl rand -hex 16)"
  ( umask 077; printf 'PROBE_PG_PASSWORD=%s\n' "$drawn" >> "$DATA/probe.env" )
fi
# shellcheck disable=SC1091
. "$DATA/probe.env"
[ -x "$DATA/venv/bin/python" ] || { python3 -m venv "$DATA/venv"; "$DATA/venv/bin/pip" install -q requests boto3 'pyiceberg[pyarrow]==0.10.0' pyjwt cryptography; }

wait_http() {
  local url="$1" i
  for i in $(seq 1 90); do curl -s -o /dev/null "$url" && return 0; sleep 2; done
  die "$url does not answer"
}

# The issuer runs on the HOST (pip does not get through in the workstation's containers), reached by Polaris at
# host.docker.internal; it stops with the probe.
start_emitter() {
  "$DATA/venv/bin/pip" install -q pyjwt cryptography
  ISS="http://host.docker.internal:18555/iceberg/oidc"
  setsid "$DATA/venv/bin/python" -I "$HERE/issuer_mock.py" "$ISS" 0.0.0.0 18555 >"$DATA/emetteur.log" 2>&1 &
  EMITTER=$!
  trap 'kill "$EMITTER" 2>/dev/null || true' EXIT
  wait_http "http://127.0.0.1:18555/iceberg/oidc/.well-known/openid-configuration"
}

start_polaris() {
    docker rm -f alt-polaris >/dev/null 2>&1 || true
    docker run -d --name alt-polaris --network "$NET" --ip 10.231.77.70 -p 127.0.0.1:18181:8181 -p 127.0.0.1:18182:8182 \
      -e POLARIS_BOOTSTRAP_CREDENTIALS="POLARIS,root,${PROBE_POLARIS_ROOT_SECRET}" \
      -e AWS_ACCESS_KEY_ID="${POC_S3_ACCESS_KEY}" -e AWS_SECRET_ACCESS_KEY="${POC_S3_SECRET_KEY}" -e AWS_REGION=us-east-1 \
      "$POLARIS_IMAGE" >/dev/null
    wait_http http://127.0.0.1:18182/q/health
    VERSION="$(docker logs alt-polaris 2>&1 | grep -aoE 'polaris-server [0-9][^ ]*' | head -1 || true)"
}

case "$CANDIDATE" in
  polaris) start_polaris ;;
  polaris-trino)
    start_polaris
    TRINO_CREDENTIAL="$(PROBE_POLARIS_ROOT_SECRET="$PROBE_POLARIS_ROOT_SECRET" "$DATA/venv/bin/python" -I "$HERE/polaris_trino.py")"
    docker rm -f alt-trino >/dev/null 2>&1 || true
    docker run -d --name alt-trino --network "$NET" --ip 10.231.77.72 --memory 2g --user 1000:1000 \
      -e "TRINO_CATALOG_CREDENTIAL=${TRINO_CREDENTIAL}" -v "$HERE/trino:/etc/trino:ro" --tmpfs /tmp:exec "$TRINO_IMAGE" >/dev/null
    for _ in $(seq 1 60); do
      docker exec alt-trino curl -s http://localhost:8080/v1/info 2>/dev/null | grep -q '"starting":false' && break; sleep 3
    done
    T() { printf '• %s → %s\n' "$1" "$(docker exec alt-trino trino --server localhost:8080 --user probe --output-format CSV --execute "$2" 2>&1 | tail -2 | tr '\n' ' ' | cut -c1-260)"; }
    REPORT="$DATA/report-polaris-trino-$(date +%Y%m%d-%H%M%S).txt"
    {
      echo "== Trino 483 probe on Polaris ${VERSION:-} — $(date -Iseconds) — RGW 20.2.4"
      T "SHOW SCHEMAS" "SHOW SCHEMAS FROM iceberg"
      T "CREATE TABLE t_a.ventes" "CREATE TABLE iceberg.t_a.ventes (region varchar, value bigint)"
      T "INSERT (vended credentials)" "INSERT INTO iceberg.t_a.ventes VALUES ('bretagne', 3), ('normandie', 4)"
      T "SELECT" "SELECT count(*), sum(value) FROM iceberg.t_a.ventes"
      T "CTAS" "CREATE TABLE iceberg.t_a.ventes_agg AS SELECT region, sum(value) AS total FROM iceberg.t_a.ventes GROUP BY region"
      T "\$snapshots" "SELECT count(*) FROM iceberg.t_a.\"ventes\$snapshots\""
      T "RED : CREATE TABLE t_a.x WITH (location sub t_b/)" "CREATE TABLE iceberg.t_a.vol (x bigint) WITH (location = 's3://graal-iceberg/graal/t_b/vol')"
      T "RED : CTAS t_a.y WITH (location sub t_b/)" "CREATE TABLE iceberg.t_a.vol2 WITH (location = 's3://graal-iceberg/graal/t_b/vol2') AS SELECT 1 AS x"
      T "RED: CALL register_table to a metadata under t_b/" "CALL iceberg.system.register_table(schema_name => 't_a', table_name => 'vol3', table_location => 's3://graal-iceberg/graal/t_b/')"
      T "DROP TABLE" "DROP TABLE iceberg.t_a.ventes_agg"
      echo "== footprint at rest"
      docker stats --no-stream --format '{{.Name}} {{.CPUPerc}} {{.MemUsage}}' alt-polaris alt-trino
    } | tee "$REPORT"
    ok "report : $REPORT"
    exit 0
    ;;
  polaris-oidc)
    start_emitter
    docker rm -f alt-polaris >/dev/null 2>&1 || true
    docker run -d --name alt-polaris --network "$NET" --ip 10.231.77.70 -p 127.0.0.1:18181:8181 -p 127.0.0.1:18182:8182 \
      -e POLARIS_BOOTSTRAP_CREDENTIALS="POLARIS,root,${PROBE_POLARIS_ROOT_SECRET}" \
      -e AWS_ACCESS_KEY_ID="${POC_S3_ACCESS_KEY}" -e AWS_SECRET_ACCESS_KEY="${POC_S3_SECRET_KEY}" -e AWS_REGION=us-east-1 \
      -e POLARIS_AUTHENTICATION_TYPE=mixed -e QUARKUS_OIDC_TENANT_ENABLED=true \
      -e QUARKUS_OIDC_AUTH_SERVER_URL="$ISS" -e QUARKUS_OIDC_CLIENT_ID=polaris -e QUARKUS_OIDC_APPLICATION_TYPE=service \
      -e QUARKUS_OIDC_ROLES_ROLE_CLAIM_PATH=roles -e POLARIS_OIDC_PRINCIPAL_MAPPER_NAME_CLAIM_PATH=sub \
      "$POLARIS_IMAGE" >/dev/null
    wait_http http://127.0.0.1:18182/q/health
    VERSION="$(docker logs alt-polaris 2>&1 | grep -aoE 'polaris-server [0-9][^ ]*' | head -1 || true)"
    ;;
  polaris-prod)
    start_emitter
    PG_URL="jdbc:postgresql://10.231.77.73:5432/polaris"
    docker rm -f alt-pg alt-polaris >/dev/null 2>&1 || true
    docker run -d --name alt-pg --network "$NET" --ip 10.231.77.73 -e POSTGRES_USER=polaris -e POSTGRES_DB=polaris \
      -e POSTGRES_PASSWORD="$PROBE_PG_PASSWORD" postgres:17-alpine >/dev/null
    for _ in $(seq 1 30); do docker exec alt-pg pg_isready -U polaris >/dev/null 2>&1 && break; sleep 1; done
    sleep 2
    # The schema is a DBA gesture (Polaris does not create it): in the chart, the Zalando operator sets it.
    docker exec alt-pg psql -q -U polaris -d polaris -c 'CREATE SCHEMA IF NOT EXISTS polaris_schema'
    PG_ENV=(-e POLARIS_PERSISTENCE_TYPE=relational-jdbc -e QUARKUS_DATASOURCE_USERNAME=polaris
            -e QUARKUS_DATASOURCE_PASSWORD="$PROBE_PG_PASSWORD" -e QUARKUS_DATASOURCE_JDBC_URL="$PG_URL")
    # Bootstrap, twice (idempotence). The root secret is DRAWN and thrown away: in external-only
    # authentication, no internal token is issued, it is of no use.
    for pass_name in 1 2; do
      disposable="$(openssl rand -hex 16)"
      printf '• bootstrap %s (administration tool, non root, read-only rootfs) → %s\n' "$pass_name" \
        "$(docker run --rm --network "$NET" --user 10000:10001 --read-only --tmpfs /tmp "${PG_ENV[@]}" \
            apache/polaris-admin-tool:1.8.0 bootstrap -r POLARIS -c "POLARIS,root,${disposable}" 2>&1 | grep -aiE 'bootstrap|realm|error|exception' | tail -2 | tr '\n' ' ' | cut -c1-220)"
    done
    POLARIS_RUN=(docker run -d --name alt-polaris --network "$NET" --ip 10.231.77.70 -p 127.0.0.1:18181:8181 -p 127.0.0.1:18182:8182
      --user 10000:10001 --read-only --tmpfs /tmp "${PG_ENV[@]}"
      -e AWS_ACCESS_KEY_ID="${POC_S3_ACCESS_KEY}" -e AWS_SECRET_ACCESS_KEY="${POC_S3_SECRET_KEY}" -e AWS_REGION=us-east-1
      -e POLARIS_AUTHENTICATION_TYPE=external -e QUARKUS_OIDC_TENANT_ENABLED=true
      -e QUARKUS_OIDC_AUTH_SERVER_URL="$ISS" -e QUARKUS_OIDC_CLIENT_ID=polaris -e QUARKUS_OIDC_APPLICATION_TYPE=service
      -e QUARKUS_OIDC_TOKEN_AUDIENCE=polaris
      -e QUARKUS_OIDC_ROLES_ROLE_CLAIM_PATH=roles -e POLARIS_OIDC_PRINCIPAL_MAPPER_NAME_CLAIM_PATH=sub
      "$POLARIS_IMAGE")
    "${POLARIS_RUN[@]}" >/dev/null
    wait_http http://127.0.0.1:18182/q/health
    VERSION="$(docker logs alt-polaris 2>&1 | grep -aoE 'polaris-server [0-9][^ ]*' | head -1 || true)"
    REPORT="$DATA/report-polaris-prod-$(date +%Y%m%d-%H%M%S).txt"
    {
      echo "== Polaris probe, chart form ${VERSION:-} — $(date -Iseconds) — RGW 20.2.4, PostgreSQL 17"
      "$DATA/venv/bin/python" -I "$HERE/polaris_prod.py" 2>&1
      docker restart alt-polaris >/dev/null
      wait_http http://127.0.0.1:18182/q/health
      PROBE_STEP=2 "$DATA/venv/bin/python" -I "$HERE/polaris_prod.py" 2>&1
      echo "== fingerprint"
      docker stats --no-stream --format '{{.Name}} {{.CPUPerc}} {{.MemUsage}}' alt-polaris alt-pg
    } | tee "$REPORT"
    ok "report : $REPORT"
    exit 0
    ;;
  gravitino)
    docker rm -f alt-gravitino >/dev/null 2>&1 || true
    docker run -d --name alt-gravitino --network "$NET" --ip 10.231.77.71 -p 127.0.0.1:19001:9001 \
      -e GRAVITINO_ICEBERG_REST_CATALOG_BACKEND=memory -e GRAVITINO_ICEBERG_REST_WAREHOUSE="s3://graal-iceberg/gravitino/" \
      -e GRAVITINO_ICEBERG_REST_IO_IMPL=org.apache.iceberg.aws.s3.S3FileIO \
      -e GRAVITINO_ICEBERG_REST_S3_ENDPOINT=http://10.231.77.10:7480 -e GRAVITINO_ICEBERG_REST_S3_REGION=us-east-1 \
      -e GRAVITINO_ICEBERG_REST_S3_PATH_STYLE_ACCESS=true -e GRAVITINO_ICEBERG_REST_S3_TOKEN_SERVICE_ENDPOINT=http://10.231.77.10:7480 \
      -e GRAVITINO_ICEBERG_REST_S3_ACCESS_KEY="${POC_S3_ACCESS_KEY}" -e GRAVITINO_ICEBERG_REST_S3_SECRET_KEY="${POC_S3_SECRET_KEY}" \
      -e GRAVITINO_ICEBERG_REST_S3_ROLE_ARN="arn:aws:iam:::role/graal-iceberg-tenant" -e GRAVITINO_ICEBERG_REST_CREDENTIAL_PROVIDERS=s3-token \
      "$GRAVITINO_IMAGE" >/dev/null
    wait_http http://127.0.0.1:19001/iceberg/v1/config
    VERSION="$(docker exec alt-gravitino sh -c 'ls /opt/gravitino-iceberg-rest-server/libs | grep -oE "^gravitino-core-[0-9.]+[0-9]" | head -1' || true)"
    ;;
  *) die "unknown candidate: $CANDIDATE (polaris|polaris-oidc|polaris-trino|polaris-prod|gravitino)" ;;
esac

REPORT="$DATA/report-$CANDIDATE-$(date +%Y%m%d-%H%M%S).txt"
{
  echo "== red criterion probe ADR 0084 — $CANDIDATE ${VERSION:-} — $(date -Iseconds) — RGW 20.2.4"
  AK="$POC_S3_ACCESS_KEY" SK="$POC_S3_SECRET_KEY" PROBE_POLARIS_ROOT_SECRET="$PROBE_POLARIS_ROOT_SECRET" \
    "$DATA/venv/bin/python" -I "$HERE/${CANDIDATE//-/_}.py" 2>&1
} | tee "$REPORT"
ok "report : $REPORT"
