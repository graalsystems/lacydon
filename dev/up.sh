#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# graal ENTIER sur le poste, en une commande, avec Docker seulement.
#
#   dev/up.sh            dépendances + bootstrap Keycloak + build + démarrage + contrôle
#   dev/up.sh --no-build ne reconstruit pas les images (graal-api:compose, graal-console:compose…)
#   dev/up.sh --down     arrête tout (les volumes restent : bases, realm, objets S3)
#   dev/up.sh --reset    arrête tout ET supprime les volumes (perd bases, realm, S3, secrets dev/.env gardés)
#
# Prérequis : Docker (moteur ≥ 24 avec compose v2 et BuildKit), bash ≥ 4 (macOS : celui de Homebrew),
# curl, jq, openssl.
# Ni JDK, ni Maven, ni Node, ni pnpm, ni helm, ni k3d : l'API, la console et le moteur low-code sont
# COMPILÉS dans leur image (dev/app/*.Dockerfile, lowcode/Dockerfile).
#
# Ce que ça monte (dev/compose.yaml, profil `app`) :
#   Postgres, Keycloak (realm `admin`), SeaweedFS (S3), Mailpit, graal-api, low-code, console,
#   et une passerelle nginx qui joue l'Ingress du chart : http://localhost:${GRAAL_APP_PORT:-8090}.
# Ce que ça NE monte PAS : Kubernetes. Runs, espaces de travail et entrepôts gérés demandent k3d
# (dev/k3d/up.sh) et dev/api-image.sh — voir dev/CLAUDE.md.
#
# Proxy d'entreprise qui intercepte TLS : GRAAL_BUILD_CA_FILE=<PEM de son autorité> dans dev/.env.
# Idempotent : se relance sans dégât ; les secrets déjà dans dev/.env sont réutilisés.
# Sur le poste PARTAGÉ (règle des verrous, dev/CLAUDE.md) : dev/verrou.sh lourd+pile-a 45m -- dev/up.sh
set -euo pipefail
# shellcheck source=lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"

BUILD=1; MODE=up
for arg in "$@"; do
  case "$arg" in
    --no-build) BUILD=0 ;;
    --down) MODE=down ;;
    --reset) MODE=reset ;;
    -h|--help) sed -n '2,22p' "$0"; exit 0 ;;
    *) die "argument inconnu : $arg (voir --help)" ;;
  esac
done

need docker curl jq openssl
docker compose version >/dev/null 2>&1 || die "docker compose v2 introuvable (plugin « docker compose », pas l'ancien docker-compose)"
docker info >/dev/null 2>&1 || die "le démon Docker ne répond pas (Docker Desktop lancé ? utilisateur dans le groupe docker ?)"

app() { compose --profile app "$@"; }

case "$MODE" in
  down)  app down; log "pile arrêtée (volumes conservés)"; exit 0 ;;
  reset) app down -v; log "pile arrêtée, volumes supprimés (dev/.env conservé)"; exit 0 ;;
esac

APP_PORT="$(setting GRAAL_APP_PORT 8090)"
API_PORT="$(setting GRAAL_APP_API_PORT 8080)"
APP_URL="http://localhost:$APP_PORT"

# ── 0. Ports : on refuse plutôt que d'écraser (dev/CLAUDE.md, « Ports ») ─────────────────────────
# Un port déjà tenu par un conteneur de CE projet est normal (relance) ; tenu par autre chose, on
# s'arrête en disant quelle variable de dev/.env le déplace. Test par une connexion TCP de bash
# (`/dev/tcp`), pas par `ss` : absent de bien des postes (et de macOS), il rendait le contrôle muet.
port_libre() { # <port> <variable>
  local port="$1" var="$2"
  # Sur 127.0.0.1, une connexion aboutit ou est refusée aussitôt : pas besoin de `timeout`.
  bash -c "exec 3<>/dev/tcp/127.0.0.1/$port" 2>/dev/null || return 0
  grep -q ":$port->" <<<"$(docker ps --filter label=com.docker.compose.project=graal-dev --format '{{.Ports}}')" && return 0
  die "port $port déjà pris par un autre service du poste — poser $var=<autre port> dans dev/.env (modèle : dev/.env.example)"
}
port_libre "$(setting GRAAL_PG_PORT 5432)" GRAAL_PG_PORT
port_libre "$(setting GRAAL_KC_PORT 8089)" GRAAL_KC_PORT
port_libre "$(setting GRAAL_S3_PORT 8333)" GRAAL_S3_PORT
port_libre "$(setting GRAAL_MAILPIT_UI_PORT 8025)" GRAAL_MAILPIT_UI_PORT
port_libre "$(setting GRAAL_MAILPIT_SMTP_PORT 1025)" GRAAL_MAILPIT_SMTP_PORT
port_libre "$APP_PORT" GRAAL_APP_PORT
port_libre "$API_PORT" GRAAL_APP_API_PORT

