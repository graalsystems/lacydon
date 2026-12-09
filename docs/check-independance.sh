#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# graal fonctionne-t-il encore sans Choregos ?
#
#   docs/check-independance.sh               — balaie les fichiers suivis par git (arbre de travail)
#   docs/check-independance.sh --rev <rév>   — balaie une révision (ex. origin/main), sans la sortir
#   docs/check-independance.sh --autotest    — vérifie que les deux motifs attrapent une dépendance
#
# ┌─ POURQUOI CE CONTRÔLE EXISTE ──────────────────────────────────────────────────────────────┐
# │ ADR 0082 §2 : la Data Platform et l'Agentic Platform (Choregos) sont indépendantes —       │
# │ chacune s'installe, s'utilise et s'achète seule — et ne se parlent que par des interfaces  │
# │ publiques (MCP, OIDC, webhooks). Une dépendance n'arriverait pas par un import : Choregos  │
# │ est en Python, graal en Java. Elle arriverait par un `CHOREGOS_API_URL` dans un chart, un  │
# │ client HTTP dans le backend, un outil MCP qui appelle Choregos. Rien ne l'attrapait.       │
# │ Choregos a la garde symétrique (son ADR 0079, tests/licences/test_independent_products.py).│
# └──────────────────────────────────────────────────────────────────────────────────────────────┘
#
# Deux règles (v2, 2026-11-12, livrable G8 ; critère IND-4 de la proposition du 12/11) :
#   1. le NOM — `choregos`, `varga` ;
#   2. les JETONS de l'API privée de l'Agentic Platform — un client de son contrat REST n'a pas besoin
#      de la nommer : le fournisseur `agentic_platform` de l'étape `agent` (retiré par G1, ADR 0102 §7)
#      appelait `/work-items` et lisait `state_outcome`, `workflow_status`, `pending_request` sans que
#      la règle 1 ne voie rien. Un jeton d'API de Choregos (`chg_` + au moins 20 caractères) dans un
#      fichier livré est une dépendance ET une fuite. `chg_` seul n'est PAS un jeton : le mock de la
#      console a des identifiants `chg_001` (web/apps/console/src/mocks/data-db.ts).
# Le test qui fige les fournisseurs de l'étape `agent` à {llm, a2a} est côté backend
# (backend/app/src/test/java/graal/systems/system/AgentProvidersTest.java).
#
# Exceptions, chacune pour une raison, communes aux deux règles :
#   - docs/ et les CLAUDE.md : on y décrit la relation entre les deux produits ;
# Ce script vit dans docs/ : il est couvert par la première exception.
set -uo pipefail
cd "$(dirname "$0")/.." || exit 1

# Le nom entier, sans lettre ni chiffre collé devant ni lettre collée derrière : « Vargas » et
# « svetavarganova.ru » passent, `CHOREGOS_API_URL` et `choregos_adapters` non.
MOTIF='(^|[^a-z0-9])(choregos|varga)([^a-z]|$)'
# Les jetons de l'API privée, tels quels (insensible à la casse : `AGENTIC_PLATFORM` aussi). Le nom du
# produit écrit en clair, « graal Agentic Platform », n'est PAS un jeton : le site le porte.
JETONS='/work-items|state_outcome|workflow_status|pending_request|agentic_platform|chg_[A-Za-z0-9]{20,}'

EXCLUSIONS=(
  ':(exclude)docs/**'
  ':(exclude)**/CLAUDE.md'
  ':(exclude)CLAUDE.md'
  ':(exclude).claude/**'
  # Intégration voulue : échange de jeton depuis Tranibor/Choregos (« Talk to your data », OIDC RFC 8693).
  # Ces DEUX scripts n'existent que pour cette liaison par protocole public ; aucun autre fichier n'est admis.
  ':(exclude)deploy/keycloak/echange-choregos.sh'
  ':(exclude)dev/keycloak/preuve-echange-choregos.sh'
)

# Intégration voulue : échange de jeton depuis Tranibor/Choregos. Lignes admises, une par une, par le
# fichier ET le contenu (pas par le numéro de ligne) : les deux renvois au script d'échange dans les
# values de Keycloak, et la phrase du README MCP qui nomme ce parcours. Toute autre ligne de ces
# fichiers reste contrôlée. Ne pas élargir : une nouvelle dépendance s'écrit dans docs/, ou se justifie ici.
LIGNES_ADMISES='^(deploy/keycloak/values(-dev)?\.yaml:[0-9]+:.*echange-choregos\.sh|web/apps/mcp/README\.md:[0-9]+:.*agents d.autres produits \(Choregos, parcours « Talk to your data)'

