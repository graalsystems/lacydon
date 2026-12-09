#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Le critère ROUGE de l'ADR 0084 (emplacement d'une table non borné à son namespace) posé aux ALTERNATIVES
# de Lakekeeper, sur le même RGW 20.2.4 avec STS que la sonde Lakekeeper (../lakekeeper/rgw.sh).
#
#   dev/k3d/catalogue-alternatives/sonde.sh polaris     # Apache Polaris, configuration par défaut
#   dev/k3d/catalogue-alternatives/sonde.sh polaris-oidc  # Polaris derrière un émetteur unique (imite graal-api)
#   dev/k3d/catalogue-alternatives/sonde.sh polaris-trino # Trino 483 type=rest sur Polaris, identifiants vendus
#   dev/k3d/catalogue-alternatives/sonde.sh polaris-prod  # la forme du chart : PostgreSQL, amorce, OIDC externe seul
#   dev/k3d/catalogue-alternatives/sonde.sh gravitino   # serveur Iceberg REST de Gravitino
#   dev/k3d/catalogue-alternatives/sonde.sh --down      # retire les conteneurs (le RGW reste)
#
# Les sondes Python tournent sur l'HÔTE (venv dans dev/data/catalogue-alternatives/venv) contre les ports
# publiés : le RGW est à 127.0.0.1:7480, les catalogues le voient à 10.231.77.10:7480 sur le réseau du POC.
# Images : celles de l'amont tirées par digest (mesure locale, pas un déploiement). Rapport :
# dev/data/catalogue-alternatives/rapport-<candidat>-<date>.txt.
set -euo pipefail
# shellcheck source=../../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../../lib/common.sh"

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
NET=graal-rgw-poc
DATA="$REPO_ROOT/dev/data/catalogue-alternatives"
# Mesurées le 2026-10-23 sur ces digests de l'amont (`crane digest`). Le démon Docker du poste ne joignant
# plus les registres ce jour-là, elles ont été tirées par `crane pull` puis `docker load` : d'où le tag.
POLARIS_IMAGE="apache/polaris:latest"         # sha256:347615e736cab2c9be0d8c464552ac930be4755302bb0aeb745216bbae99ba5b
GRAVITINO_IMAGE="apache/gravitino-iceberg-rest:latest"  # sha256:80136ae753ee77735153fc1482a389018f8c2638a54f453cb96967c7194584c7
# Trino 483 : l'image locale de la pile des runtimes (même version que deploy/graal), faute de registre ce jour-là.
TRINO_IMAGE="${GRAAL_TRINO_IMAGE:-graal-rt-test/trino:483-netty4218}"
CONTAINERS=(alt-polaris alt-gravitino alt-trino alt-pg)

need docker openssl python3
ok() { printf '%s\n' "${C_GREEN}✔${C_OFF} $*"; }

if [ "${1:-}" = "--down" ]; then
  docker rm -f "${CONTAINERS[@]}" >/dev/null 2>&1 || true
  ok "sondes retirées (le RGW reste : dev/k3d/lakekeeper/rgw.sh --down)"
  exit 0
fi
CANDIDAT="${1:?usage : $0 polaris|gravitino|--down}"

"$HERE/../lakekeeper/rgw.sh"
# shellcheck disable=SC1091
. "$REPO_ROOT/dev/data/rgw-poc/keys.env"
mkdir -p "$DATA"
if [ ! -s "$DATA/sonde.env" ]; then
  tire="$(openssl rand -hex 16)"
  ( umask 077; printf 'PROBE_POLARIS_ROOT_SECRET=%s\n' "$tire" > "$DATA/sonde.env" )
fi
if ! grep -q '^PROBE_PG_PASSWORD=' "$DATA/sonde.env"; then
  tire="$(openssl rand -hex 16)"
  ( umask 077; printf 'PROBE_PG_PASSWORD=%s\n' "$tire" >> "$DATA/sonde.env" )
fi
# shellcheck disable=SC1091
. "$DATA/sonde.env"
[ -x "$DATA/venv/bin/python" ] || { python3 -m venv "$DATA/venv"; "$DATA/venv/bin/pip" install -q requests boto3 'pyiceberg[pyarrow]==0.10.0' pyjwt cryptography; }

wait_http() {
  local url="$1" i
  for i in $(seq 1 90); do curl -s -o /dev/null "$url" && return 0; sleep 2; done
  die "$url ne répond pas"
}