# ── 1. Dépendances ────────────────────────────────────────────────────────────────────────────────
log "dépendances (Postgres, Keycloak, SeaweedFS, Mailpit)…"
compose up -d --wait

# ── 2. Keycloak : secrets, mot de passe de platform-admin, origine de la console → dev/.env ──────
# --direct-grants : seed, smoke et MCP prennent un jeton d'utilisateur sans navigateur (DEV SEULEMENT).
"$DEV_DIR/keycloak/bootstrap.sh" --direct-grants

# ── 3. Les deux clés que graal-api exige au démarrage, créées UNE fois ──────────────────────────
# GRAAL_SECRETS_SALT_KEY scelle les secrets des locataires (ADR 0015) : la régénérer rend illisible
# tout ce qui a été scellé. Même règle que dev/api-image.sh, même emplacement : dev/.env.
if [ -z "$(env_get GRAAL_SECRETS_SALT_KEY)" ]; then
  env_set GRAAL_SECRETS_SALT_KEY "$(openssl rand -hex 16)"
  log "sel de chiffrement généré une fois → dev/.env (GRAAL_SECRETS_SALT_KEY)"
fi
if [ -z "$(env_get GRAAL_ALTCHA_HMAC_KEY)" ]; then
  env_set GRAAL_ALTCHA_HMAC_KEY "$(openssl rand -hex 32)"
  log "clé du défi ALTCHA générée une fois → dev/.env (GRAAL_ALTCHA_HMAC_KEY)"
fi

# ── 4. graal : build (premier passage : quelques minutes, puis le cache Maven/pnpm sert) ────────
if [ "$BUILD" -eq 1 ]; then
  # Proxy d'entreprise qui intercepte TLS : son autorité, passée aux builds en secret (dev/compose.yaml,
  # `build_ca`). Une variable d'environnement est plafonnée à 128 Kio sous Linux : l'AC du proxy seule,
  # pas un paquet complet d'autorités (~200 Kio).
  CA_FILE="$(setting GRAAL_BUILD_CA_FILE "")"
  if [ -n "$CA_FILE" ]; then
    [ -r "$CA_FILE" ] || die "GRAAL_BUILD_CA_FILE=$CA_FILE illisible"
    grep -q 'BEGIN CERTIFICATE' "$CA_FILE" || die "GRAAL_BUILD_CA_FILE=$CA_FILE n'est pas un PEM de certificats"
    [ "$(wc -c < "$CA_FILE")" -le 100000 ] \
      || die "GRAAL_BUILD_CA_FILE=$CA_FILE dépasse 100 Ko : n'y mettre que l'autorité du proxy, pas un paquet complet"
    GRAAL_BUILD_CA="$(cat "$CA_FILE")"; export GRAAL_BUILD_CA
    # BuildKit ne hache pas le contenu d'un secret : l'empreinte, elle, invalide la couche de l'autorité.
    GRAAL_BUILD_CA_SHA="$(sha256sum < "$CA_FILE" | cut -d' ' -f1)"; export GRAAL_BUILD_CA_SHA
    log "autorité TLS supplémentaire des builds : $CA_FILE ($(grep -c 'BEGIN CERTIFICATE' "$CA_FILE") certificat(s))"
  fi
  log "construction des images graal-api, graal-lowcode, graal-console (le premier build télécharge les dépendances)…"
  app build
fi
log "démarrage de graal (premier démarrage : migrations Liquibase des 10 schémas)…"
if ! app up -d --wait --wait-timeout 600; then
  app ps -a
  app logs --tail 60 api
  die "graal n'est pas prêt — état des conteneurs et journal de l'API ci-dessus (docker compose -f dev/compose.yaml --profile app logs <service>)"