if [ "${1:-}" = "--autotest" ]; then
  rc=0
  # Un jeton d'API de 24 caractères, fabriqué ici : jamais un vrai, et rien que gitleaks prenne pour un secret.
  jeton="chg_$(printf 'A%.0s' $(seq 1 24))"
  for attrape in 'CHOREGOS_API_URL: http://x' 'https://api.choregos.example/mcp' \
      'import { ChoregosClient } from "./choregos"' 'Varga Foundation'; do
    printf '%s\n' "$attrape" | grep -qiE "$MOTIF" || { echo "  ✗ le motif ne voit pas : $attrape" >&2; rc=1; }
  done
  for epargne in 'Floyd Vargas,Female,64' '"svetavarganova.ru",' 'choreography'; do
    printf '%s\n' "$epargne" | grep -qiE "$MOTIF" && { echo "  ✗ le motif attrape à tort : $epargne" >&2; rc=1; }
  done
  for attrape in 'String path = "/projects/" + project + "/work-items";' 'GET /work-items/wi-1' \
      'Object outcome = item.get("state_outcome");' 'item.get("workflow_status")' '"pending_request": null' \
      'provider: agentic_platform' 'case AgentTask.AGENTIC_PLATFORM ->' 'enum: [llm, agentic_platform, a2a]' \
      "Authorization: Bearer $jeton"; do
    printf '%s\n' "$attrape" | grep -qiE "$JETONS" || { echo "  ✗ les jetons ne voient pas : $attrape" >&2; rc=1; }
  done
  for epargne in "    id: 'chg_001'," 'chg_' "chg_$(printf 'A%.0s' $(seq 1 19))" 'graal Agentic Platform' \
      'work_items' 'workflow status' 'enum: [llm, a2a]'; do
    printf '%s\n' "$epargne" | grep -qiE "$JETONS" && { echo "  ✗ les jetons attrapent à tort : $epargne" >&2; rc=1; }
  done
  [ "$rc" -eq 0 ] && echo "check-independance --autotest : motif et jetons conformes"
  exit "$rc"
fi

if [ "${1:-}" = "--rev" ]; then
  rev="${2:?--rev attend une révision (ex. origin/main)}"
  git rev-parse --verify --quiet "$rev^{commit}" >/dev/null || { echo "révision inconnue : $rev" >&2; exit 2; }
  nb=$(git ls-tree -r --name-only "$rev" | wc -l)
  quoi="$rev"
  cible=("$rev")
else
  nb=$(git ls-files | wc -l)
  quoi="l'arbre de travail"
  cible=()
fi
[ "$nb" -gt 1000 ] || { echo "seulement $nb fichiers suivis : le balayage serait vide" >&2; exit 1; }

rc=0
fautifs=$(git grep -n -I -i -E "$MOTIF" "${cible[@]}" -- . "${EXCLUSIONS[@]}" | { grep -vE "${cible[0]:+^${cible[0]}:}${LIGNES_ADMISES#^}" || true; })
if [ -n "$fautifs" ]; then
  echo "graal nomme Choregos hors de docs/ (ADR 0082 §2) — $quoi :" >&2
  printf '%s\n' "$fautifs" | cut -c1-200 | sed 's/^/  ✗ /' >&2
  echo "Les deux produits se parlent par MCP, OIDC et webhooks : une adresse se configure par" >&2
  echo "l'utilisateur, elle ne s'écrit pas dans le code, les charts ni le serveur MCP." >&2
  rc=1
fi

fautifs=$(git grep -n -I -i -E "$JETONS" "${cible[@]}" -- . "${EXCLUSIONS[@]}")
if [ -n "$fautifs" ]; then
  echo "graal parle l'API privée de l'Agentic Platform hors de docs/ (IND-4, ADR 0102 §7) — $quoi :" >&2
  printf '%s\n' "$fautifs" | cut -c1-200 | sed 's/^/  ✗ /' >&2
  echo "Une liaison passe par un protocole public (MCP, A2A, OIDC, webhook signé), jamais par le" >&2
  echo "contrat REST d'un autre produit, ses champs ou ses jetons." >&2
  rc=1
fi

[ "$rc" -eq 0 ] && echo "check-independance : aucun fichier livré ne dépend de Choregos, ni par son nom ni par son API ($quoi, $nb fichiers suivis)"
exit "$rc"
