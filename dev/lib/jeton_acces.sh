#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# jeton_acces.sh — imprime le SEUL jeton d'accès d'un utilisateur, par le flux du navigateur (jeton_navigateur.py).
# Lit KC_URL, KC_REALM, KC_CLIENT, KC_REDIRECT, KC_USER, KC_PASSWORD dans l'environnement ; n'affiche rien d'autre.
# Sert de `--jeton-commande` au balayage (dev/smoke/balayage-prod.sh), qui le rappelle toutes les 3 minutes.
set -euo pipefail
python3 -I "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/jeton_navigateur.py" | jq -er '.access_token'