fi
# `--wait` ne suffit pas quand l'API ou la console sont RECRÉÉES (image reconstruite) : la passerelle,
# elle, n'a pas bougé et reste « healthy » sur ses sondes d'avant, donc `--wait` rend la main pendant
# que les nouveaux conteneurs démarrent (mesuré le 2026-11-04 : contrôle (b) rouge, API prête 20 s plus
# tard). On attend donc ce qu'un utilisateur verrait : la readiness du chart sur le port de l'API (la
# passerelle ne route pas l'actuator) ET la console servie à travers la passerelle.
# La passerelle est redémarrée à chaque passage (nginx, ~1 s) : un changement de dev/app/gateway.conf
# n'est relu qu'au démarrage de nginx, et `up` ne recrée pas un conteneur pour le CONTENU d'un fichier
# monté. Sans ça, un poste qui tire un correctif de la passerelle garde l'ancienne configuration.
app restart gateway >/dev/null
pret() {
  [ "$(curl -s -o /dev/null -w '%{http_code}' --max-time 3 "http://localhost:$API_PORT/actuator/health/readiness" || true)" = 200 ] \
    && grep -qi '<html' <<<"$(curl -sf --max-time 3 "$APP_URL/" || true)"
}
for _ in $(seq 1 150); do pret && break; sleep 2; done
pret || {
  app ps -a
  app logs --tail 40 api
  app logs --tail 20 gateway
  die "API (readiness) ou console (à travers la passerelle) pas prêtes après 300 s — journaux ci-dessus"
}

# ── 5. Contrôles : ce que fait un utilisateur, pas un « up » de conteneur ────────────────────────
# Corps lus dans une variable puis testés : `curl | grep -q` sous `pipefail` échoue au hasard
# (grep sort au premier motif, curl prend un SIGPIPE).
# (a) la console est servie par la passerelle, avec sa configuration d'exécution ;
body="$(curl -sf --max-time 5 "$APP_URL/" || true)"
grep -qi '<html' <<<"$body" || die "la passerelle ne sert pas la console sur $APP_URL/"
body="$(curl -sf --max-time 5 "$APP_URL/env.js" || true)"
grep -qF "oidcBaseUrl: '$(kc_url)'" <<<"$body" || die "env.js de la console ne pointe pas vers $(kc_url)"
# (b) la page de connexion trouve le realm du locataire plateforme (route publique) ;
body="$(curl -sf --max-time 10 "$APP_URL/api/v1/tenants/graal-admin?attribute=realm" || true)"
grep -q admin <<<"$body" \
  || die "GET /api/v1/tenants/graal-admin?attribute=realm ne rend pas le realm « admin » à travers la passerelle"
# (c) un VRAI jeton d'utilisateur (platform-admin) ouvre une route privée à travers la passerelle.
TOKEN="$(user_token admin graal-ui platform-admin "$(env_get PLATFORM_ADMIN_PASSWORD)")"
[ -n "$TOKEN" ] || die "pas de jeton pour admin/platform-admin (dev/keycloak/bootstrap.sh --direct-grants ?)"
code="$(curl -s -o /dev/null -w '%{http_code}' --max-time 10 -H "Authorization: Bearer $TOKEN" \
  -H 'X-Tenant: graal-admin' -H 'Accept: application/vnd.graal.systems.v1.tenant+json' "$APP_URL/api/v1/tenants")"
[ "$code" = 200 ] || die "GET /api/v1/tenants en platform-admin → $code (attendu 200)"
log "ok  console servie, realm résolu, jeton platform-admin accepté (GET /api/v1/tenants → 200)"

cat <<EOF

${C_GREEN}graal est prêt.${C_OFF}
  Console      $APP_URL
  Connexion    utilisateur ${C_BOLD}platform-admin${C_OFF}, mot de passe : grep PLATFORM_ADMIN_PASSWORD dev/.env
  API          http://localhost:$API_PORT/api/v1   (actuator : /actuator/health)
  Keycloak     $(kc_url)/admin   (admin du realm master : KC_ADMIN_USER / KC_ADMIN_PASSWORD, défaut admin/admin)
  Courriels    http://localhost:$(setting GRAAL_MAILPIT_UI_PORT 8025)
  Journaux     docker compose -f dev/compose.yaml --profile app logs -f api
  Contrôles    dev/smoke/smoke.sh http://localhost:$API_PORT
  Arrêt        dev/up.sh --down   ·   repartir de zéro : dev/up.sh --reset
EOF
