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
# La SONDE de l'ADR 0084 : Lakekeeper, OpenFGA, le pont OPA et Trino 483, configurés EXACTEMENT comme le
# chart deploy/graal les rend, sur un RGW 20.2.4 avec STS (rgw.sh) — en conteneurs, sans k3d ni
# graal-api (son émetteur OIDC est imité par sonde/issuer.py, même forme de jeton).
#
#   dev/k3d/lakekeeper/sonde.sh            # monte la pile, rejoue les preuves, écrit le rapport
#   dev/k3d/lakekeeper/sonde.sh --down     # retire la pile (le RGW reste : rgw.sh --down)
#   dev/k3d/lakekeeper/sonde.sh --securite # sur la pile montée : les questions de la revue de sécurité du lot 1 (sonde/securite.py)
#
# Pourquoi une sonde hors k3d : ce qu'elle prouve ne dépend pas de graal-api — que Lakekeeper croit un
# émetteur unique pour des sujets `<locataire>~<id>`, qu'il VEND des identifiants bornés à la table sur
# le RGW de la version de `data`, que le pont OPA (politiques du chart) décide pour l'utilisateur de
# session, que Trino 483 lit en `type=rest` + OAuth2 + identifiants vendus. Elle tourne en quelques
# minutes, sans les verrous de la pile A, et isole un défaut d'intégration d'un défaut de graal-api.
# La preuve AVEC graal-api (jetons de run, impersonation par JDBC, projection du RBAC) est celle de
# poc-k3d.sh.
#
# Rapport : dev/data/lakekeeper-sonde/rapport-<date>.txt. Secrets tirés au premier lancement :
# dev/data/lakekeeper-sonde/sonde.env (gitignoré, chmod 600). Images : celles des copies Harbor,
# tirées par DIGEST de l'amont (graal-lakekeeper:v0.14.1, graal-openfga:v1.14.2, graal-opa:1.19.1-static).
set -euo pipefail
# shellcheck source=../../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../../lib/common.sh"

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
NET=graal-rgw-poc
DATA="$REPO_ROOT/dev/data/lakekeeper-sonde"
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
  ok "sonde retirée (le RGW reste : dev/k3d/lakekeeper/rgw.sh --down)"
  exit 0
fi

MODE="${1:-}"   # lu AVANT les `set --` de la boucle des images, qui écrasent $1
mkdir -p "$DATA"
if [ ! -s "$DATA/sonde.env" ]; then
  umask 077
  pg="$(openssl rand -hex 12)"; fga="$(openssl rand -hex 16)"; enc="$(openssl rand -hex 16)"
  trino="$(openssl rand -hex 16)"; opa="$(openssl rand -hex 16)"
  {
    echo "SONDE_PG=${pg}"
    echo "SONDE_FGA=${fga}"
    echo "SONDE_ENC=${enc}"
    echo "SONDE_TRINO_SECRET=${trino}"
    echo "SONDE_OPA_SECRET=${opa}"
  } > "$DATA/sonde.env"
fi
# shellcheck disable=SC1091
. "$DATA/sonde.env"

"$HERE/rgw.sh"
# shellcheck disable=SC1091
. "$REPO_ROOT/dev/data/rgw-poc/keys.env"

for pair in "$LK_DIGEST graal-lakekeeper:v0.14.1" "$FGA_DIGEST graal-openfga:v1.14.2" "$OPA_DIGEST graal-opa:1.19.1-static"; do
  set -- $pair
  docker image inspect "$2" >/dev/null 2>&1 || { docker pull -q "$1" >/dev/null && docker tag "$1" "$2"; }
done

running() { docker ps --format '{{.Names}}' | grep -qx "$1"; }

# ── Émetteur OIDC (imite graal-api), PostgreSQL, OpenFGA, Lakekeeper ─────────────────────────────
running lk-poc-issuer || docker run -d --name lk-poc-issuer --network "$NET" --ip 10.231.77.20 \
  -e SONDE_TRINO_SECRET="${SONDE_TRINO_SECRET}" -e SONDE_OPA_SECRET="${SONDE_OPA_SECRET}" -v "$HERE/sonde:/app:ro" "$PY_IMAGE" \
  sh -c 'pip install -q pyjwt cryptography >/dev/null 2>&1 && cd /tmp && python /app/issuer.py http://10.231.77.20:18555/iceberg/oidc 0.0.0.0 18555' >/dev/null
