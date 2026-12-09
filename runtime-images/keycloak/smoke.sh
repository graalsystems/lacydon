#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke keycloak — l'image dérivée ne porte plus ni ca-certificates vulnérable ni racine eMudhra (cacerts du
# JRE, bundles PEM, répertoire haché d'OpenSSL), garde l'identité de l'amont, et démarre COMME LE CHART LA
# LANCE : PostgreSQL jetable, `kc.sh start` avec les arguments et les variables de deploy/keycloak (cache
# jdbc-ping, santé et métriques), realm `admin` rendu par `helm template` et importé, thème `graal` monté ;
# identité PAR DÉFAUT (pas de --user), sans capacité, sans escalade. Le chart ne pose pas
# readOnlyRootFilesystem (et `kc.sh start` sans --optimized écrit sous /opt/keycloak au démarrage) : le
# rootfs reste inscriptible, comme dans le pod.
#
# Usage : runtime-images/keycloak/smoke.sh <image> [<image outil>]
#   Image outil (rpm et curl, absents de l'image Keycloak) : par défaut l'amont apache/polaris:1.8.0 au digest
#   d'index épinglé dans runtime-images/polaris/Dockerfile — celle que le Dockerfile prend comme étage de build en local.
# Exige helm (rendu du realm) et Docker. Aucun secret : tous les mots de passe sont tirés au hasard et jetés.
set -euo pipefail
IMAGE=${1:?image}
OUTIL=${2:-apache/polaris@sha256:347615e736cab2c9be0d8c464552ac930be4755302bb0aeb745216bbae99ba5b}
CA_ATTENDU=2026.2.92_v9.0.319-90.3.el9_8
MOTIF='emsign|emudhra|aaa certificate services'
RACINE="$(cd "$(dirname "$0")/../.." && pwd)"
ID="smoke-keycloak-$$"
NET="$ID"; PG="$ID-pg"; SRV="$ID-srv"
TMP="$(mktemp -d)"
nettoyer() { docker rm -f "$SRV" "$PG" >/dev/null 2>&1 || true; docker network rm "$NET" >/dev/null 2>&1 || true; rm -rf "$TMP"; }
trap nettoyer EXIT
alea() { head -c 18 /dev/urandom | od -An -tx1 | tr -d ' \n'; }

echo "• identité par défaut"
[ "$(docker run --rm --entrypoint id "$IMAGE" -u)" = 1000 ] || { echo "✘ uid par défaut ≠ 1000"; exit 1; }
[ "$(docker run --rm --entrypoint id "$IMAGE" -g)" = 0 ] || { echo "✘ gid par défaut ≠ 0"; exit 1; }
ep=$(docker image inspect "$IMAGE" --format '{{json .Config.Entrypoint}}')
[ "$ep" = '["/opt/keycloak/bin/kc.sh"]' ] || { echo "✘ entrypoint $ep"; exit 1; }
echo "  uid:gid 1000:0, entrypoint $ep"

echo "• paquet (base rpm de l'image, lue par l'outil : l'image n'a pas rpm)"
c=$(docker create "$IMAGE")
docker cp -q "$c:/var/lib/rpm" "$TMP/rpm"; docker rm "$c" >/dev/null
chmod -R a+rX "$TMP/rpm"
ca=$(docker run --rm -v "$TMP/rpm:/rpmdb:ro" --entrypoint rpm "$OUTIL" --dbpath /rpmdb -q --qf '%{VERSION}-%{RELEASE}' ca-certificates)
[ "$ca" = "$CA_ATTENDU" ] || { echo "✘ ca-certificates $ca, attendu $CA_ATTENDU"; exit 1; }
echo "  ca-certificates $ca"

