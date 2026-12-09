#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# live-proof.sh — preuve RÉELLE de la CLI graal (lot KG2d, ADR 0114), sur Docker seul :
#
#   pnpm -C web/apps/cli build && bash web/apps/cli/scripts/live-proof.sh [image-kdc]
#   (défaut : graal-rt-test/kdc:1.21.3, construite par runtime-images/kdc — voir son README)
#
# Trois conteneurs sur un réseau jetable :
#   kdc  la VRAIE image du KDC géré, PKINIT actif (GRAAL_KDC_PKINIT=1), principaux carole:1:sso et un service ;
#   kc   un VRAI Keycloak 26.7.4 (l'image de CliClientDeviceFlowLiveTest), client graal-cli posé comme CliClient ;
#   ws   un « poste » Debian bookworm, Node 24, MIT krb5 1.20 + krb5-pkinit, utilisateur non-root, qui lance :
#        le faux graal-api (test/support/fake-api.ts : routes me/* signées comme graal-api, jeton vérifié par le
#        userinfo du VRAI Keycloak et exigé de azp=graal-cli), puis graal login (device flow réel, approuvé par
#        scripts/live-keycloak.ts comme un navigateur, consentement compris), graal kinit (TGT), kvno d'un service,
#        graal kdestroy, graal logout (révocation vérifiée chez Keycloak).
# Puis un poste SANS krb5-pkinit : graal kinit refuse en code 6 avec un message qui nomme le paquet.
#
# Mots de passe et clé racine : tirés au hasard ici, écrits seulement dans le répertoire temporaire (fichiers
# 0600), effacé à la fin. Dépendances hôte : docker, openssl. Réseau : apt (deb.debian.org) pour l'image du poste.
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
KDC_IMAGE="${1:-graal-rt-test/kdc:1.21.3}"
KC_IMAGE="${GRAAL_KC_IMAGE:-quay.io/keycloak/keycloak:26.7.4}"
NET="graal-cli-proof-$$"
W="$(mktemp -d)"
PSA=(--read-only --cap-drop=ALL --security-opt=no-new-privileges)
cleanup() {
  docker rm -f "$NET-kdc" "$NET-kc" "$NET-ws" >/dev/null 2>&1 || true
  docker network rm "$NET" >/dev/null 2>&1 || true
  rm -rf "$W"
}
trap cleanup EXIT
[ -x "$HERE/dist/graal.mjs" ] || { echo "dist/graal.mjs absent : pnpm -C web/apps/cli build" >&2; exit 1; }

poste() { # $1 = étiquette, $2 = paquets
  docker build -q -t "graal-cli-poste:$1" - >/dev/null <<EOF
FROM node:24-bookworm-slim
RUN apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends $2 \
 && rm -rf /var/lib/apt/lists/*
EOF
}
poste pkinit "krb5-user krb5-pkinit"
poste nopkinit "krb5-user"
echo "✔ postes construits (bookworm, Node 24, MIT krb5 ; avec et sans krb5-pkinit)"

docker network create "$NET" >/dev/null
openssl rand -hex 32 > "$W/root"
openssl rand -hex 16 > "$W/kc-admin"
openssl rand -hex 16 > "$W/kc-user"
# Lus par le KDC (uid 10001) et le poste (uid 1000) à travers un montage en lecture seule.
chmod 644 "$W/root" "$W/kc-admin" "$W/kc-user"
docker run -d --name "$NET-kdc" --network "$NET" --network-alias kdc "${PSA[@]}" --tmpfs /var/lib/graal-kdc:rw,mode=1777 \
  -v "$W/root:/etc/graal-kdc/root:ro" -e GRAAL_KDC_REALM=ACME.GRAAL.TEST -e GRAAL_KDC_PKINIT=1 \
  -e GRAAL_KDC_PRINCIPALS="carole:1:sso svc/app.acme.test:1" "$KDC_IMAGE" >/dev/null
for _ in $(seq 40); do docker logs "$NET-kdc" 2>&1 | grep -q 'commencing operation' && break; sleep 0.5; done
docker logs "$NET-kdc" 2>&1 | grep -q 'PKINIT actif' || { docker logs "$NET-kdc" >&2; echo "ÉCHEC : KDC" >&2; exit 1; }
docker exec "$NET-kdc" cat /var/lib/graal-kdc/pkinit/ca.crt > "$W/ca.pem"
chmod 644 "$W/ca.pem"
echo "✔ KDC géré (vraie image $KDC_IMAGE), PKINIT actif, autorité lue"

( umask 077; printf 'KC_BOOTSTRAP_ADMIN_USERNAME=admin\nKC_BOOTSTRAP_ADMIN_%s=%s\n' PASSWORD "$(cat "$W/kc-admin")" > "$W/kc.env" )
docker run -d --name "$NET-kc" --network "$NET" --network-alias kc --env-file "$W/kc.env" -e KC_HEALTH_ENABLED=true \
  "$KC_IMAGE" start-dev >/dev/null
echo "✔ Keycloak ($KC_IMAGE) démarré"

docker run --rm --name "$NET-ws" --network "$NET" --user 1000:1000 -e HOME=/home/node \
  -e KC_DEBUG="${KC_DEBUG:-}" -e KC_ADMIN_SECRET_FILE=/proof/kc-admin -e KC_USER_SECRET_FILE=/proof/kc-user \
  -v "$HERE:/cli:ro" -v "$W/root:/proof/root:ro" -v "$W/ca.pem:/proof/ca.pem:ro" \
  -v "$W/kc-admin:/proof/kc-admin:ro" -v "$W/kc-user:/proof/kc-user:ro" \
  graal-cli-poste:pkinit bash /cli/scripts/live-workstation.sh

set +e
out="$(docker run --rm --network "$NET" --user 1000:1000 -e HOME=/home/node -v "$HERE:/cli:ro" \
  graal-cli-poste:nopkinit node /cli/dist/graal.mjs kinit 2>&1)"
code=$?
set -e
echo "$out" | sed 's/^/    /'
if [ "$code" = 6 ] && echo "$out" | grep -q 'krb5-pkinit'; then
  echo "✔ poste sans krb5-pkinit : graal kinit refuse (code 6) et nomme le paquet"
else
  echo "ÉCHEC : poste sans PKINIT, code $code" >&2
  exit 1
fi
echo "preuve CLI : vert"