if ! running lk-poc-pg; then
  docker run -d --name lk-poc-pg --network "$NET" --ip 10.231.77.30 -e POSTGRES_PASSWORD="${SONDE_PG}" postgres:17-alpine >/dev/null
  for _ in $(seq 1 30); do docker exec lk-poc-pg pg_isready -q -h 127.0.0.1 2>/dev/null && break; sleep 1; done
  docker exec -e P="${SONDE_PG}" lk-poc-pg sh -c 'psql -q -U postgres -c "create role lakekeeper login password '"'"'$P'"'"'" -c "create database lakekeeper owner lakekeeper" -c "create role openfga login password '"'"'$P'"'"'" -c "create database openfga owner openfga"'
fi
fga_env=(-e OPENFGA_DATASTORE_ENGINE=postgres -e "OPENFGA_DATASTORE_URI=postgres://10.231.77.30:5432/openfga?sslmode=disable"
         -e OPENFGA_DATASTORE_USERNAME=openfga -e "OPENFGA_DATASTORE_PASSWORD=${SONDE_PG}")
if ! running lk-poc-openfga; then
  docker run --rm --network "$NET" "${fga_env[@]}" --user 65532 --read-only graal-openfga:v1.14.2 migrate >/dev/null 2>&1
  docker run -d --name lk-poc-openfga --network "$NET" --ip 10.231.77.31 "${fga_env[@]}" -e OPENFGA_AUTHN_METHOD=preshared \
    -e "OPENFGA_AUTHN_PRESHARED_KEYS=${SONDE_FGA}" -e OPENFGA_PLAYGROUND_ENABLED=false -e OPENFGA_LOG_FORMAT=json \
    --user 65532 --read-only graal-openfga:v1.14.2 run >/dev/null
fi
# L'environnement de `graal.lakekeeperEnv` (deploy/graal/templates/_helpers.tpl), adresses de la sonde.
lk_env=(-e LAKEKEEPER__PG_HOST_W=10.231.77.30 -e LAKEKEEPER__PG_PORT=5432 -e LAKEKEEPER__PG_DATABASE=lakekeeper
        -e LAKEKEEPER__PG_SSL_MODE=disable -e LAKEKEEPER__PG_USER=lakekeeper -e "LAKEKEEPER__PG_PASSWORD=${SONDE_PG}"
        -e LAKEKEEPER__SECRET_BACKEND=postgres -e "LAKEKEEPER__PG_ENCRYPTION_KEY=${SONDE_ENC}" -e LAKEKEEPER__AUTHZ_BACKEND=openfga
        -e LAKEKEEPER__OPENFGA__ENDPOINT=http://10.231.77.31:8081 -e "LAKEKEEPER__OPENFGA__API_KEY=${SONDE_FGA}"
        -e LAKEKEEPER__OPENID_PROVIDER_URI=http://10.231.77.20:18555/iceberg/oidc -e LAKEKEEPER__OPENID_AUDIENCE=lakekeeper
        -e LAKEKEEPER__OPENID_SCOPE=lakekeeper -e LAKEKEEPER__OPENID_SUBJECT_CLAIM=sub
        -e 'LAKEKEEPER__INSTANCE_ADMINS=["oidc~graal-api"]' -e LAKEKEEPER__ENABLE_DEFAULT_PROJECT=true
        -e LAKEKEEPER__LISTEN_PORT=8181 -e LAKEKEEPER__BASE_URI=http://10.231.77.40:8181 -e LAKEKEEPER__USE_X_FORWARDED_HEADERS=false
        -e LAKEKEEPER__SERVE_SWAGGER_UI=false -e LAKEKEEPER__UI__ENABLE_SURVEYS=false -e RUST_LOG=info)