echo "• racines eMudhra / emSign"
docker run --rm --entrypoint bash -e MOTIF="$MOTIF" "$IMAGE" -c '
  set -eu
  E=/etc/pki/ca-trust/extracted
  j=$(keytool -list -v -cacerts -storepass changeit 2>/dev/null | grep -ciE "emudhra|emsign|AAA Certificate Services" || true)
  n=$(keytool -list -cacerts -storepass changeit 2>/dev/null | grep -c trustedCertEntry)
  p=$(cat $E/pem/{tls,email,objsign}-ca-bundle.pem | grep -ciE "^# .*(${MOTIF})" || true)
  h=$(ls $E/pem/directory-hash | grep -ciE "emsign|emudhra|aaa_certificate_services" || true)
  b=$(ls /etc/pki/ca-trust/source/blocklist | grep -c "^graal-emudhra-.*\.der$" || true)
  c=$(readlink -f /usr/lib/jvm/jre/lib/security/cacerts 2>/dev/null || readlink -f "$(dirname "$(readlink -f "$(command -v java)")")/../lib/security/cacerts")
  echo "  cacerts JRE : $j (sur $n entrées, $c) ; bundles PEM : $p ; répertoire haché : $h ; en liste de blocage : $b"
  [ "$j" = 0 ] && [ "$p" = 0 ] && [ "$h" = 0 ] && [ "$b" -gt 0 ] && [ "$c" = $E/java/cacerts ]
' || { echo "✘ racine eMudhra restante (ou liste de blocage vide, ou magasin du JRE déplacé)"; exit 1; }

echo "• realm admin rendu par le chart"
command -v helm >/dev/null || { echo "✘ helm requis"; exit 1; }
helm template graal-keycloak "$RACINE/deploy/keycloak" --namespace graal \
  --set-string urls.console=https://console.smoke.invalid --set-string urls.identity=https://identity.smoke.invalid \
  --set-string global.graal.identityUrl=https://identity.smoke.invalid --show-only templates/realm-configmap.yaml \
  | python3 -c '
import sys, yaml
d = yaml.safe_load(sys.stdin)
open(sys.argv[1], "w").write(d["data"]["realm-export.admin.json"])' "$TMP/realm-export.admin.json"
mkdir -p "$TMP/import"; mv "$TMP/realm-export.admin.json" "$TMP/import/"; chmod -R a+rX "$TMP/import"
python3 -c 'import json,sys; r=json.load(open(sys.argv[1])); print("  realm", r["realm"], "—", len(r.get("clients",[])), "clients")' "$TMP/import/realm-export.admin.json"

echo "• démarrage, forme du chart"
docker network create "$NET" >/dev/null
MDP_PG="$(alea)"
docker run -d --name "$PG" --network "$NET" -e POSTGRES_USER=keycloak -e POSTGRES_DB=keycloak \
  -e POSTGRES_PASSWORD="$MDP_PG" postgres:17-alpine >/dev/null
for _ in $(seq 1 30); do docker exec "$PG" pg_isready -U keycloak -d keycloak >/dev/null 2>&1 && break; sleep 1; done
sleep 2
# Variables : celles du StatefulSet rendu (sous-chart keycloakx + extraEnv de deploy/keycloak), valeurs jetables ;
# `--hostname=$(KC_HOSTNAME)` du chart est développé par le kubelet : ici on passe la valeur elle-même.
docker run -d --name "$SRV" --network "$NET" --cap-drop=ALL --security-opt=no-new-privileges \
  -e KC_HTTP_RELATIVE_PATH=/ -e KC_CACHE=ispn -e KC_CACHE_STACK=jdbc-ping -e KC_PROXY_HEADERS=xforwarded \
  -e KC_HTTP_ENABLED=true -e KC_METRICS_ENABLED=true -e KC_HEALTH_ENABLED=true \
  -e KC_HOSTNAME=https://identity.smoke.invalid -e KC_DB=postgres \
  -e "KC_DB_URL=jdbc:postgresql://$PG:5432/keycloak" -e KC_DB_USERNAME=keycloak -e "KC_DB_PASSWORD=$MDP_PG" \
  -e KC_BOOTSTRAP_ADMIN_USERNAME=smoke-admin -e "KC_BOOTSTRAP_ADMIN_PASSWORD=$(alea)" \
  -e "PLATFORM_ADMIN_PASSWORD=$(alea)" -e "GRAAL_SEED_CLIENT_SECRET=$(alea)" \
  -e "GRAAL_INTERNAL_CLIENT_SECRET=$(alea)" -e "KEYCLOAK_FEDERATED_CLIENT_SECRET=$(alea)" \
  -v "$TMP/import:/opt/keycloak/data/import:ro" \
  -v "$RACINE/web/tools/keycloak-theme/graal/login:/opt/keycloak/themes/graal/login:ro" \
  "$IMAGE" start --hostname=https://identity.smoke.invalid --proxy-headers=xforwarded --http-enabled=true --import-realm >/dev/null
