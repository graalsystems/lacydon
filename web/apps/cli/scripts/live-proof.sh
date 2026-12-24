#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# live-proof.sh — REAL proof of the graal CLI (lot KG2d, ADR 0114), on Docker only:
#
#   pnpm -C web/apps/cli build && bash web/apps/cli/scripts/live-proof.sh [kdc-image]
#   (default: graal-rt-test/kdc:1.21.3, built by runtime-images/kdc — see its README)
#
# Three containers on a throwaway network:
#   kdc  the REAL image of the managed KDC, PKINIT active (GRAAL_KDC_PKINIT=1), principals carole:1:sso and a service;
#   kc   a REAL Keycloak 26.7.4 (the image of CliClientDeviceFlowLiveTest), graal-cli client set up like CliClient;
#   ws   a Debian bookworm "workstation", Node 24, MIT krb5 1.20 + krb5-pkinit, non-root user, which runs:
#        the fake graal-api (test/support/fake-api.ts: me/* routes signed like graal-api, token verified by the
#        userinfo of the REAL Keycloak and required to have azp=graal-cli), then graal login (real device flow, approved by
#        scripts/live-keycloak.ts like a browser, consent included), graal kinit (TGT), kvno of a service,
#        graal kdestroy, graal logout (revocation verified at Keycloak).
# Then a workstation WITHOUT krb5-pkinit: graal kinit refuses with code 6 and a message that names the package.
#
# Passwords and root key: drawn at random here, written only in the temporary directory (files
# 0600), deleted at the end. Host dependencies: docker, openssl. Network: apt (deb.debian.org) for the workstation image.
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
[ -x "$HERE/dist/graal.mjs" ] || { echo "dist/graal.mjs missing: pnpm -C web/apps/cli build" >&2; exit 1; }

workstation() { # $1 = tag, $2 = packages
  docker build -q -t "graal-cli-workstation:$1" - >/dev/null <<EOF
FROM node:24-bookworm-slim
RUN apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends $2 \
 && rm -rf /var/lib/apt/lists/*
EOF
}
workstation pkinit "krb5-user krb5-pkinit"
workstation nopkinit "krb5-user"
echo "✔ workstations built (bookworm, Node 24, MIT krb5; with and without krb5-pkinit)"

docker network create "$NET" >/dev/null
openssl rand -hex 32 > "$W/root"
openssl rand -hex 16 > "$W/kc-admin"
openssl rand -hex 16 > "$W/kc-user"
# Read by the KDC (uid 10001) and the workstation (uid 1000) through a read-only mount.
chmod 644 "$W/root" "$W/kc-admin" "$W/kc-user"
docker run -d --name "$NET-kdc" --network "$NET" --network-alias kdc "${PSA[@]}" --tmpfs /var/lib/graal-kdc:rw,mode=1777 \
  -v "$W/root:/etc/graal-kdc/root:ro" -e GRAAL_KDC_REALM=ACME.GRAAL.TEST -e GRAAL_KDC_PKINIT=1 \
  -e GRAAL_KDC_PRINCIPALS="carole:1:sso svc/app.acme.test:1" "$KDC_IMAGE" >/dev/null
for _ in $(seq 40); do docker logs "$NET-kdc" 2>&1 | grep -q 'commencing operation' && break; sleep 0.5; done
docker logs "$NET-kdc" 2>&1 | grep -q 'PKINIT active' || { docker logs "$NET-kdc" >&2; echo "FAILED: KDC" >&2; exit 1; }
docker exec "$NET-kdc" cat /var/lib/graal-kdc/pkinit/ca.crt > "$W/ca.pem"
chmod 644 "$W/ca.pem"
echo "✔ managed KDC (real image $KDC_IMAGE), PKINIT active, authority read"

( umask 077; printf 'KC_BOOTSTRAP_ADMIN_USERNAME=admin\nKC_BOOTSTRAP_ADMIN_%s=%s\n' PASSWORD "$(cat "$W/kc-admin")" > "$W/kc.env" )
docker run -d --name "$NET-kc" --network "$NET" --network-alias kc --env-file "$W/kc.env" -e KC_HEALTH_ENABLED=true \
  "$KC_IMAGE" start-dev >/dev/null
echo "✔ Keycloak ($KC_IMAGE) started"

docker run --rm --name "$NET-ws" --network "$NET" --user 1000:1000 -e HOME=/home/node \
  -e KC_DEBUG="${KC_DEBUG:-}" -e KC_ADMIN_SECRET_FILE=/proof/kc-admin -e KC_USER_SECRET_FILE=/proof/kc-user \
  -v "$HERE:/cli:ro" -v "$W/root:/proof/root:ro" -v "$W/ca.pem:/proof/ca.pem:ro" \
  -v "$W/kc-admin:/proof/kc-admin:ro" -v "$W/kc-user:/proof/kc-user:ro" \
  graal-cli-workstation:pkinit bash /cli/scripts/live-workstation.sh

set +e
out="$(docker run --rm --network "$NET" --user 1000:1000 -e HOME=/home/node -v "$HERE:/cli:ro" \
  graal-cli-workstation:nopkinit node /cli/dist/graal.mjs kinit 2>&1)"
code=$?
set -e
echo "$out" | sed 's/^/    /'
if [ "$code" = 6 ] && echo "$out" | grep -q 'krb5-pkinit'; then
  echo "✔ workstation without krb5-pkinit: graal kinit refuses (code 6) and names the package"
else
  echo "FAILED: workstation without PKINIT, code $code" >&2
  exit 1
fi
echo "CLI proof: green"
