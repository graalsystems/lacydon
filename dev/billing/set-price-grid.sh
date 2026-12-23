#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# SaaS price list of graal.systems (ADR 0089): plan, then write through the API with the `graal-seed` machine token.
#
#   dev/billing/set-price-grid.sh dev|prod [--apply]
#
# On dev, the secret of the `graal-seed` client is read from Infisical (project of the cluster's
# `graal-app-infisical` InfisicalSecret, path /app) and passed through the environment of the Python process only:
# never displayed, never written. Without `--apply`, nothing is written. The amounts are in
# dev/billing/saas-price-grid.csv (monthly prices excl. tax of an instance type, brought down to the minute by
# CostManager: amount ÷ 43,200).
set -euo pipefail
ENV="${1:-}"; shift || true
case "$ENV" in
  dev)  API=https://app.dev.graal.systems/api/v1; KC=https://identity.dev.graal.systems ;;
  prod) API=https://app.graal.systems/api/v1;     KC=https://identity.graal.systems ;;
  *) echo "usage : $0 dev|prod [--apply]" >&2; exit 2 ;;
esac
command -v infisical >/dev/null || { echo "infisical missing" >&2; exit 2; }
PROJECT="$(kubectl --context "$ENV" -n graal get infisicalsecret graal-app-infisical \
  -o jsonpath='{.spec.authentication.universalAuth.secretsScope.projectId}')"
[ -n "$PROJECT" ] || { echo "Infisical project not found (InfisicalSecret graal-app-infisical, context $ENV)" >&2; exit 2; }
# Prod has no `graal-seed` client: pass a platform administrator token there in GRAAL_ACCESS_TOKEN.
if [ -z "${GRAAL_ACCESS_TOKEN:-}" ]; then
  read -r GRAAL_SEED_CLIENT_SECRET < <(infisical secrets get GRAAL_SEED_CLIENT_SECRET --env="$ENV" --path=/app \
    --projectId="$PROJECT" --plain --silent)
  export GRAAL_SEED_CLIENT_SECRET
fi
python3 -I "$(dirname "${BASH_SOURCE[0]}")/set_price_grid.py" --api "$API" --keycloak "$KC" "$@"