# L'émetteur tourne sur l'HÔTE (pip ne passe pas dans les conteneurs du poste), joint par Polaris en
# host.docker.internal ; il s'arrête avec la sonde.
start_emetteur() {
  "$DATA/venv/bin/pip" install -q pyjwt cryptography
  ISS="http://host.docker.internal:18555/iceberg/oidc"
  setsid "$DATA/venv/bin/python" -I "$HERE/emetteur.py" "$ISS" 0.0.0.0 18555 >"$DATA/emetteur.log" 2>&1 &
  EMETTEUR=$!
  trap 'kill "$EMETTEUR" 2>/dev/null || true' EXIT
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

case "$CANDIDAT" in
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
    T() { printf '• %s → %s\n' "$1" "$(docker exec alt-trino trino --server localhost:8080 --user sonde --output-format CSV --execute "$2" 2>&1 | tail -2 | tr '\n' ' ' | cut -c1-260)"; }
    RAPPORT="$DATA/rapport-polaris-trino-$(date +%Y%m%d-%H%M%S).txt"
    {
      echo "== sonde Trino 483 sur Polaris ${VERSION:-} — $(date -Iseconds) — RGW 20.2.4"
      T "SHOW SCHEMAS" "SHOW SCHEMAS FROM iceberg"
      T "CREATE TABLE t_a.ventes" "CREATE TABLE iceberg.t_a.ventes (region varchar, valeur bigint)"
      T "INSERT (identifiants vendus)" "INSERT INTO iceberg.t_a.ventes VALUES ('bretagne', 3), ('normandie', 4)"
      T "SELECT" "SELECT count(*), sum(valeur) FROM iceberg.t_a.ventes"
      T "CTAS" "CREATE TABLE iceberg.t_a.ventes_agg AS SELECT region, sum(valeur) AS total FROM iceberg.t_a.ventes GROUP BY region"
      T "\$snapshots" "SELECT count(*) FROM iceberg.t_a.\"ventes\$snapshots\""
      T "ROUGE : CREATE TABLE t_a.x WITH (location sous t_b/)" "CREATE TABLE iceberg.t_a.vol (x bigint) WITH (location = 's3://graal-iceberg/graal/t_b/vol')"
      T "ROUGE : CTAS t_a.y WITH (location sous t_b/)" "CREATE TABLE iceberg.t_a.vol2 WITH (location = 's3://graal-iceberg/graal/t_b/vol2') AS SELECT 1 AS x"
      T "ROUGE : CALL register_table vers un metadata sous t_b/" "CALL iceberg.system.register_table(schema_name => 't_a', table_name => 'vol3', table_location => 's3://graal-iceberg/graal/t_b/')"
      T "DROP TABLE" "DROP TABLE iceberg.t_a.ventes_agg"
      echo "== empreinte au repos"
      docker stats --no-stream --format '{{.Name}} {{.CPUPerc}} {{.MemUsage}}' alt-polaris alt-trino
    } | tee "$RAPPORT"
    ok "rapport : $RAPPORT"
    exit 0
    ;;
  polaris-oidc)
    start_emetteur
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
    start_emetteur
    PG_URL="jdbc:postgresql://10.231.77.73:5432/polaris"
    docker rm -f alt-pg alt-polaris >/dev/null 2>&1 || true
    docker run -d --name alt-pg --network "$NET" --ip 10.231.77.73 -e POSTGRES_USER=polaris -e POSTGRES_DB=polaris \
      -e POSTGRES_PASSWORD="$PROBE_PG_PASSWORD" postgres:17-alpine >/dev/null
    for _ in $(seq 1 30); do docker exec alt-pg pg_isready -U polaris >/dev/null 2>&1 && break; sleep 1; done
    sleep 2
    # Le schéma est un geste de DBA (Polaris ne le crée pas) : dans le chart, l'opérateur Zalando le pose.
    docker exec alt-pg psql -q -U polaris -d polaris -c 'CREATE SCHEMA IF NOT EXISTS polaris_schema'
    PG_ENV=(-e POLARIS_PERSISTENCE_TYPE=relational-jdbc -e QUARKUS_DATASOURCE_USERNAME=polaris
            -e QUARKUS_DATASOURCE_PASSWORD="$PROBE_PG_PASSWORD" -e QUARKUS_DATASOURCE_JDBC_URL="$PG_URL")
    # Amorce, deux fois (idempotence). Le secret de root est TIRÉ et jeté : en authentification externe
    # seule, aucun jeton interne n'est émis, il ne sert à rien.
    for passe in 1 2; do
      jete="$(openssl rand -hex 16)"
      printf '• amorce %s (outil d'"'"'administration, non root, rootfs en lecture seule) → %s\n' "$passe" \
        "$(docker run --rm --network "$NET" --user 10000:10001 --read-only --tmpfs /tmp "${PG_ENV[@]}" \
            apache/polaris-admin-tool:1.8.0 bootstrap -r POLARIS -c "POLARIS,root,${jete}" 2>&1 | grep -aiE 'bootstrap|realm|error|exception' | tail -2 | tr '\n' ' ' | cut -c1-220)"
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
    RAPPORT="$DATA/rapport-polaris-prod-$(date +%Y%m%d-%H%M%S).txt"
    {
      echo "== sonde Polaris, forme du chart ${VERSION:-} — $(date -Iseconds) — RGW 20.2.4, PostgreSQL 17"
      "$DATA/venv/bin/python" -I "$HERE/polaris_prod.py" 2>&1
      docker restart alt-polaris >/dev/null
      wait_http http://127.0.0.1:18182/q/health
      PROBE_STEP=2 "$DATA/venv/bin/python" -I "$HERE/polaris_prod.py" 2>&1
      echo "== empreinte"
      docker stats --no-stream --format '{{.Name}} {{.CPUPerc}} {{.MemUsage}}' alt-polaris alt-pg
    } | tee "$RAPPORT"
    ok "rapport : $RAPPORT"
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
  *) die "candidat inconnu : $CANDIDAT (polaris|polaris-oidc|polaris-trino|polaris-prod|gravitino)" ;;
esac

RAPPORT="$DATA/rapport-$CANDIDAT-$(date +%Y%m%d-%H%M%S).txt"
{
  echo "== sonde critère rouge ADR 0084 — $CANDIDAT ${VERSION:-} — $(date -Iseconds) — RGW 20.2.4"
  AK="$POC_S3_ACCESS_KEY" SK="$POC_S3_SECRET_KEY" PROBE_POLARIS_ROOT_SECRET="$PROBE_POLARIS_ROOT_SECRET" \
    "$DATA/venv/bin/python" -I "$HERE/${CANDIDAT//-/_}.py" 2>&1
} | tee "$RAPPORT"
ok "rapport : $RAPPORT"
