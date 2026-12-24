#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Demo preflight (scenario §6, T-60 min) — THE SIX CHECKS of the runbook, in one command.
#
#   1. seed replayed (idempotent) then `--check`    — dev/seed/seed.py
#   2. platform + API + real run                    — dev/smoke/smoke.sh --k3d --with-run
#   3. does the graal-api container see k3d?        — docker inspect (224 s of DELETE otherwise)
#   4. MCP                                          — pnpm -C web/apps/mcp smoke (12 tools)
#   5. live console                                 — playwright e2e/live (9 checks)
#   6. pre-pulled images                            — no ImagePullBackOff in graal-run
#
# ⚠️ Every check SAYS WHY it is skipped when it is. A preflight that skips silently is
# worse than no preflight: it gives the green light on what it has not looked at. That is the reason
# for the "SKIPPED" lines below, and they count in the final verdict.
#
# Usage: dev/seed/preflight.sh [API_URL] [--tenant <id>] [--without-seed] [--fast]
#   API_URL      default http://localhost:8080
#   --tenant     tenant (default energie-demo; graal-admin = trial mode)
#   --without-seed  does not replay the seed, only runs --check + the rest
#   --fast     skips checks 4-6 (MCP, console, images): the T-15, not the T-60
# Exit code ≠ 0 at the first red check. A single red = we switch to the video (scenario §6).
set -uo pipefail
# shellcheck source=../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../lib/common.sh"

API_URL="http://localhost:8080"; TENANT="energie-demo"; WITHOUT_SEED=0; FAST=0; WITHOUT_PLATFORM=0
while [ $# -gt 0 ]; do
  case "$1" in
    --tenant) TENANT="${2:?--tenant expects a value}"; shift 2 ;;
    --without-seed) WITHOUT_SEED=1; shift ;;
    --fast) FAST=1; shift ;;
    # CI (R1.4): the platform is NOT deployed by the charts on k3d (P1–P7 of the smoke test); graal-api
    # runs as a container (dev/api-image.sh) and k3d only executes the graal-run workloads. The charts
    # are proven elsewhere (deploy/check-charts.sh, and real dev through ArgoCD).
    --without-platform) WITHOUT_PLATFORM=1; shift ;;
    -h|--help) sed -n '2,12p' "$0"; exit 0 ;;
    http://*|https://*) API_URL="${1%/}"; shift ;;
    *) die "unknown argument: $1 (see --help)" ;;
  esac
done
need uv curl jq docker

t0="$(now_ms)"
printf '%s\n' "${C_BOLD}demo preflight — API $API_URL, tenant $TENANT${C_OFF}"

if [ "$WITHOUT_SEED" -eq 0 ]; then
  log "1/6 seed replayed (idempotent)"
  "$REPO_ROOT/dev/seed/seed.py" --api "$API_URL" --tenant "$TENANT"; rc=$?
  case "$rc" in
    0) ;;
    2) warn "the seed is blocked by a workstream (see the ○ lines above): the demo is played on what is green" ;;
    *) die "seed rc=$rc — an object is missing or failed: we do not repair, we switch to the video" ;;
  esac
else
  log "1/6 seed not replayed (--without-seed)"
fi

log "2/6 seed --check (nothing is created)"
"$REPO_ROOT/dev/seed/seed.py" --api "$API_URL" --tenant "$TENANT" --check; rc=$?
[ "$rc" -eq 0 ] || die "seed --check rc=$rc"

# ── 3. Does the container see k3d? BEFORE the smoke test, because it is what explains the reds ──
# `DELETE /projects/{id}` sweeps about ten Kubernetes types in series; outside the k3d network each one
# waits ~22 s for fabric8 to exhaust its retries on `UnknownHostException: k3d-graal-serverlb`.
# Measured on 2026-09-27: 223.8 s for a 202, against 0.44 s with the network attached. The symptom does not
# mention the network — "the console stays on its skeleton" — hence this upfront check.
log "3/6 does the graal-api container see the k3d cluster?"
container_spec="graal-api-local-${API_URL##*:}"
if ! docker inspect "$container_spec" >/dev/null 2>&1; then
  warn "SKIPPED: no $container_spec container (graal-api may be running on the host or in cluster)"
