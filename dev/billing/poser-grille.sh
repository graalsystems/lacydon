#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Grille de prix SaaS de graal.systems (ADR 0089) : plan, puis écriture par l'API avec le jeton machine `graal-seed`.
#
#   dev/billing/poser-grille.sh dev|prod [--appliquer]
#
# Sur dev, le secret du client `graal-seed` est lu dans Infisical (projet de l'InfisicalSecret `graal-app-infisical` du cluster,
# chemin /app) et passé par l'environnement du seul processus Python : jamais affiché, jamais écrit. Sans `--appliquer`,
# rien n'est écrit. Les montants sont dans dev/billing/grille-saas.csv (prix mensuels HT d'un type d'instance, ramenés à
# la minute par CostManager : montant ÷ 43 200).
set -euo pipefail
ENV="${1:-}"; shift || true
case "$ENV" in
  dev)  API=https://app.dev.graal.systems/api/v1; KC=https://identity.dev.graal.systems ;;
  prod) API=https://app.graal.systems/api/v1;     KC=https://identity.graal.systems ;;
  *) echo "usage : $0 dev|prod [--appliquer]" >&2; exit 2 ;;
esac
command -v infisical >/dev/null || { echo "infisical absent" >&2; exit 2; }
PROJET="$(kubectl --context "$ENV" -n graal get infisicalsecret graal-app-infisical \
  -o jsonpath='{.spec.authentication.universalAuth.secretsScope.projectId}')"
[ -n "$PROJET" ] || { echo "projet Infisical introuvable (InfisicalSecret graal-app-infisical, contexte $ENV)" >&2; exit 2; }
# Prod n'a pas de client `graal-seed` : y passer un jeton d'administrateur de la plateforme dans GRAAL_ACCESS_TOKEN.
if [ -z "${GRAAL_ACCESS_TOKEN:-}" ]; then
  read -r GRAAL_SEED_CLIENT_SECRET < <(infisical secrets get GRAAL_SEED_CLIENT_SECRET --env="$ENV" --path=/app \
    --projectId="$PROJET" --plain --silent)
  export GRAAL_SEED_CLIENT_SECRET
fi
python3 -I "$(dirname "${BASH_SOURCE[0]}")/poser_grille.py" --api "$API" --keycloak "$KC" "$@"