if ! running lk-poc-lakekeeper; then
  # Le fournisseur OIDC est REQUIS au démarrage (fournisseur principal) : on attend l'émetteur.
  for _ in $(seq 1 30); do
    docker exec lk-poc-issuer python -c 'import urllib.request;urllib.request.urlopen("http://127.0.0.1:18555/iceberg/oidc/jwks")' >/dev/null 2>&1 && break
    sleep 2
  done
  docker run --rm --network "$NET" "${lk_env[@]}" --user 65532 --read-only --tmpfs /tmp graal-lakekeeper:v0.14.1 migrate >/dev/null 2>&1
  docker run -d --name lk-poc-lakekeeper --network "$NET" --ip 10.231.77.40 "${lk_env[@]}" --user 65532 --read-only --tmpfs /tmp \
    graal-lakekeeper:v0.14.1 serve >/dev/null
  sleep 5
fi
ok "Lakekeeper démarré (non root 65532, rootfs en lecture seule)"

# ── Pont OPA : les politiques du CHART, montées comme le ConfigMap (amont/ + graal/) ─────────────
rm -rf "$DATA/opa" && mkdir -p "$DATA/opa/amont" "$DATA/opa/graal"
cp -r "$REPO_ROOT/deploy/graal/files/opa-bridge/lakekeeper-v0.14.1/"{configuration.rego,lakekeeper,trino} "$DATA/opa/amont/"
cp "$REPO_ROOT/deploy/graal/files/opa-bridge/graal/"*.rego "$DATA/opa/graal/"
docker rm -f lk-poc-opa >/dev/null 2>&1 || true
docker run -d --name lk-poc-opa --network "$NET" --ip 10.231.77.50 --user 1000:1000 --read-only -v "$DATA/opa:/policies:ro" \
  -e LAKEKEEPER_URL=http://10.231.77.40:8181 -e LAKEKEEPER_TOKEN_ENDPOINT=http://10.231.77.20:18555/iceberg/oidc/token \
  -e LAKEKEEPER_CLIENT_ID=opa-bridge -e "LAKEKEEPER_CLIENT_SECRET=${SONDE_OPA_SECRET}" -e LAKEKEEPER_SCOPE=lakekeeper \
  -e TRINO_DEV_CATALOG_NAME=iceberg -e LAKEKEEPER_DEV_WAREHOUSE=graal -e TRINO_PROD_CATALOG_NAME=__graal_absent_prod \
  -e TRINO_DEMO_CATALOG_NAME=__graal_absent_demo -e TRINO_LAKEKEEPER_CATALOG_NAME=__graal_absent_lakekeeper \
  -e TRINO_ALLOW_UNMANAGED_CATALOGS=false \
  graal-opa:1.19.1-static run --server --addr=0.0.0.0:8181 --log-format=json --log-level=info --skip-version-check /policies >/dev/null

rapport="$DATA/rapport-$(date +%Y%m%d-%H%M%S).txt"
py() { docker run --rm --network "$NET" -e "AK=${POC_S3_ACCESS_KEY}" -e "SK=${POC_S3_SECRET_KEY}" -v "$HERE/sonde:/app:ro" "$PY_IMAGE" \
         sh -c "pip install -q 'pyiceberg[pyarrow,sql-sqlite]==0.10.0' requests boto3 pyjwt cryptography >/dev/null 2>&1; python /app/$1" 2>&1 \
       | grep -vE '^\[notice\]|^WARNING: Running pip'; }
