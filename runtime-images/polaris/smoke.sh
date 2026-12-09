#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke polaris — l'image dérivée ne porte plus ni ca-certificates vulnérable ni racine eMudhra (magasin
# système, bundles PEM, cacerts du JRE), garde l'identité de l'amont, et démarre COMME LE CHART LA LANCE :
# PostgreSQL, amorce du realm par l'outil d'administration (deux passes : idempotence), puis le serveur
# en authentification externe, non root, rootfs en lecture seule, sans capacité ; santé Quarkus sur le
# port de gestion (8182) et API du catalogue sur 8181 (401 sans jeton).
#
# Usage : runtime-images/polaris/smoke.sh <image> [<image de l'outil d'administration>]
#   Outil par défaut : l'amont apache/polaris-admin-tool:1.8.0 au digest d'index de
#   runtime-images/polaris-admin-tool/Dockerfile (le chart tire sa copie graal/polaris-admin-tool:1.8.0).
# Aucun secret : le mot de passe de la base est tiré au hasard à chaque passe et jeté.
set -euo pipefail
IMAGE=${1:?image}
ADMIN=${2:-apache/polaris-admin-tool@sha256:34dde19bb321aef5925a14ba90b69e26e982a5dcbda76a9d0cfc1aac1534ba4e}
CA_ATTENDU=2026.2.92_v9.0.319-90.3.el9_8
MOTIF='emsign|emudhra|aaa certificate services'
ID="smoke-polaris-$$"
NET="$ID"
PG="$ID-pg"; SRV="$ID-srv"
nettoyer() { docker rm -f "$SRV" "$PG" >/dev/null 2>&1 || true; docker network rm "$NET" >/dev/null 2>&1 || true; }
trap nettoyer EXIT

echo "• identité par défaut et paquet"
[ "$(docker run --rm --entrypoint id "$IMAGE" -u)" = 10000 ] || { echo "✘ uid par défaut ≠ 10000"; exit 1; }
[ "$(docker run --rm --entrypoint id "$IMAGE" -g)" = 10001 ] || { echo "✘ gid par défaut ≠ 10001"; exit 1; }
ca=$(docker run --rm --entrypoint rpm "$IMAGE" -q --qf '%{VERSION}-%{RELEASE}' ca-certificates)
[ "$ca" = "$CA_ATTENDU" ] || { echo "✘ ca-certificates $ca, attendu $CA_ATTENDU"; exit 1; }
echo "  uid:gid 10000:10001, ca-certificates $ca"

echo "• racines eMudhra / emSign"
docker run --rm --entrypoint bash -e MOTIF="$MOTIF" "$IMAGE" -c '
  set -eu
  a=$(trust list --filter=ca-anchors | grep -ciE "label: .*(${MOTIF})" || true)
  p=$(cat /etc/pki/ca-trust/extracted/pem/{tls,email,objsign}-ca-bundle.pem | grep -ciE "^# .*(${MOTIF})" || true)
  j=$(keytool -list -v -cacerts -storepass changeit 2>/dev/null | grep -ciE "emudhra|emsign|AAA Certificate Services" || true)
  n=$(keytool -list -cacerts -storepass changeit 2>/dev/null | grep -c trustedCertEntry)
  b=$(trust list --filter=blocklist | grep -ciE "label: .*(${MOTIF})" || true)
  echo "  ancres système : $a ; bundles PEM : $p ; cacerts JRE : $j (sur $n entrées) ; en liste de blocage : $b"
  [ "$a" = 0 ] && [ "$p" = 0 ] && [ "$j" = 0 ] && [ "$b" -gt 0 ]
' || { echo "✘ racine eMudhra restante (ou liste de blocage vide)"; exit 1; }

echo "• démarrage, forme du chart"
docker network create "$NET" >/dev/null
MDP="$(head -c 16 /dev/urandom | od -An -tx1 | tr -d ' \n')"
docker run -d --name "$PG" --network "$NET" -e POSTGRES_USER=polaris -e POSTGRES_DB=polaris \
  -e POSTGRES_PASSWORD="$MDP" postgres:17-alpine >/dev/null
for _ in $(seq 1 30); do docker exec "$PG" pg_isready -U polaris -d polaris >/dev/null 2>&1 && break; sleep 1; done
sleep 2
ENV=(-e POLARIS_PERSISTENCE_TYPE=relational-jdbc
     -e "QUARKUS_DATASOURCE_JDBC_URL=jdbc:postgresql://$PG:5432/polaris?sslmode=disable&currentSchema=public"
     -e QUARKUS_DATASOURCE_USERNAME=polaris -e "QUARKUS_DATASOURCE_PASSWORD=$MDP" -e JAVA_MAX_MEM_RATIO=60)
