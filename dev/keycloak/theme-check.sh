#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Le thème de connexion « graal » est-il servi ? Rend la page de connexion du realm `admin` du
# Keycloak local, exige que `graal/css/graal.css` et le logo y soient servis en 200, et — si le
# Playwright de la console est installé — en prend une capture (docs/porting/captures/).
#
#   dev/keycloak/theme-check.sh [realm]     (défaut : admin)
set -euo pipefail
# shellcheck source=../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../lib/common.sh"
need curl grep sed
compose_load
REALM="${1:-admin}"; KC="$(kc_url)"
# Un code_challenge quelconque suffit : on ne termine pas le flux, on regarde la page.
URL="$KC/realms/$REALM/protocol/openid-connect/auth?client_id=graal-ui&redirect_uri=http%3A%2F%2Flocalhost%3A5173%2Fcallback&response_type=code&scope=openid&code_challenge=E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM&code_challenge_method=S256"
page="$(mktemp)"; trap 'rm -f "$page"' EXIT
code="$(curl -sS --max-time 10 -o "$page" -w '%{http_code}' "$URL")"
[ "$code" = "200" ] || die "page de connexion du realm $REALM : http=$code"
css="$(grep -oE 'href="[^"]+/login/graal/css/graal\.css"' "$page" | head -1 | sed 's/href="//;s/"$//')"
[ -n "$css" ] || die "la page ne référence pas graal.css : le realm $REALM n'a pas loginTheme=graal (dev/keycloak/bootstrap.sh) ou le thème n'est pas monté (dev/compose.yaml)"
[ "$(curl -sS --max-time 10 -o /dev/null -w '%{http_code}' "$KC$css")" = "200" ] || die "graal.css référencé mais non servi ($KC$css)"
logo="${css/css\/graal.css/img/graal-logo.svg}"
[ "$(curl -sS --max-time 10 -o /dev/null -w '%{http_code}' "$KC$logo")" = "200" ] || die "logo non servi ($KC$logo)"
log "realm $REALM : page 200, graal.css 200, logo 200"

# Capture : par l'image Docker de Playwright (mcr.microsoft.com/playwright), la seule qui lance un
# navigateur sur ce poste — les Chromium de ~/.cache/ms-playwright meurent au lancement sous WSL
# (« browser has been closed », sans journal), mesuré le 2026-09-25. `--network host` : Keycloak est
# un port PUBLIÉ par Docker, donc visible depuis ce réseau-là. La capture n'est pas un gate : sans
# Docker, le contrôle curl ci-dessus reste la preuve.
PW_IMAGE="${GRAAL_PLAYWRIGHT_IMAGE:-mcr.microsoft.com/playwright:v1.63.0-noble}"
if command -v docker >/dev/null 2>&1; then
  out="$REPO_ROOT/docs/porting/captures/keycloak-login-graal-$REALM.png"; mkdir -p "$(dirname "$out")"
  if docker run --rm --network host -v "$(dirname "$out"):/out" "$PW_IMAGE" bash -lc \
       'cd /tmp && npm init -y >/dev/null 2>&1 && npm i -s playwright@1.63.0 >/dev/null 2>&1 && npx playwright screenshot --browser chromium --viewport-size 1280,800 --wait-for-timeout 1500 "$0" "/out/$1"' \
       "$URL" "$(basename "$out")" >/dev/null 2>&1; then
    log "capture : ${out#"$REPO_ROOT"/}"
  else
    warn "capture impossible (docker / image $PW_IMAGE) — le contrôle curl reste vert"
  fi
else
  warn "docker absent : pas de capture"
fi