# Les requêtes publiques arrivent comme par l'ingress, qui termine TLS : `Host` et `X-Forwarded-*` de l'hôte
# public (KC_HOSTNAME). Sans eux, le realm `admin` (`sslRequired: all`) répond 403 « HTTPS required ».
INGRESS=(-H 'Host: identity.smoke.invalid' -H 'X-Forwarded-Host: identity.smoke.invalid' -H 'X-Forwarded-Proto: https' -H 'X-Forwarded-Port: 443')
sonde() { docker run --rm --network "$NET" --entrypoint curl "$OUTIL" -s -o /dev/null -w '%{http_code}' "$@" || true; }
ok=""
for _ in $(seq 1 90); do
  [ "$(sonde "http://$SRV:9000/health/ready")" = 200 ] && { ok=1; break; }
  docker inspect -f '{{.State.Running}}' "$SRV" 2>/dev/null | grep -q true || break
  sleep 2
done
[ -n "$ok" ] || { docker logs "$SRV" 2>&1 | tail -40; echo "✘ /health/ready (port de gestion 9000) jamais à 200"; exit 1; }
for chemin in health health/started health/ready health/live; do
  c=$(sonde "http://$SRV:9000/$chemin"); echo "  :9000/$chemin : $c"; [ "$c" = 200 ] || exit 1
done
c=$(sonde "${INGRESS[@]}" "http://$SRV:8080/realms/admin/.well-known/openid-configuration"); echo "  découverte OIDC du realm admin : $c"
[ "$c" = 200 ] || { docker logs "$SRV" 2>&1 | tail -40; echo "✘ realm admin non importé"; exit 1; }
LOGIN="http://$SRV:8080/realms/admin/protocol/openid-connect/auth?client_id=graal-ui&response_type=code&scope=openid"
LOGIN="$LOGIN&redirect_uri=https%3A%2F%2Fconsole.smoke.invalid%2Fcallback&code_challenge=$(alea)$(alea)&code_challenge_method=S256"
c=$(sonde "${INGRESS[@]}" "$LOGIN"); echo "  page de login (graal-ui, PKCE) : $c"
[ "$c" = 200 ] || { docker logs "$SRV" 2>&1 | tail -40; echo "✘ page de login"; exit 1; }
docker run --rm --network "$NET" --entrypoint curl "$OUTIL" -s "${INGRESS[@]}" "$LOGIN" | grep -q 'graal.css' \
  || { echo "✘ la page de login ne sert pas le thème graal"; exit 1; }
echo "  thème graal servi (graal.css)"
[ "$(docker exec "$SRV" id -u)" = 1000 ] || { echo "✘ le serveur ne tourne pas en 1000"; exit 1; }
v=$(docker logs "$SRV" 2>&1 | grep -aoE 'Keycloak [0-9][0-9.]+' | head -1 || true)
echo "  serveur : ${v:-version non lue}, uid 1000, sans capacité"
echo "SMOKE keycloak OK"
