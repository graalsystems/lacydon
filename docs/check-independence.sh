#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Does graal still work without Choregos?
#
#   docs/check-independence.sh               — scans the files tracked by git (working tree)
#   docs/check-independence.sh --rev <rev>   — scans a revision (e.g. origin/main), without checking it out
#   docs/check-independence.sh --autotest    — verifies that both patterns catch a dependency
#
# ┌─ WHY THIS CHECK EXISTS ──────────────────────────────────────────────────────────────────────┐
# │ ADR 0082 §2: the Data Platform and the Agentic Platform (Choregos) are independent —         │
# │ each one installs, is used and is bought on its own — and they only talk to each other       │
# │ through public interfaces (MCP, OIDC, webhooks). A dependency would not arrive through an    │
# │ import: Choregos is in Python, graal in Java. It would arrive through a `CHOREGOS_API_URL`   │
# │ in a chart, an HTTP client in the backend, an MCP tool that calls Choregos. Nothing caught   │
# │ it. Choregos has the symmetrical guard (its ADR 0079,                                        │
# │ tests/licenses/test_independent_products.py).                                                │
# └──────────────────────────────────────────────────────────────────────────────────────────────┘
#
# Two rules (v2, 2026-11-12, deliverable G8; criterion IND-4 of the proposal of 12/11):
#   1. the NAME — `choregos`, `varga`;
#   2. the TOKENS of the private API of the Agentic Platform — a client of its REST contract does not need
#      to name it: the `agentic_platform` provider of the `agent` step (removed by G1, ADR 0102 §7)
#      called `/work-items` and read `state_outcome`, `workflow_status`, `pending_request` without
#      rule 1 seeing anything. A Choregos API token (`chg_` + at least 20 characters) in a
#      delivered file is a dependency AND a leak. `chg_` alone is NOT a token: the console mock
#      has identifiers `chg_001` (web/apps/console/src/mocks/data-db.ts).
# The test that freezes the providers of the `agent` step to {llm, a2a} is on the backend side
# (backend/app/src/test/java/graal/systems/system/AgentProvidersTest.java).
#
# Exceptions, each for a reason, common to both rules:
#   - docs/ and the CLAUDE.md files: they describe the relationship between the two products;
# This script lives in docs/: it is covered by the first exception.
set -uo pipefail
cd "$(dirname "$0")/.." || exit 1

# The whole name, without a letter or digit stuck before it nor a letter stuck after it: "Vargas" and
# "svetavarganova.ru" pass, `CHOREGOS_API_URL` and `choregos_adapters` do not.
PATTERN='(^|[^a-z0-9])(choregos|varga)([^a-z]|$)'
# The private API tokens, as they are (case-insensitive: `AGENTIC_PLATFORM` too). The product
# name written in clear, "graal Agentic Platform", is NOT a token: the site carries it.
TOKENS='/work-items|state_outcome|workflow_status|pending_request|agentic_platform|chg_[A-Za-z0-9]{20,}'

EXCLUSIONS=(
  ':(exclude)docs/**'
  ':(exclude)**/CLAUDE.md'
  ':(exclude)CLAUDE.md'
  ':(exclude).claude/**'
  # Intended integration: token exchange from Tranibor/Choregos ("Talk to your data", OIDC RFC 8693).
  # These TWO scripts exist only for this link over a public protocol; no other file is admitted.
  ':(exclude)deploy/keycloak/exchange-choregos.sh'
  ':(exclude)dev/keycloak/proof-exchange-choregos.sh'
)

# Intended integration: token exchange from Tranibor/Choregos. Lines admitted, one by one, by the
# file AND the content (not by line number): the two references to the exchange script in the
# Keycloak values, and the sentence of the MCP README that names this journey. Every other line of these
# files remains checked. Do not widen: a new dependency is written in docs/, or is justified here.
ALLOWED_LINES='^(deploy/keycloak/values(-dev)?\.yaml:[0-9]+:.*exchange-choregos\.sh|web/apps/mcp/README\.md:[0-9]+:.*agents of other products \(Choregos, .*Talk to your data)'