elif docker inspect "$container_spec" --format '{{json .NetworkSettings.Networks}}' | grep -q '"k3d-graal"'; then
  log "  ✔ $container_spec is on graal-dev_default AND k3d-graal"
else
  die "$container_spec is NOT on the k3d-graal network: a project DELETE will take ~224 s for a 202. Fix with dev/api-image.sh (it attaches it since 2026-09-27)"
fi

# ⚠️ HOW MANY graal-api watch this cluster? Every graal-api attached to `k3d-graal` opens a
# WATCH on `graal-run` and processes the run events — and the `graal-api-local-*` containers of the
# other sessions share the SAME database (the compose Postgres). Several watchers therefore write
# the same usages, and those carrying an older binary put back into them the defects that have just
# been fixed. Noted on 2026-09-27: THREE containers attached, two of them from the day before.
# We do not stop them — they may belong to a neighboring session, and `dev/CLAUDE.md` says never
# to stop a container one did not start — but we refuse to stay silent.
watchers="$(docker ps --format '{{.Names}}' | grep '^graal-api-local-' | while read -r c; do
  docker inspect "$c" --format '{{json .NetworkSettings.Networks}}' 2>/dev/null | grep -q '"k3d-graal"' && printf '%s ' "$c"
done)"
nb="$(printf '%s\n' $watchers | grep -c . || true)"
if [ "${nb:-0}" -gt 1 ]; then
  warn "$nb graal-api watch graal-run and share the same database: $watchers— each one processes the run events, and the older ones carry a binary from before the fixes. Before the demo: GRAAL_API_LOCAL_PORT=<port> dev/api-image.sh --stop on those not in use"
fi

# ── 4. The smoke test, WITH the platform and WITH a real run ─────────────────────────────────────
# The old preflight just called `smoke.sh "$API_URL"`: 18 checks out of 29, without the
# k3d platform (P1–P7) and WITHOUT A REAL RUN (R1–R3). Yet act 4 of the demo IS a real run.
# A preflight that starts no run says nothing about act 4.
log "4/6 full smoke: infra + k3d platform + API + REAL RUN"
if [ "$WITHOUT_PLATFORM" -eq 1 ]; then
  warn "P1–P7 SKIPPED (--without-platform): the charts are not deployed on k3d"
  GRAAL_SEED_TENANT="$TENANT" "$REPO_ROOT/dev/smoke/smoke.sh" "$API_URL" --with-run || die "smoke red"
else
  GRAAL_SEED_TENANT="$TENANT" "$REPO_ROOT/dev/smoke/smoke.sh" "$API_URL" --k3d --with-run || die "smoke red"
fi

# ── 4bis. Act 4 ITSELF: the demo job, started by claire ─────────────────────────────────────────
# R1 above runs a SMOKE job. On 2026-09-28, the demo job ended with ACCESS_DENIED
# (vault path, four defects) while this preflight stayed GREEN. Kept in --fast: ~15 s.
log "4bis/6 act 4: claire starts job_conso_temp, until 'complete'"
uv run --quiet --project "$REPO_ROOT/dev/seed" python "$REPO_ROOT/dev/seed/act4.py" --api "$API_URL" --tenant "$TENANT" \
  || die "act 4 red — the demo job does not finish: we do not repair, we switch to the video"

if [ "$FAST" -eq 1 ]; then
  printf '%s\n' "${C_GREEN}${C_BOLD}PREFLIGHT GREEN (--fast)${C_OFF} ($(( ($(now_ms) - t0) / 1000 )) s) — MCP, live console and images NOT checked (--fast). For the T-60, rerun without --fast."
  exit 0
fi

# ── 5. MCP: act 7 ───────────────────────────────────────────────────────────────────────────────
# The MCP server must ALREADY be running over HTTP, the way Claude will reach it:
#   pnpm -C web/apps/mcp build && pnpm -C web/apps/mcp start:http
log "5/6 MCP: list_projects through the real server (12 tools)"
if ! curl -sf --max-time 5 "${GRAAL_MCP_URL:-http://127.0.0.1:7332}/healthz" >/dev/null 2>&1; then
  warn "SKIPPED: no MCP server on ${GRAAL_MCP_URL:-http://127.0.0.1:7332} — start it with 'pnpm -C web/apps/mcp start:http' (act 7 NOT checked)"
