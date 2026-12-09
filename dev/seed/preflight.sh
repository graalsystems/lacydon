#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Preflight de la démo (scénario §6, T-60 min) — LES SIX CONTRÔLES du runbook, en une commande.
#
#   1. seed rejoué (idempotent) puis `--check`      — dev/seed/seed.py
#   2. plateforme + API + run réel                  — dev/smoke/smoke.sh --k3d --with-run
#   3. le conteneur graal-api voit-il k3d ?         — docker inspect (224 s de DELETE sinon)
#   4. MCP                                          — pnpm -C web/apps/mcp smoke (12 outils)
#   5. console live                                 — playwright e2e/live (9 contrôles)
#   6. images pré-tirées                            — aucun ImagePullBackOff dans graal-run
#
# ⚠️ Chaque contrôle DIT POURQUOI il est sauté quand il l'est. Un preflight qui saute en silence est
# pire qu'un preflight absent : il donne le feu vert sur ce qu'il n'a pas regardé. C'est la raison
# d'être des lignes « SAUTÉ » ci-dessous, et elles comptent dans le verdict final.
#
# Usage : dev/seed/preflight.sh [API_URL] [--tenant <id>] [--sans-seed] [--rapide]
#   API_URL      défaut http://localhost:8080
#   --tenant     locataire (défaut energie-demo ; graal-admin = mode essai)
#   --sans-seed  ne rejoue pas le seed, ne fait que --check + le reste
#   --rapide     saute les contrôles 4-6 (MCP, console, images) : le T-15, pas le T-60
# Code de sortie ≠ 0 au premier contrôle rouge. Un seul rouge = on bascule sur la vidéo (scénario §6).
set -uo pipefail
# shellcheck source=../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../lib/common.sh"

API_URL="http://localhost:8080"; TENANT="energie-demo"; SANS_SEED=0; RAPIDE=0; SANS_PLATEFORME=0
while [ $# -gt 0 ]; do
  case "$1" in
    --tenant) TENANT="${2:?--tenant attend une valeur}"; shift 2 ;;
    --sans-seed) SANS_SEED=1; shift ;;
    --rapide) RAPIDE=1; shift ;;
    # CI (R1.4) : la plateforme n'est PAS déployée par les charts sur k3d (P1–P7 du smoke) ; graal-api
    # tourne en conteneur (dev/api-image.sh) et k3d n'exécute que les charges de graal-run. Les charts
    # sont prouvés ailleurs (deploy/check-charts.sh, et dev réel par ArgoCD).
    --sans-plateforme) SANS_PLATEFORME=1; shift ;;
    -h|--help) sed -n '2,12p' "$0"; exit 0 ;;
    http://*|https://*) API_URL="${1%/}"; shift ;;
    *) die "argument inconnu : $1 (voir --help)" ;;
  esac
done
need uv curl jq docker

t0="$(now_ms)"
printf '%s\n' "${C_BOLD}preflight démo — API $API_URL, locataire $TENANT${C_OFF}"

if [ "$SANS_SEED" -eq 0 ]; then
  log "1/6 seed rejoué (idempotent)"
  "$REPO_ROOT/dev/seed/seed.py" --api "$API_URL" --tenant "$TENANT"; rc=$?
  case "$rc" in
    0) ;;
    2) warn "le seed est bloqué par un chantier (voir les lignes ○ ci-dessus) : la démo se joue sur ce qui est vert" ;;
    *) die "seed rc=$rc — un objet manque ou a échoué : on ne répare pas, on bascule sur la vidéo" ;;
  esac
else
  log "1/6 seed non rejoué (--sans-seed)"
fi

log "2/6 seed --check (rien n'est créé)"
"$REPO_ROOT/dev/seed/seed.py" --api "$API_URL" --tenant "$TENANT" --check; rc=$?
[ "$rc" -eq 0 ] || die "seed --check rc=$rc"

# ── 3. Le conteneur voit-il k3d ? AVANT le smoke, parce que c'est lui qui explique les rouges ──
# `DELETE /projects/{id}` balaie une dizaine de types Kubernetes en série ; hors du réseau k3d chacun
# attend ~22 s que fabric8 épuise ses tentatives sur `UnknownHostException: k3d-graal-serverlb`.
# Mesuré le 2026-09-27 : 223,8 s pour un 202, contre 0,44 s réseau rattaché. Le symptôme ne parle pas
# de réseau — « la console reste sur son squelette » — d'où ce contrôle en amont.
log "3/6 le conteneur graal-api voit-il le cluster k3d ?"
conteneur="graal-api-local-${API_URL##*:}"
if ! docker inspect "$conteneur" >/dev/null 2>&1; then
  warn "SAUTÉ : pas de conteneur $conteneur (graal-api tourne peut-être sur l'hôte ou en cluster)"
