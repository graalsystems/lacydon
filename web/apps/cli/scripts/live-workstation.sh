#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# live-workstation.sh — la partie « poste » de live-proof.sh, exécutée DANS le conteneur ws (utilisateur 1000).
set -euo pipefail
# Keycloak et le faux graal-api sont en http dans le réseau jetable : interrupteur de banc, jamais sur un poste.
export GRAAL_CLI_INSECURE_HTTP=1
graal() { node /cli/dist/graal.mjs "$@"; }
ok() { echo "✔ $1"; }
fail() { echo "ÉCHEC : $1" >&2; exit 1; }
REALM=ACME.GRAAL.TEST

for _ in $(seq 180); do
  node -e "fetch('http://kc:9000/health/ready').then(r=>process.exit(r.ok?0:1)).catch(()=>process.exit(1))" && break
  sleep 1
done
node /cli/scripts/live-keycloak.ts setup

FAKE_HOST=127.0.0.1 FAKE_PORT=8080 FAKE_TENANT=acme FAKE_REALM=acme-realm FAKE_KRB_REALM=$REALM FAKE_KDC=kdc:8888 \
  FAKE_ROOT_FILE=/proof/root FAKE_CA_FILE=/proof/ca.pem FAKE_KEYCLOAK_URL=http://kc:8080 \
  node /cli/scripts/fake-api.ts 2>/tmp/fake.log &
for _ in $(seq 40); do
  node -e "fetch('http://127.0.0.1:8080/env.js').then(r=>process.exit(r.ok?0:1)).catch(()=>process.exit(1))" && break
  sleep 0.25
done
ok "faux graal-api (me/* signées comme graal-api, jeton vérifié chez Keycloak)"

echo "--- graal login (device flow réel) ---"
graal login --url http://127.0.0.1:8080 --tenant acme --no-browser 2>/tmp/login.err &
login=$!
node /cli/scripts/live-keycloak.ts approve /tmp/login.err
wait "$login" || { cat /tmp/login.err >&2; fail "graal login"; }
sed 's/^/    /' /tmp/login.err
S="$HOME/.config/graal/session.json"
[ "$(stat -c %a "$S")" = 600 ] && [ "$(stat -c %a "$HOME/.config/graal")" = 700 ] && ok "session 0600 dans un répertoire 0700"
node -e '
const s = JSON.parse(require("fs").readFileSync(process.argv[1], "utf8"));
const printed = require("fs").readFileSync("/tmp/login.err", "utf8");
const claims = JSON.parse(Buffer.from(s.accessToken.split(".")[1], "base64url"));
if (!s.refreshToken) throw new Error("no refresh token");
if (printed.includes(s.accessToken) || printed.includes(s.refreshToken)) throw new Error("a token was printed");
if (claims.azp !== "graal-cli" || claims.preferred_username !== "carole") throw new Error("unexpected token");
console.log("✔ jeton de Keycloak : azp=" + claims.azp + ", preferred_username=" + claims.preferred_username + ", iss=" + claims.iss + " ; aucun jeton à l’écran");
' "$S"

echo "--- graal whoami ---"
graal whoami | sed 's/^/    /'

echo "--- graal kinit ---"
before="$(ls /tmp /dev/shm 2>/dev/null | grep -c graal-kinit || true)"
exports="$(graal kinit)"
echo "$exports" | sed 's/^/    /'
eval "$exports"
klist | sed 's/^/    /'
klist | grep -q "Default principal: carole@$REALM" && ok "TGT carole@$REALM par PKINIT (certificat de 5 min, clé du poste)"
kvno "svc/app.acme.test@$REALM" | sed 's/^/    /'
kvno "svc/app.acme.test@$REALM" | grep -q 'kvno = 1' && ok "ticket de service svc/app.acme.test (kvno 1)"
[ "$(ls /tmp /dev/shm 2>/dev/null | grep -c graal-kinit || true)" = "$before" ] && ok "aucune clé privée laissée dans /tmp ni /dev/shm"
grep -q "pkinit_anchors = FILE:$HOME/.config/graal/kerberos/$REALM/ca.pem" "$KRB5_CONFIG" && ok "krb5.conf : ancre = ca.pem gardé"

echo "--- graal kdestroy ---"
graal kdestroy
if klist -s; then fail "ticket encore présent"; fi
ok "plus de ticket"

echo "--- graal logout ---"
cp "$S" /tmp/old-session.json
graal logout
[ ! -e "$S" ] && ok "session effacée"
node /cli/scripts/live-keycloak.ts refused /tmp/old-session.json
set +e
graal kinit >/dev/null 2>&1
code=$?
set -e
[ "$code" = 3 ] && ok "graal kinit sans session : code 3"