if [ "${1:-}" = "--autotest" ]; then
  rc=0
  # A 24-character API token, built here: never a real one, and nothing that gitleaks takes for a secret.
  token_value="chg_$(printf 'A%.0s' $(seq 1 24))"
  for catches in 'CHOREGOS_API_URL: http://x' 'https://api.choregos.example/mcp' \
      'import { ChoregosClient } from "./choregos"' 'Varga Foundation'; do
    printf '%s\n' "$catches" | grep -qiE "$PATTERN" || { echo "  ✗ the pattern does not see: $catches" >&2; rc=1; }
  done
  for spared in 'Floyd Vargas,Female,64' '"svetavarganova.ru",' 'choreography'; do
    printf '%s\n' "$spared" | grep -qiE "$PATTERN" && { echo "  ✗ the pattern wrongly catches: $spared" >&2; rc=1; }
  done
  for catches in 'String path = "/projects/" + project + "/work-items";' 'GET /work-items/wi-1' \
      'Object outcome = item.get("state_outcome");' 'item.get("workflow_status")' '"pending_request": null' \
      'provider: agentic_platform' 'case AgentTask.AGENTIC_PLATFORM ->' 'enum: [llm, agentic_platform, a2a]' \
      "Authorization: Bearer $token_value"; do
    printf '%s\n' "$catches" | grep -qiE "$TOKENS" || { echo "  ✗ the tokens do not see: $catches" >&2; rc=1; }
  done
  for spared in "    id: 'chg_001'," 'chg_' "chg_$(printf 'A%.0s' $(seq 1 19))" 'graal Agentic Platform' \
      'work_items' 'workflow status' 'enum: [llm, a2a]'; do
    printf '%s\n' "$spared" | grep -qiE "$TOKENS" && { echo "  ✗ the tokens wrongly catch: $spared" >&2; rc=1; }
  done
  [ "$rc" -eq 0 ] && echo "check-independence --autotest: pattern and tokens compliant"
  exit "$rc"
fi

if [ "${1:-}" = "--rev" ]; then
  rev="${2:?--rev expects a revision (e.g. origin/main)}"
  git rev-parse --verify --quiet "$rev^{commit}" >/dev/null || { echo "unknown revision: $rev" >&2; exit 2; }
  nb=$(git ls-tree -r --name-only "$rev" | wc -l)
  what="$rev"
  target=("$rev")
else
  nb=$(git ls-files | wc -l)
  what="the working tree"
  target=()
fi
[ "$nb" -gt 1000 ] || { echo "only $nb tracked files: the scan would be empty" >&2; exit 1; }

rc=0
offenders=$(git grep -n -I -i -E "$PATTERN" "${target[@]}" -- . "${EXCLUSIONS[@]}" | { grep -vE "${target[0]:+^${target[0]}:}${ALLOWED_LINES#^}" || true; })
if [ -n "$offenders" ]; then
  echo "graal names Choregos outside docs/ (ADR 0082 §2) — $what :" >&2
  printf '%s\n' "$offenders" | cut -c1-200 | sed 's/^/  ✗ /' >&2
  echo "The two products talk through MCP, OIDC and webhooks: an address is configured by" >&2
  echo "the user, it is not written into the code, the charts or the MCP server." >&2
  rc=1
fi

offenders=$(git grep -n -I -i -E "$TOKENS" "${target[@]}" -- . "${EXCLUSIONS[@]}")
if [ -n "$offenders" ]; then
  echo "graal speaks the private API of the Agentic Platform outside docs/ (IND-4, ADR 0102 §7) — $what:" >&2
  printf '%s\n' "$offenders" | cut -c1-200 | sed 's/^/  ✗ /' >&2
  echo "A link goes through a public protocol (MCP, A2A, OIDC, signed webhook), never through the" >&2
  echo "REST contract of another product, its fields or its tokens." >&2
  rc=1
fi

[ "$rc" -eq 0 ] && echo "check-independence: no delivered file depends on Choregos, neither by its name nor by its API ($what, $nb tracked files)"
exit "$rc"
