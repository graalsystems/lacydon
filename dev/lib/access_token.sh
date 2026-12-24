#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# access_token.sh — prints ONLY the access token of a user, through the browser flow (browser_token.py).
# Reads KC_URL, KC_REALM, KC_CLIENT, KC_REDIRECT, KC_USER, KC_PASSWORD from the environment; prints nothing else.
# Serves as the `--jeton-commande` of the sweep (dev/smoke/balayage-prod.sh), which calls it again every 3 minutes.
set -euo pipefail
python3 -I "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/browser_token.py" | jq -er '.access_token'