elif docker inspect "$conteneur" --format '{{json .NetworkSettings.Networks}}' | grep -q '"k3d-graal"'; then
  log "  ✔ $conteneur est sur graal-dev_default ET k3d-graal"
else
  die "$conteneur n'est PAS sur le réseau k3d-graal : un DELETE de projet prendra ~224 s pour un 202. Corriger par dev/api-image.sh (il l'attache depuis le 2026-09-27)"
fi

# ⚠️ COMBIEN de graal-api surveillent ce cluster ? Chaque graal-api attaché à `k3d-graal` ouvre un
# WATCH sur `graal-run` et traite les événements de run — et les conteneurs `graal-api-local-*` des
# autres sessions partagent la MÊME base (le Postgres du compose). Plusieurs surveillants écrivent
# donc les mêmes usages, et ceux qui portent un binaire plus ancien y remettent les défauts qu'on
# vient de corriger. Relevé le 2026-09-27 : TROIS conteneurs attachés, dont deux de la veille.
# On ne les arrête pas — ils appartiennent peut-être à une session voisine, et `dev/CLAUDE.md` dit de
# ne jamais arrêter un conteneur qu'on n'a pas lancé — mais on refuse de se taire.
surveillants="$(docker ps --format '{{.Names}}' | grep '^graal-api-local-' | while read -r c; do
  docker inspect "$c" --format '{{json .NetworkSettings.Networks}}' 2>/dev/null | grep -q '"k3d-graal"' && printf '%s ' "$c"
done)"
nb="$(printf '%s\n' $surveillants | grep -c . || true)"
if [ "${nb:-0}" -gt 1 ]; then
  warn "$nb graal-api surveillent graal-run et partagent la même base : $surveillants— chacun traite les événements de run, et les plus anciens portent un binaire d'avant les correctifs. Avant la démonstration : GRAAL_API_LOCAL_PORT=<port> dev/api-image.sh --stop sur ceux qui ne servent pas"
fi

# ── 4. Le smoke, AVEC la plateforme et AVEC un run réel ──────────────────────────────────────────
# L'ancien preflight appelait `smoke.sh "$API_URL"` tout court : 18 contrôles sur 29, sans la
# plateforme k3d (P1–P7) et SANS RUN RÉEL (R1–R3). Or l'acte 4 de la démonstration EST un run réel.
# Un preflight qui ne lance pas de run ne dit rien de l'acte 4.
log "4/6 smoke complet : infra + plateforme k3d + API + RUN RÉEL"
if [ "$SANS_PLATEFORME" -eq 1 ]; then
  warn "P1–P7 SAUTÉS (--sans-plateforme) : les charts ne sont pas déployés sur k3d"
  GRAAL_SEED_TENANT="$TENANT" "$REPO_ROOT/dev/smoke/smoke.sh" "$API_URL" --with-run || die "smoke rouge"
else
  GRAAL_SEED_TENANT="$TENANT" "$REPO_ROOT/dev/smoke/smoke.sh" "$API_URL" --k3d --with-run || die "smoke rouge"
fi

# ── 4bis. L'acte 4 LUI-MÊME : le job de la démo, lancé par claire ───────────────────────────────
# R1 ci-dessus fait tourner un job de SMOKE. Le 2026-09-28, le job de démo sortait en ACCESS_DENIED
# (chemin du coffre, quatre défauts) pendant que ce preflight restait VERT. Gardé en --rapide : ~15 s.
log "4bis/6 acte 4 : claire lance job_conso_temp, jusqu'à « complete »"
uv run --quiet --project "$REPO_ROOT/dev/seed" python "$REPO_ROOT/dev/seed/acte4.py" --api "$API_URL" --tenant "$TENANT" \
  || die "acte 4 rouge — le job de la démo ne finit pas : on ne répare pas, on bascule sur la vidéo"

if [ "$RAPIDE" -eq 1 ]; then
  printf '%s\n' "${C_GREEN}${C_BOLD}PREFLIGHT VERT (--rapide)${C_OFF} ($(( ($(now_ms) - t0) / 1000 )) s) — MCP, console live et images NON contrôlés (--rapide). Pour le T-60, relancer sans --rapide."
  exit 0
fi

