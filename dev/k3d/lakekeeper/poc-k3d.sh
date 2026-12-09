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
# Le POC de l'ADR 0084 AVEC graal-api, sur la pile A (compose + k3d), SANS toucher à la release `graal`
# du cluster partagé : graal-api (image de la branche) tourne en conteneur sur son propre port, comme
# dev/api-image.sh le fait pour chaque chantier ; Lakekeeper, OpenFGA, le pont OPA, un Trino 483 en
# mode `rest` et le RGW 20.2.4 tournent en conteneurs branchés au réseau du cluster k3d — les runs de
# `graal-run` les joignent par leur adresse sur ce réseau.
#
#   dev/verrou.sh pile-a 90m -- dev/k3d/lakekeeper/poc-k3d.sh up        # monte (graal-api:lakekeeper doit exister)
#   dev/verrou.sh pile-a 60m -- uv run --project dev/seed python dev/k3d/lakekeeper/poc-k3d.py   # les critères
#   dev/verrou.sh pile-a 10m -- dev/k3d/lakekeeper/poc-k3d.sh api rest  # graal-api dans un autre état (poc-k3d.py le fait)
#   dev/verrou.sh pile-a 10m -- dev/k3d/lakekeeper/poc-k3d.sh down      # retire (le RGW reste)
#
# ┌─ POURQUOI PAS LA RELEASE `graal` DU CLUSTER ────────────────────────────────────────────────────┐
# │ Basculer le Trino du cluster partagé en `rest` casserait le chantier qui s'en sert au même       │
# │ moment (catalogue JDBC). Ici, rien de la pile A n'est modifié : le Trino de la plateforme reste  │
# │ en JDBC, la base `iceberg` n'est que LUE (enregistrement) — sauf par la réconciliation inverse,  │
# │ qui n'écrit que les tables qu'un run du POC a fait avancer dans Lakekeeper.                     │
# │ Le rendu du chart en mode `rest` est contrôlé par deploy/check-charts.sh (couche 10) ; la       │
# │ configuration de chaque conteneur ici est celle de ce rendu (graal.lakekeeperEnv,                │
# │ graal.trinoRestCatalog, opa.yaml) aux adresses près.                                            │
# └──────────────────────────────────────────────────────────────────────────────────────────────────┘
#
# Le Trino du POC présente le certificat du Trino de la plateforme k3d (Secret graal-trino-tls, nom
# `graal-trino`, alias réseau) : graal-api le vérifie avec l'autorité que dev/api-image.sh lui monte
# déjà. Clé JWT : TRINO_JWT_KEY de dev/.env, la même que graal-api.
set -euo pipefail
# shellcheck source=../../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../../lib/common.sh"
verrou_attendu pile-a

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DATA="$REPO_ROOT/dev/data/lakekeeper-k3d"
PORT="${GRAAL_LK_API_PORT:-8195}"
API="graal-api-local-$PORT"
K3DNET="k3d-$K3D_CLUSTER"
LKNET=graal-rgw-poc
CONTAINERS=(lk-k3d-trino lk-k3d-opa lk-k3d-lakekeeper lk-k3d-openfga)
ok() { printf '%s\n' "${C_GREEN}✔${C_OFF} $*"; }
k() { kubectl --context "$K3D_CONTEXT" "$@"; }
need docker openssl kubectl curl

ip_on() { docker inspect "$1" -f "{{with index .NetworkSettings.Networks \"$2\"}}{{.IPAddress}}{{end}}"; }
running() { docker ps --format '{{.Names}}' | grep -qx "$1"; }
# /health de Lakekeeper, depuis l'émetteur de la sonde (même réseau graal-rgw-poc ; l'image de graal-api n'a pas curl).
lk_sain() { docker exec lk-poc-issuer python -c 'import urllib.request; urllib.request.urlopen("http://lk-k3d-lakekeeper:8181/health", timeout=5)' >/dev/null 2>&1; }

down() {
  docker rm -f "${CONTAINERS[@]}" >/dev/null 2>&1 || true
  GRAAL_API_LOCAL_PORT="$PORT" "$REPO_ROOT/dev/api-image.sh" --stop || true
  ok "POC k3d retiré (RGW et sonde intacts)"
}