DURCI=(--read-only --tmpfs /tmp --cap-drop=ALL --security-opt=no-new-privileges)
# L'amorce, telle que l'initContainer `bootstrap` du chart la lance (secret de root tiré dans un fichier, jeté).
AMORCE='set -eu; umask 077; f=/tmp/root.yaml; s="$(head -c 16 /dev/urandom | od -An -tx1 | tr -d " \n")";
printf "POLARIS:\n  client-id: root\n  client-secret: \"%s\"\n" "$s" > "$f"; unset s; rc=0;
/opt/jboss/container/java/run/run-java.sh bootstrap -f "$f" || rc=$?; rm -f "$f"; exit "$rc"'
for passe in 1 2; do
  sortie=$(docker run --rm --network "$NET" --user 10000:10001 "${DURCI[@]}" "${ENV[@]}" \
    --entrypoint /usr/bin/bash "$ADMIN" -c "$AMORCE" 2>&1) || { echo "$sortie" | tail -20; echo "✘ amorce $passe"; exit 1; }
  echo "  amorce $passe : $(echo "$sortie" | grep -aiE 'bootstrap|realm' | tail -1 | cut -c1-160)"
done
# Le serveur : l'image SANS --user (identité par défaut), environnement du chart. L'émetteur OIDC est
# injoignable ici : la santé et le refus sans jeton n'en dépendent pas.
docker run -d --name "$SRV" --network "$NET" "${DURCI[@]}" "${ENV[@]}" \
  -e QUARKUS_HTTP_PORT=8181 -e QUARKUS_MANAGEMENT_PORT=8182 -e POLARIS_REALM_CONTEXT_REALMS=POLARIS \
  -e QUARKUS_LOG_FILE_ENABLED=false -e AWS_REGION=us-east-1 \
  -e POLARIS_AUTHENTICATION_TYPE=external -e QUARKUS_OIDC_TENANT_ENABLED=true \
  -e QUARKUS_OIDC_AUTH_SERVER_URL=http://emetteur.invalid/realms/graal -e QUARKUS_OIDC_CLIENT_ID=polaris \
  -e QUARKUS_OIDC_APPLICATION_TYPE=service -e QUARKUS_OIDC_TOKEN_AUDIENCE=polaris \
  -e QUARKUS_OIDC_ROLES_ROLE_CLAIM_PATH=roles -e POLARIS_OIDC_PRINCIPAL_MAPPER_NAME_CLAIM_PATH=sub \
  "$IMAGE" >/dev/null
# Une sonde HTTP depuis le réseau du serveur, avec l'image elle-même (curl y est).
sonde() { docker run --rm --network "$NET" --entrypoint curl "$IMAGE" -s -o /dev/null -w '%{http_code}' "$1" || true; }
ok=""
for _ in $(seq 1 60); do
  [ "$(sonde "http://$SRV:8182/q/health/ready")" = 200 ] && { ok=1; break; }
  sleep 2
done
[ -n "$ok" ] || { docker logs "$SRV" 2>&1 | tail -40; echo "✘ /q/health/ready jamais à 200"; exit 1; }
for chemin in started ready live; do
  c=$(sonde "http://$SRV:8182/q/health/$chemin"); echo "  /q/health/$chemin : $c"; [ "$c" = 200 ] || exit 1
done
c=$(sonde "http://$SRV:8181/api/catalog/v1/config?warehouse=graal"); echo "  /api/catalog/v1/config sans jeton : $c"
[ "$c" = 401 ] || { docker logs "$SRV" 2>&1 | tail -40; echo "✘ attendu 401"; exit 1; }
c=$(sonde "http://$SRV:8181/q/health"); echo "  /q/health sur 8181 : $c (non publié)"
[ "$c" = 404 ] || { echo "✘ la santé ne doit pas répondre sur 8181"; exit 1; }
[ "$(docker exec "$SRV" id -u)" = 10000 ] || { echo "✘ le serveur ne tourne pas en 10000"; exit 1; }
v=$(docker logs "$SRV" 2>&1 | grep -aoE 'polaris-server [0-9][^ ]*' | head -1 || true)
echo "  serveur : ${v:-version non lue}, uid 10000, rootfs en lecture seule"
echo "SMOKE polaris OK"