if [ "$MODE" = "--securite" ]; then
  running lk-poc-lakekeeper || die "sonde absente : dev/k3d/lakekeeper/sonde.sh d'abord"
  rapport="$DATA/securite-$(date +%Y%m%d-%H%M%S).txt"
  {
    py securite.py
    # Par Trino (OPA) : DESCRIBE OUTPUT passe-t-il par SelectFromColumns ? Le CTAS d'un principal de jobs SQL est-il
    # borné à SON namespace ? (Trino parle à Lakekeeper sous l'identité trino-catalog : seul OPA borne la session.)
    t() { echo "• Trino, $1 : $2 → $(docker exec lk-poc-trino trino --server localhost:8080 --user "$1" --execute "$2" 2>&1 | grep -v '^$' | tail -1)"; }
    t "energie-demo~u-a" "PREPARE q FROM SELECT * FROM iceberg.t_energie_demo.preuve_lakekeeper; DESCRIBE OUTPUT q"
    t "autre~u-b" "PREPARE q FROM SELECT * FROM iceberg.t_energie_demo.preuve_lakekeeper; DESCRIBE OUTPUT q"
    t "energie-demo~graal-sql-jobs" "CREATE TABLE iceberg.t_energie_demo.ctas_sonde_$$ AS SELECT 1 AS x"
    t "energie-demo~graal-sql-jobs" "DROP TABLE iceberg.t_energie_demo.ctas_sonde_$$"
    t "energie-demo~graal-sql-jobs" "CREATE TABLE iceberg.t_autre.ctas_sonde_$$ AS SELECT 1 AS x"
    t "autre~u-b" "CREATE TABLE iceberg.t_energie_demo.ctas_sonde_b_$$ AS SELECT 1 AS x"
    t "autre~u-b" "DROP TABLE iceberg.t_energie_demo.preuve_lakekeeper"
  } | tee "$rapport"
  ok "rapport : $rapport"
  exit 0
fi
{
  echo "== sonde ADR 0084, $(date -Iseconds) — RGW $(docker exec graal-rgw-poc ceph --version | awk '{print $3}')"
  echo "== critères 2, 3, 5 : Lakekeeper, identifiants vendus, register"
  py probe.py
  echo "== critère 4 (décision) : pont OPA"
  py opa_probe.py
} | tee "$rapport"

# ── Trino 483 en type=rest, OAuth2 (client trino-catalog), identifiants vendus, contrôle OPA ────
docker rm -f lk-poc-trino >/dev/null 2>&1 || true
docker run -d --name lk-poc-trino --network "$NET" --ip 10.231.77.60 --memory 2g --user 1000:1000 \
  -e "TRINO_CATALOG_CREDENTIAL=trino-catalog:${SONDE_TRINO_SECRET}" -v "$HERE/sonde/trino:/etc/trino:ro" --tmpfs /tmp:exec \
  "$TRINO_IMAGE" >/dev/null
for _ in $(seq 1 60); do
  docker exec lk-poc-trino curl -s http://localhost:8080/v1/info 2>/dev/null | grep -q '"starting":false' && break; sleep 3
done
T() { docker exec lk-poc-trino trino --server localhost:8080 --user "$1" --output-format CSV --execute "$2" 2>&1 | tail -2 | tr '\n' ' '; echo; }
{
  echo "== critère 4 : Trino 483 type=rest + OAuth2 + identifiants vendus + OPA, SANS le contrôle EXPLAIN de graal-api"
  echo "A  SHOW SCHEMAS            : $(T energie-demo~u-a 'SHOW SCHEMAS FROM iceberg')"
  echo "A  SELECT sa table          : $(T energie-demo~u-a 'SELECT count(*), sum(valeur) FROM iceberg.t_energie_demo.preuve_lakekeeper')"
  echo "B  SHOW SCHEMAS            : $(T autre~u-b 'SHOW SCHEMAS FROM iceberg')"
  echo "B  SELECT la table de A     : $(T autre~u-b 'SELECT count(*) FROM iceberg.t_energie_demo.preuve_lakekeeper')"
  echo "B  SHOW TABLES de A         : $(T autre~u-b 'SHOW TABLES FROM iceberg.t_energie_demo')"
  echo "B  information_schema       : $(T autre~u-b "SELECT table_schema, table_name FROM iceberg.information_schema.tables WHERE table_schema LIKE 't_%'")"
  echo "graal-query (sans grant)    : $(T graal-query 'SELECT count(*) FROM iceberg.t_energie_demo.preuve_lakekeeper')"
  echo "== critère 7 : empreinte au repos"
  docker stats --no-stream --format '{{.Name}} {{.CPUPerc}} {{.MemUsage}}' lk-poc-lakekeeper lk-poc-openfga lk-poc-opa lk-poc-trino
} | tee -a "$rapport"
ok "rapport : $rapport"