secrets() {
  mkdir -p "$DATA"
  if [ ! -s "$DATA/secrets.env" ]; then
    umask 077
    local sk tc oc
    sk="$(openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 2>/dev/null | base64 -w0)"
    tc="$(openssl rand -hex 24)"; oc="$(openssl rand -hex 24)"
    {
      echo "LK_SIGNING=${sk}"
      echo "LK_TRINO=${tc}"
      echo "LK_OPA=${oc}"
    } > "$DATA/secrets.env"
  fi
  # shellcheck disable=SC1091
  . "$DATA/secrets.env"
  # shellcheck disable=SC1091
  . "$REPO_ROOT/dev/data/rgw-poc/keys.env"
  # shellcheck disable=SC1091
  . "$REPO_ROOT/dev/data/lakekeeper-sonde/sonde.env"
}

# graal-api de la branche dans l'un des trois états de la bascule (ADR 0084 §5), pilotés par DRAPEAUX
# comme sur dev — aucune route d'administration :
#   register : catalogue jdbc, enregistrement d'ombre (étape 2) — la passe périodique enregistre ;
#   rest     : Lakekeeper maître (étape 4), contrôle EXPLAIN coupé (étape 5), Trino du POC ;
#   reverse  : catalogue jdbc, réconciliation inverse (retour arrière).
# Réconciliation toutes les minutes ; son élection est la sienne (verrou consultatif « …4C ») : aucune
# autre instance de la base partagée ne porte ce code, ce graal-api en est donc le leader.
api_start() {
  local mode="$1" rgw subnet egress flags
  rgw="$(cat "$REPO_ROOT/dev/data/rgw-poc/k3d-ip")"
  subnet="$(docker network inspect "$K3DNET" -f '{{(index .IPAM.Config 0).Subnet}}')"
  egress="$(docker inspect graal-api-local-8191 --format '{{range .Config.Env}}{{println .}}{{end}}' 2>/dev/null \
    | sed -n 's/^GRAAL_RUN_NETWORK_POLICY_EGRESS_CIDRS=//p')"
  egress="${egress:+$egress,}$rgw/32:7480,$subnet:8181"   # IP de Lakekeeper inconnue avant son démarrage : le sous-réseau k3d, port 8181 seul
  case "$mode" in
    register) flags="GRAAL_ICEBERG_CATALOG=jdbc GRAAL_ICEBERG_LAKEKEEPER_SHADOW_REGISTER=true" ;;
    rest)     flags="GRAAL_ICEBERG_CATALOG=rest GRAAL_DATAWAREHOUSE_TRINO_URL=https://graal-trino:8443 GRAAL_DATAWAREHOUSE_TRINO_PLAN_CHECK_ENABLED=false" ;;
    reverse)  flags="GRAAL_ICEBERG_CATALOG=jdbc GRAAL_ICEBERG_LAKEKEEPER_REVERSE=true" ;;
    *) die "mode de graal-api inconnu : $mode (register|rest|reverse)" ;;
  esac
  GRAAL_API_LOCAL_PORT="$PORT" GRAAL_API_EXTRA_ENV="$flags \
GRAAL_ICEBERG_LAKEKEEPER_URL=http://lk-k3d-lakekeeper:8181 \
GRAAL_ICEBERG_LAKEKEEPER_WAREHOUSE=graal \
GRAAL_ICEBERG_LAKEKEEPER_RECONCILE_INTERVAL=PT1M \
GRAAL_ICEBERG_OIDC_ISSUER=http://$API:8080/iceberg/oidc \
GRAAL_ICEBERG_CATALOG_SIGNING_KEY=${LK_SIGNING} \
GRAAL_ICEBERG_TRINO_CLIENT_SECRET=${LK_TRINO} \
GRAAL_ICEBERG_OPA_CLIENT_SECRET=${LK_OPA} \
GRAAL_ICEBERG_LAKEKEEPER_STORAGE_BUCKET=graal-iceberg \
GRAAL_ICEBERG_LAKEKEEPER_STORAGE_ENDPOINT=http://$rgw:7480 \
GRAAL_ICEBERG_LAKEKEEPER_STORAGE_STS_ROLE_ARN=arn:aws:iam:::role/graal-iceberg-tenant \
GRAAL_ICEBERG_LAKEKEEPER_S3_ACCESS_KEY=${POC_S3_ACCESS_KEY} \
GRAAL_ICEBERG_LAKEKEEPER_S3_SECRET_KEY=${POC_S3_SECRET_KEY} \
GRAAL_RUN_NETWORK_POLICY_EGRESS_CIDRS=$egress" "$REPO_ROOT/dev/api-image.sh" --tag lakekeeper
  for _ in $(seq 1 90); do curl -sf "http://127.0.0.1:$PORT/iceberg/oidc/.well-known/openid-configuration" >/dev/null && break; sleep 2; done
  curl -sf "http://127.0.0.1:$PORT/iceberg/oidc/.well-known/openid-configuration" >/dev/null || die "émetteur OIDC de graal-api muet (docker logs $API)"
  ok "graal-api:lakekeeper ($mode) sur 127.0.0.1:$PORT, émetteur http://$API:8080/iceberg/oidc"
}

