#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Is the "graal" login theme served? Renders the login page of the `admin` realm of the
# local Keycloak, requires `graal/css/graal.css` and the logo to be served there with 200, and — if the
# console's Playwright is installed — takes a screenshot of it (docs/porting/captures/).
#
#   dev/keycloak/theme-check.sh [realm]     (default: admin)
set -euo pipefail
# shellcheck source=../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../lib/common.sh"
need curl grep sed
compose_load
REALM="${1:-admin}"; KC="$(kc_url)"
# Any code_challenge will do: the flow is not completed, we look at the page.
URL="$KC/realms/$REALM/protocol/openid-connect/auth?client_id=graal-ui&redirect_uri=http%3A%2F%2Flocalhost%3A5173%2Fcallback&response_type=code&scope=openid&code_challenge=E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM&code_challenge_method=S256"
page="$(mktemp)"; trap 'rm -f "$page"' EXIT
code="$(curl -sS --max-time 10 -o "$page" -w '%{http_code}' "$URL")"
[ "$code" = "200" ] || die "login page of realm $REALM: http=$code"
css="$(grep -oE 'href="[^"]+/login/graal/css/graal\.css"' "$page" | head -1 | sed 's/href="//;s/"$//')"
[ -n "$css" ] || die "the page does not reference graal.css: realm $REALM does not have loginTheme=graal (dev/keycloak/bootstrap.sh) or the theme is not mounted (dev/compose.yaml)"
[ "$(curl -sS --max-time 10 -o /dev/null -w '%{http_code}' "$KC$css")" = "200" ] || die "graal.css referenced but not served ($KC$css)"
logo="${css/css\/graal.css/img/graal-logo.svg}"
[ "$(curl -sS --max-time 10 -o /dev/null -w '%{http_code}' "$KC$logo")" = "200" ] || die "logo not served ($KC$logo)"
log "realm $REALM : page 200, graal.css 200, logo 200"

# Screenshot: through the Playwright Docker image (mcr.microsoft.com/playwright), the only one that launches a
# browser on this workstation — the Chromium builds of ~/.cache/ms-playwright die at launch under WSL
# ("browser has been closed", no log), measured on 2026-09-25. `--network host`: Keycloak is
# a port PUBLISHED by Docker, hence visible from that network. The screenshot is not a gate: without
# Docker, the curl check above remains the proof.
PW_IMAGE="${GRAAL_PLAYWRIGHT_IMAGE:-mcr.microsoft.com/playwright:v1.63.0-noble}"
if command -v docker >/dev/null 2>&1; then
  out="$REPO_ROOT/docs/porting/captures/keycloak-login-graal-$REALM.png"; mkdir -p "$(dirname "$out")"
  if docker run --rm --network host -v "$(dirname "$out"):/out" "$PW_IMAGE" bash -lc \
       'cd /tmp && npm init -y >/dev/null 2>&1 && npm i -s playwright@1.63.0 >/dev/null 2>&1 && npx playwright screenshot --browser chromium --viewport-size 1280,800 --wait-for-timeout 1500 "$0" "/out/$1"' \
       "$URL" "$(basename "$out")" >/dev/null 2>&1; then
    log "capture : ${out#"$REPO_ROOT"/}"
  else
    warn "screenshot impossible (docker / image $PW_IMAGE) — the curl check stays green"
  fi
else
  warn "docker missing: no screenshot"
fi
