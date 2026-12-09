#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke polaris-admin-tool — l'image dérivée ne porte plus ni ca-certificates vulnérable ni racine eMudhra
# (magasin système, bundles PEM, cacerts du JRE), garde l'identité de l'amont, et fait ce que l'initContainer
# `bootstrap` de deploy/graal lui demande, sous la même forme : contre un PostgreSQL jetable, schéma et
# principal root du realm POLARIS par fichier (`-f`), DEUX passes (idempotence), identité PAR DÉFAUT (pas de
# --user), rootfs en lecture seule avec /tmp en tmpfs (l'emptyDir du chart), sans capacité ni escalade.
#
# Usage : runtime-images/polaris-admin-tool/smoke.sh <image>
# Aucun secret : le mot de passe de la base et le secret de root sont tirés au hasard à chaque passe et jetés.
set -euo pipefail
IMAGE=${1:?image}
CA_ATTENDU=2026.2.92_v9.0.319-90.3.el9_8
MOTIF='emsign|emudhra|aaa certificate services'
ID="smoke-polaris-admin-$$"
NET="$ID"; PG="$ID-pg"
nettoyer() { docker rm -f "$PG" >/dev/null 2>&1 || true; docker network rm "$NET" >/dev/null 2>&1 || true; }
trap nettoyer EXIT

echo "• identité par défaut et paquet"
[ "$(docker run --rm --entrypoint id "$IMAGE" -u)" = 10000 ] || { echo "✘ uid par défaut ≠ 10000"; exit 1; }
[ "$(docker run --rm --entrypoint id "$IMAGE" -g)" = 10001 ] || { echo "✘ gid par défaut ≠ 10001"; exit 1; }
ep=$(docker image inspect "$IMAGE" --format '{{json .Config.Entrypoint}}')
[ "$ep" = '["/opt/jboss/container/java/run/run-java.sh"]' ] || { echo "✘ entrypoint $ep"; exit 1; }
ca=$(docker run --rm --entrypoint rpm "$IMAGE" -q --qf '%{VERSION}-%{RELEASE}' ca-certificates)
[ "$ca" = "$CA_ATTENDU" ] || { echo "✘ ca-certificates $ca, attendu $CA_ATTENDU"; exit 1; }
echo "  uid:gid 10000:10001, entrypoint $ep, ca-certificates $ca"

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

echo "• amorce, forme de l'initContainer du chart"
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
# Le script de l'initContainer `bootstrap` (deploy/graal/templates/polaris.yaml), realm POLARIS.
AMORCE='set -eu; umask 077; f=/tmp/root-credentials.yaml; s="$(head -c 16 /dev/urandom | od -An -tx1 | tr -d " \n")";
printf "%s:\n  client-id: root\n  client-secret: \"%s\"\n" POLARIS "${s}" > "${f}"; unset s; rc=0;
/opt/jboss/container/java/run/run-java.sh bootstrap -f "${f}" || rc=$?; rm -f "${f}"; exit "${rc}"'
for passe in 1 2; do
  sortie=$(docker run --rm --network "$NET" "${DURCI[@]}" "${ENV[@]}" \
    --entrypoint /usr/bin/bash "$IMAGE" -c "$AMORCE" 2>&1) || { echo "$sortie" | tail -20; echo "✘ amorce $passe"; exit 1; }
  ligne=$(echo "$sortie" | grep -aiE 'bootstrap|realm' | tail -1 | cut -c1-160)
  echo "  amorce $passe : $ligne"
  case "$passe" in
    1) echo "$sortie" | grep -aqi 'Bootstrap completed successfully' || { echo "✘ première passe sans « Bootstrap completed successfully »"; exit 1; } ;;
    2) echo "$sortie" | grep -aqiE 'already bootstrapped' || { echo "✘ seconde passe : l'amorce n'est pas idempotente"; exit 1; } ;;
  esac
done
t=$(docker exec "$PG" psql -U polaris -d polaris -Atc "select count(*) from information_schema.tables where table_schema not in ('pg_catalog','information_schema')")
echo "  tables créées par l'outil : $t"
[ "$t" -gt 0 ] || { echo "✘ aucun schéma créé"; exit 1; }
echo "SMOKE polaris-admin-tool OK"