up() {
  docker image inspect graal-api:lakekeeper >/dev/null 2>&1 || die "image graal-api:lakekeeper absente (construite sous le verrou lourd)"
  [ -s "$REPO_ROOT/dev/data/lakekeeper-sonde/sonde.env" ] || die "lancer d'abord dev/k3d/lakekeeper/sonde.sh (PostgreSQL et secrets de la pile Lakekeeper)"
  "$HERE/rgw.sh" --k3d
  secrets
  local rgw
  rgw="$(cat "$REPO_ROOT/dev/data/rgw-poc/k3d-ip")"

  # 1. Les tables de la pile A, recopiées CLÉ POUR CLÉ du SeaweedFS vers le RGW : les metadata_location
  #    du catalogue JDBC (s3://graal-iceberg/…) désignent alors les mêmes objets sur l'un et l'autre.
  uv run -q --with boto3 python -I "$HERE/miroir-bucket.py" \
    --source "http://127.0.0.1:$(setting GRAAL_S3_PORT 8333)" --source-key "$(setting S3_ACCESS_KEY "$(setting S3_ACCESS_KEY_ID graal-dev)")" \
    --source-secret "$(setting S3_SECRET_KEY "$(setting S3_SECRET_ACCESS_KEY graal-dev-secret)")" \
    --cible http://127.0.0.1:7480 --bucket graal-iceberg --compte "$DATA/objets-avant"

  # 2. Bases neuves pour Lakekeeper et OpenFGA (dans le PostgreSQL de la sonde).
  docker exec -e P="${SONDE_PG}" lk-poc-pg sh -c 'for d in lakekeeper_k3d openfga_k3d; do
      psql -q -U postgres -tc "select 1 from pg_database where datname = '"'"'$d'"'"'" | grep -q 1 \
        || psql -q -U postgres -c "create database $d owner $(echo $d | cut -d_ -f1)"; done'

  # 3. OpenFGA, puis Lakekeeper (APRÈS graal-api : son émetteur est le fournisseur principal, requis).
  local fga_env=(-e OPENFGA_DATASTORE_ENGINE=postgres -e "OPENFGA_DATASTORE_URI=postgres://10.231.77.30:5432/openfga_k3d?sslmode=disable"
                 -e OPENFGA_DATASTORE_USERNAME=openfga -e "OPENFGA_DATASTORE_PASSWORD=${SONDE_PG}")
  if ! running lk-k3d-openfga; then
    docker run --rm --network "$LKNET" "${fga_env[@]}" --user 65532 --read-only graal-openfga:v1.14.2 migrate >/dev/null 2>&1
    docker run -d --name lk-k3d-openfga --network "$LKNET" "${fga_env[@]}" -e OPENFGA_AUTHN_METHOD=preshared \
      -e "OPENFGA_AUTHN_PRESHARED_KEYS=${SONDE_FGA}" -e OPENFGA_PLAYGROUND_ENABLED=false -e OPENFGA_LOG_FORMAT=json -e OPENFGA_HTTP_ENABLED=false \
      --user 65532 --read-only graal-openfga:v1.14.2 run >/dev/null
  fi
  # Sur le réseau du cluster AUSSI, comme dans le namespace `graal` : le refus des runs (HTTP coupé) se prouve là.
  docker inspect lk-k3d-openfga --format '{{json .NetworkSettings.Networks}}' | grep -q "\"$K3DNET\"" \
    || docker network connect "$K3DNET" lk-k3d-openfga
  # Lakekeeper reçoit son adresse k3d AVANT de démarrer : on le crée arrêté, on le branche, on lit l'IP.
  if ! docker inspect lk-k3d-lakekeeper >/dev/null 2>&1; then
    docker create --name lk-k3d-lakekeeper --network "$LKNET" --user 65532 --read-only --tmpfs /tmp \
      -e LAKEKEEPER__PG_HOST_W=10.231.77.30 -e LAKEKEEPER__PG_PORT=5432 -e LAKEKEEPER__PG_DATABASE=lakekeeper_k3d \
      -e LAKEKEEPER__PG_SSL_MODE=disable -e LAKEKEEPER__PG_USER=lakekeeper -e "LAKEKEEPER__PG_PASSWORD=${SONDE_PG}" \
      -e LAKEKEEPER__SECRET_BACKEND=postgres -e "LAKEKEEPER__PG_ENCRYPTION_KEY=${SONDE_ENC}" -e LAKEKEEPER__AUTHZ_BACKEND=openfga \
      -e "LAKEKEEPER__OPENFGA__ENDPOINT=http://$(ip_on lk-k3d-openfga "$LKNET"):8081" -e "LAKEKEEPER__OPENFGA__API_KEY=${SONDE_FGA}" \
      -e "LAKEKEEPER__OPENID_PROVIDER_URI=http://$API:8080/iceberg/oidc" -e LAKEKEEPER__OPENID_AUDIENCE=lakekeeper \
      -e LAKEKEEPER__OPENID_SCOPE=lakekeeper -e LAKEKEEPER__OPENID_SUBJECT_CLAIM=sub \
      -e 'LAKEKEEPER__INSTANCE_ADMINS=["oidc~graal-api"]' -e LAKEKEEPER__ENABLE_DEFAULT_PROJECT=true -e LAKEKEEPER__LISTEN_PORT=8181 \
      -e LAKEKEEPER__USE_X_FORWARDED_HEADERS=false -e LAKEKEEPER__SERVE_SWAGGER_UI=false -e LAKEKEEPER__UI__ENABLE_SURVEYS=false \
      -e RUST_LOG=info graal-lakekeeper:v0.14.1 serve >/dev/null
    docker network connect "$K3DNET" lk-k3d-lakekeeper
  fi
  # Un conteneur créé mais pas démarré n'a pas d'adresse (« invalid IP », mesuré) : graal-api le joint
  # par son NOM sur le réseau k3d (DNS de Docker) ; les pods des runs, par l'IP lue après démarrage.

  # 4. graal-api de la branche, en mode `register` (étape 2 : enregistrement d'ombre, Trino en JDBC).
  api_start register

  # shellcheck disable=SC2046  # une option -e par variable, découpage voulu
  docker run --rm --network "$LKNET" --user 65532 --read-only --tmpfs /tmp $(docker inspect lk-k3d-lakekeeper --format '{{range .Config.Env}}-e {{.}} {{end}}') \
    graal-lakekeeper:v0.14.1 migrate >/dev/null 2>&1 || die "migration de Lakekeeper en échec"
  docker start lk-k3d-lakekeeper >/dev/null
  for _ in $(seq 1 30); do
    lk_sain && break; sleep 2
  done
  lk_sain || die "Lakekeeper muet (docker logs lk-k3d-lakekeeper)"
  local lkip
  lkip="$(ip_on lk-k3d-lakekeeper "$K3DNET")"
  [[ "$lkip" =~ ^[0-9.]+$ ]] || die "Lakekeeper sans adresse sur $K3DNET (docker logs lk-k3d-lakekeeper)"
  printf '%s\n' "$lkip" > "$DATA/lakekeeper-ip"
  ok "Lakekeeper http://$lkip:8181 (fournisseur OIDC : graal-api)"

  # 5. Pont OPA (politiques du chart) et Trino 483 en mode rest, certificat du Trino de k3d.
  rm -rf "$DATA/opa" && mkdir -p "$DATA/opa/amont" "$DATA/opa/graal" "$DATA/trino/catalog" "$DATA/trino-tls"
  cp -r "$REPO_ROOT/deploy/graal/files/opa-bridge/lakekeeper-v0.14.1/"{configuration.rego,lakekeeper,trino} "$DATA/opa/amont/"
  cp "$REPO_ROOT/deploy/graal/files/opa-bridge/graal/"*.rego "$DATA/opa/graal/"
  docker rm -f lk-k3d-opa lk-k3d-trino >/dev/null 2>&1 || true
  docker run -d --name lk-k3d-opa --network "$K3DNET" --user 1000:1000 --read-only -v "$DATA/opa:/policies:ro" \
    -e "LAKEKEEPER_URL=http://$lkip:8181" -e "LAKEKEEPER_TOKEN_ENDPOINT=http://$API:8080/iceberg/oidc/token" \
    -e LAKEKEEPER_CLIENT_ID=opa-bridge -e "LAKEKEEPER_CLIENT_SECRET=${LK_OPA}" -e LAKEKEEPER_SCOPE=lakekeeper \
    -e TRINO_DEV_CATALOG_NAME=iceberg -e LAKEKEEPER_DEV_WAREHOUSE=graal -e TRINO_PROD_CATALOG_NAME=__graal_absent_prod \
    -e TRINO_DEMO_CATALOG_NAME=__graal_absent_demo -e TRINO_LAKEKEEPER_CATALOG_NAME=__graal_absent_lakekeeper \
    -e TRINO_ALLOW_UNMANAGED_CATALOGS=false \
    graal-opa:1.19.1-static run --server --addr=0.0.0.0:8182 --log-format=json --log-level=info --skip-version-check --set=decision_logs.console=true \
    --authentication=token --authorization=basic /policies >/dev/null
  # Les adresses que le run du critère 6 essaie (et doit manquer) : OPA, le HTTP d'OpenFGA.
  sleep 1
  ip_on lk-k3d-opa "$K3DNET" > "$DATA/opa-ip"
  ip_on lk-k3d-openfga "$K3DNET" > "$DATA/openfga-ip"
  k -n graal get secret graal-trino-tls -o jsonpath='{.data.tls\.key}' | base64 -d > "$DATA/trino-tls/keystore.pem"
  k -n graal get secret graal-trino-tls -o jsonpath='{.data.tls\.crt}' | base64 -d >> "$DATA/trino-tls/keystore.pem"
  env_get TRINO_JWT_KEY > "$DATA/trino-tls/jwt.key"   # le texte base64 tel quel, comme le Secret monté par le chart
  chmod 644 "$DATA/trino-tls/"*
  cat > "$DATA/trino/config.properties" <<'EOF'
coordinator=true
node-scheduler.include-coordinator=true
http-server.http.port=8080
discovery.uri=http://localhost:8080
http-server.https.enabled=true
http-server.https.port=8443
http-server.https.keystore.path=/etc/trino-tls/keystore.pem
query.max-memory=512MB
query.max-memory-per-node=512MB
internal-communication.shared-secret=${ENV:TRINO_SHARED_SECRET}
http-server.authentication.type=JWT
http-server.authentication.jwt.key-file=/etc/trino-tls/jwt.key
http-server.authentication.jwt.required-issuer=graal-api
http-server.authentication.jwt.required-audience=trino
http-server.authentication.allow-insecure-over-http=false
web-ui.enabled=false
EOF
  cp "$HERE/sonde/trino/node.properties" "$HERE/sonde/trino/jvm.config" "$HERE/sonde/trino/log.properties" "$DATA/trino/"
  # Comme le chart : OPA sur 8182 (aucun port ouvert aux runs), API restreinte aux deux décisions (authz.rego).
  sed "s|10.231.77.50:8181|lk-k3d-opa:8182|" "$HERE/sonde/trino/access-control.properties" > "$DATA/trino/access-control.properties"
  sed -e "s|http://10.231.77.40:8181|http://$lkip:8181|" -e "s|http://10.231.77.20:18555|http://$API:8080|" \
      -e "s|http://10.231.77.10:7480|http://$rgw:7480|" "$HERE/sonde/trino/catalog/iceberg.properties" > "$DATA/trino/catalog/iceberg.properties"
  docker run -d --name lk-k3d-trino --network "$K3DNET" --network-alias graal-trino --memory 2g --user 1000:1000 \
    -e "TRINO_CATALOG_CREDENTIAL=trino-catalog:${LK_TRINO}" -e "TRINO_SHARED_SECRET=$(openssl rand -hex 24)" \
    -v "$DATA/trino:/etc/trino:ro" -v "$DATA/trino-tls:/etc/trino-tls:ro" --tmpfs /tmp:exec trinodb/trino:483 >/dev/null
  for _ in $(seq 1 60); do docker exec lk-k3d-trino curl -s http://localhost:8080/v1/info 2>/dev/null | grep -q '"starting":false' && break; sleep 3; done
  ok "OPA et Trino 483 (rest, OAuth2 trino-catalog, identifiants vendus, OPA) prêts — graal-trino:8443"
  ok "critères : uv run --project dev/seed python dev/k3d/lakekeeper/poc-k3d.py --api http://localhost:$PORT"
}

case "${1:-}" in
  up) up ;;
  down) down ;;
  api) secrets; api_start "${2:?mode : register|rest|reverse}" ;;
  *) die "usage : $0 up|down|api register|rest|reverse" ;;
esac