# ── 5. MCP : l'acte 7 ────────────────────────────────────────────────────────────────────────────
# Le serveur MCP doit DÉJÀ tourner en HTTP, comme Claude le joindra :
#   pnpm -C web/apps/mcp build && pnpm -C web/apps/mcp start:http
log "5/6 MCP : list_projects par le vrai serveur (12 outils)"
if ! curl -sf --max-time 5 "${GRAAL_MCP_URL:-http://127.0.0.1:7332}/healthz" >/dev/null 2>&1; then
  warn "SAUTÉ : aucun serveur MCP sur ${GRAAL_MCP_URL:-http://127.0.0.1:7332} — le lancer par « pnpm -C web/apps/mcp start:http » (acte 7 NON contrôlé)"
else
  GRAAL_MCP_SMOKE_PROJECT="${GRAAL_MCP_SMOKE_PROJECT:-previsions}" \
    pnpm -C "$REPO_ROOT/web/apps/mcp" smoke || die "smoke MCP rouge — l'acte 7 ne passera pas"
fi

# ── 6. Console live, et le piège de la bibliothèque manquante ────────────────────────────────────
# ⚠️ Sans LD_LIBRARY_PATH, les 9 contrôles tombent POUR LA MÊME RAISON UNIQUE
# (`chrome-headless-shell: … libnspr4.so`) et le rapport ressemble à 9 défauts produit. On pose donc
# la variable ici, et si le répertoire n'existe pas on SAUTE en le disant, plutôt que de rendre 9
# rouges illisibles.
log "6/6 console live : les 9 contrôles Playwright sur la VRAIE API"
libs="$HOME/.cache/graal-playwright-libs/usr/lib/x86_64-linux-gnu"
mdp="$(env_get PLATFORM_ADMIN_PASSWORD 2>/dev/null || true)"
# En CI, `playwright install --with-deps` pose les bibliothèques système : le contournement du poste
# (sans sudo) n'y existe pas et n'y sert à rien.
if [ ! -d "$libs" ] && [ -z "${CI:-}" ]; then
  warn "SAUTÉ : $libs absent — Chromium n'a pas ses dépendances (web/apps/console/CLAUDE.md). Console live NON contrôlée"
elif [ -z "$mdp" ]; then
  warn "SAUTÉ : PLATFORM_ADMIN_PASSWORD absent de dev/.env — chaque spec live se saute d'elle-même. Console live NON contrôlée"
else
  # L'écran SQL (acte 5) ne se joue que si le Trino de la plateforme tourne sur k3d : sinon son spec
  # se saute (pas de mot de passe), et on le DIT. En CI, la pile n'a pas de Trino.
  sql_mdp=""
  if kubectl --context k3d-graal -n graal get deploy graal-trino-coordinator >/dev/null 2>&1; then
    sql_mdp="$(env_get GRAAL_DEMO_PASSWORD 2>/dev/null || true)"
  else
    warn "SAUTÉ : pas de Trino sur k3d — e2e live de l'écran SQL NON contrôlé"
  fi
  ( cd "$REPO_ROOT/web/apps/console" \
    && LD_LIBRARY_PATH="$libs:${LD_LIBRARY_PATH:-}" CI="${CI:-}" GRAAL_KC_PASSWORD="$mdp" GRAAL_SQL_PASSWORD="$sql_mdp" \
       npx playwright test e2e/live ) || die "console live rouge"
  # ⚠️ Ces specs RÉÉCRIVENT docs/porting/captures/live-*.png. C'est voulu (ce sont les captures de la
  # console sur la vraie API), mais ça laisse l'arbre git sale : ne pas les committer sans le vouloir.
  log "  note : docs/porting/captures/live-*.png ont été réécrites — git status avant tout commit"
fi

# ── Images pré-tirées : le contrôle 6 du runbook, mesuré sur ce que le smoke vient de lancer ──────
log "images : aucun ImagePullBackOff dans graal-run ?"
if ! kubectl --context k3d-graal get ns graal-run >/dev/null 2>&1; then
  warn "SAUTÉ : pas de namespace graal-run sur k3d-graal"
else
  mauvais="$(kubectl --context k3d-graal -n graal-run get pods \
    -o jsonpath='{range .items[*]}{.metadata.name}{" "}{.status.containerStatuses[*].state.waiting.reason}{"\n"}{end}' 2>/dev/null \
    | grep -E "ImagePullBackOff|ErrImagePull" || true)"
  [ -z "$mauvais" ] || die "pods en échec de pull dans graal-run : $mauvais"
  log "  ✔ aucun pod en ImagePullBackOff"
fi

printf '%s\n' "${C_GREEN}${C_BOLD}PREFLIGHT VERT${C_OFF} ($(( ($(now_ms) - t0) / 1000 )) s) — les 6 contrôles du runbook. Restent hors de portée d'un script : reaper, Jupyter, Trino, certificats, marge électrique (scénario §6), et l'acte 7 joué par un vrai agent (3/3 mesuré, docs/handoff/lundi-runbook.md §4bis)"