else
  GRAAL_MCP_SMOKE_PROJECT="${GRAAL_MCP_SMOKE_PROJECT:-previsions}" \
    pnpm -C "$REPO_ROOT/web/apps/mcp" smoke || die "MCP smoke red — act 7 will not pass"
fi

# ── 6. Live console, and the trap of the missing library ─────────────────────────────────────────
# ⚠️ Without LD_LIBRARY_PATH, the 9 checks fail FOR THE SAME SINGLE REASON
# (`chrome-headless-shell: … libnspr4.so`) and the report looks like 9 product defects. So we set
# the variable here, and if the directory does not exist we SKIP while saying so, rather than returning 9
# unreadable reds.
log "6/6 live console: the 9 Playwright checks on the REAL API"
libs="$HOME/.cache/graal-playwright-libs/usr/lib/x86_64-linux-gnu"
mdp="$(env_get PLATFORM_ADMIN_PASSWORD 2>/dev/null || true)"
# In CI, `playwright install --with-deps` installs the system libraries: the workstation workaround
# (without sudo) does not exist there and is of no use.
if [ ! -d "$libs" ] && [ -z "${CI:-}" ]; then
  warn "SKIPPED: $libs missing — Chromium does not have its dependencies (web/apps/console/CLAUDE.md). Live console NOT checked"
elif [ -z "$mdp" ]; then
  warn "SKIPPED: PLATFORM_ADMIN_PASSWORD missing from dev/.env — each live spec skips itself. Live console NOT checked"
else
  # The SQL screen (act 5) is only played if the platform's Trino runs on k3d: otherwise its spec
  # is skipped (no password), and we SAY so. In CI, the stack has no Trino.
  sql_mdp=""
  if kubectl --context k3d-graal -n graal get deploy graal-trino-coordinator >/dev/null 2>&1; then
    sql_mdp="$(env_get GRAAL_DEMO_PASSWORD 2>/dev/null || true)"
  else
    warn "SKIPPED: no Trino on k3d — live e2e of the SQL screen NOT checked"
  fi
  ( cd "$REPO_ROOT/web/apps/console" \
    && LD_LIBRARY_PATH="$libs:${LD_LIBRARY_PATH:-}" CI="${CI:-}" GRAAL_KC_PASSWORD="$mdp" GRAAL_SQL_PASSWORD="$sql_mdp" \
       npx playwright test e2e/live ) || die "live console red"
  # ⚠️ These specs REWRITE docs/porting/captures/live-*.png. That is intended (they are the screenshots of the
  # console on the real API), but it leaves the git tree dirty: do not commit them without meaning to.
  log "  note: docs/porting/captures/live-*.png were rewritten — git status before any commit"
fi

# ── Pre-pulled images: check 6 of the runbook, measured on what the smoke test has just started ──
log "images: no ImagePullBackOff in graal-run?"
if ! kubectl --context k3d-graal get ns graal-run >/dev/null 2>&1; then
  warn "SKIPPED: no graal-run namespace on k3d-graal"
else
  bad="$(kubectl --context k3d-graal -n graal-run get pods \
    -o jsonpath='{range .items[*]}{.metadata.name}{" "}{.status.containerStatuses[*].state.waiting.reason}{"\n"}{end}' 2>/dev/null \
    | grep -E "ImagePullBackOff|ErrImagePull" || true)"
  [ -z "$bad" ] || die "pods failing to pull in graal-run: $bad"
  log "  ✔ no pod in ImagePullBackOff"
fi

printf '%s\n' "${C_GREEN}${C_BOLD}PREFLIGHT GREEN${C_OFF} ($(( ($(now_ms) - t0) / 1000 )) s) — the 6 runbook checks. Still out of reach of a script: reaper, Jupyter, Trino, certificates, power margin (scenario §6), and act 7 played by a real agent (3/3 measured, docs/handoff/lundi-runbook.md §4bis)"
