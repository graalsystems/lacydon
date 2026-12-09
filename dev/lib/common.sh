# SPDX-License-Identifier: Apache-2.0
# shellcheck shell=bash
# shellcheck disable=SC2034  # constantes et codes couleur consommés par les scripts qui sourcent ce fichier
# Fonctions partagées des scripts de dev/ (à sourcer, pas à exécuter).
# Source de vérité des valeurs non secrètes : `docker compose config` (compose.yaml + dev/.env).
# Secrets générés (bootstrap Keycloak) : dev/.env, lu clé par clé (jamais sourcé).

DEV_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
REPO_ROOT="$(cd "$DEV_DIR/.." && pwd)"
COMPOSE_FILE="$DEV_DIR/compose.yaml"
# ┌─ `dev/.env` VIT DANS LE CLONE PRINCIPAL, PAS DANS UN WORKTREE ─────────────────────────────┐
# │ Il est gitignoré : un `git worktree add` n'en emporte donc aucune copie, et tout script    │
# │ lancé depuis un worktree croit que les secrets n'existent pas. Symptôme mesuré le          │
# │ 2026-09-26 : « GRAAL_INTERNAL_CLIENT_SECRET absent de dev/.env → dev/keycloak/bootstrap.sh »│
# │ alors que le secret est là, à côté — et rejouer le bootstrap depuis le worktree aurait     │
# │ ROTATÉ les secrets sous les pieds des autres chantiers.                                     │
# │                                                                                              │
# │ On retombe donc sur le `dev/.env` du clone principal quand celui du worktree n'existe pas.  │
# │ `GRAAL_DEV_ENV` force le chemin pour qui veut un environnement à lui.                        │
# └──────────────────────────────────────────────────────────────────────────────────────────────┘
ENV_FILE="${GRAAL_DEV_ENV:-$DEV_DIR/.env}"
if [ ! -f "$ENV_FILE" ] && [ -z "${GRAAL_DEV_ENV:-}" ]; then
  _principal="$(git -C "$DEV_DIR" rev-parse --path-format=absolute --git-common-dir 2>/dev/null)"
  _principal="${_principal%/.git}"
  if [ -n "$_principal" ] && [ -f "$_principal/dev/.env" ]; then
    ENV_FILE="$_principal/dev/.env"
  fi
fi
# ┌─ LE PROFIL DE L'EXPLOITANT VIT DANS SON DÉPÔT DE DÉPLOIEMENT (2026-12-06) ─────────────────┐
# │ `deploy/<chart>/values-{dev,prod,demo-source}.yaml` et l'enrôlement ArgoCD ne sont plus     │
# │ dans ce dépôt : `GRAAL_EXPLOITANT_DIR`, par défaut `../lacydon-deploy` à côté du clone (ou   │
# │ à côté du clone principal, depuis un worktree), même arborescence `deploy/<chart>/…`.        │
# └──────────────────────────────────────────────────────────────────────────────────────────────┘
EXPLOITANT_DIR="${GRAAL_EXPLOITANT_DIR:-$REPO_ROOT/../lacydon-deploy}"
if [ ! -d "$EXPLOITANT_DIR" ] && [ -z "${GRAAL_EXPLOITANT_DIR:-}" ]; then
  _principal="$(git -C "$DEV_DIR" rev-parse --path-format=absolute --git-common-dir 2>/dev/null)"
  _principal="${_principal%/.git}"
  if [ -n "$_principal" ] && [ -d "$_principal/../lacydon-deploy" ]; then
    EXPLOITANT_DIR="$_principal/../lacydon-deploy"
  fi
fi
EXPLOITANT_DIR="$(cd "$EXPLOITANT_DIR" 2>/dev/null && pwd || printf '%s' "$EXPLOITANT_DIR")"
export GRAAL_EXPLOITANT_DIR="$EXPLOITANT_DIR"
K3D_CLUSTER="graal"
K3D_CONTEXT="k3d-graal"

if [ -t 1 ] && [ -z "${NO_COLOR:-}" ]; then
  C_RED=$'\033[31m'; C_GREEN=$'\033[32m'; C_YELLOW=$'\033[33m'; C_DIM=$'\033[2m'; C_BOLD=$'\033[1m'; C_OFF=$'\033[0m'
else
  C_RED=""; C_GREEN=""; C_YELLOW=""; C_DIM=""; C_BOLD=""; C_OFF=""
fi

log()  { printf '%s\n' "${C_DIM}[$(basename "$0")]${C_OFF} $*" >&2; }
warn() { printf '%s\n' "${C_YELLOW}[$(basename "$0")] ATTENTION :${C_OFF} $*" >&2; }
die()  { printf '%s\n' "${C_RED}[$(basename "$0")] ÉCHEC :${C_OFF} $*" >&2; exit 1; }

# Chemin d'un fichier du profil de l'exploitant : `exploitant_values <chart> <fichier>`.
# Absent → message et code 1 ; l'appelant écrit `X="$(exploitant_values graal values-dev.yaml)" || exit 1`.
exploitant_values() {
  local f="$EXPLOITANT_DIR/deploy/$1/$2"
  if [ ! -f "$f" ]; then
    printf '%s\n' "${C_RED}[$(basename "$0")] ÉCHEC :${C_OFF} profil de l'exploitant introuvable : $f (GRAAL_EXPLOITANT_DIR, par défaut ../lacydon-deploy à côté du clone)" >&2
    return 1
  fi
  printf '%s\n' "$f"
}

# Verrous du poste partagé (dev/verrou.sh, règle du 2026-10-04) : un script qui en exige un
# AVERTIT s'il tourne sans — il ne le reprend jamais lui-même (un enfant qui reprend le verrou de
# son parent l'attendrait pour toujours).
#   verrou_attendu lourd    # verify Maven, docker build
#   verrou_attendu pile-a   # seed, up.sh, contrôles qui lisent ou modifient la pile A ou k3d
verrou_attendu() {
  case "$1" in
    lourd) [ "${GRAAL_VERROU_LOURD:-}" = 1 ] || warn "sans le verrou lourd — lancer par : dev/verrou.sh lourd <durée> -- $0 …" ;;
    pile-a) [ "${GRAAL_VERROU_PILE_A:-}" = 1 ] || warn "sans le verrou pile-a — lancer par : dev/verrou.sh pile-a <durée> -- $0 …" ;;
  esac
}
need() { local c; for c in "$@"; do command -v "$c" >/dev/null 2>&1 || die "commande requise introuvable : $c"; done; }

compose() { docker compose -f "$COMPOSE_FILE" "$@"; }

# Config compose résolue (défauts + dev/.env), mise en cache pour la durée du script.
# Appeler compose_load une fois dans le shell principal : les $(cfg …) tournent en sous-shell
# et ne peuvent pas remplir le cache eux-mêmes.
_COMPOSE_JSON=""
compose_load() { _COMPOSE_JSON="$(compose config --format json)" || die "docker compose config a échoué"; }
compose_json() {
  if [ -z "$_COMPOSE_JSON" ]; then
    _COMPOSE_JSON="$(compose config --format json)" || die "docker compose config a échoué"
  fi
  printf '%s' "$_COMPOSE_JSON"
}
# cfg <expression jq>  ex. cfg '.services.keycloak.environment.KC_HOSTNAME'
cfg() { compose_json | jq -er "$1" || die "valeur absente de la config compose : $1"; }
# published_port <service> <port conteneur>
published_port() { cfg ".services.\"$1\".ports[] | select(.target == $2) | .published"; }

# dev/.env : lecture/écriture clé par clé (valeurs simples, sans espace ni guillemet).
env_get() {
  [ -f "$ENV_FILE" ] || return 0
  sed -n "s/^$1=//p" "$ENV_FILE" | tail -n 1
}
env_set() {
  local key=$1 value=$2 tmp
  [[ "$value" =~ ^[A-Za-z0-9._:/@+=,-]*$ ]] || die "valeur non supportée pour $key (caractères permis : A-Z a-z 0-9 . _ : / @ + = , -)"
  if [ ! -f "$ENV_FILE" ]; then
    ( umask 077; printf '# dev/.env : valeurs LOCALES (gitignoré). Modèle : dev/.env.example.\n' > "$ENV_FILE" )
  fi
  tmp="$(mktemp "$ENV_FILE.XXXXXX")"
  if grep -q "^$key=" "$ENV_FILE"; then
    awk -v k="$key" -v v="$value" 'index($0, k "=") == 1 { print k "=" v; next } { print }' "$ENV_FILE" > "$tmp"
  else
    cat "$ENV_FILE" > "$tmp"
    printf '%s=%s\n' "$key" "$value" >> "$tmp"
  fi
  chmod 600 "$tmp"
  # ⚠️ `mv` REMPLAÇAIT un lien symbolique par un fichier : un worktree qui pointe `dev/.env` vers
  # celui du clone principal (la consigne des chantiers parallèles) recevait une COPIE, et les clés
  # ajoutées n'arrivaient jamais dans le fichier partagé — mesuré le 2026-09-30 avec les clés TRINO_*
  # de `platform/up.sh`. On écrit donc À TRAVERS le lien (`cat >`), sa cible garde ses droits.
  if [ -L "$ENV_FILE" ]; then
    cat "$tmp" > "$ENV_FILE" && rm -f "$tmp"
  else
    mv "$tmp" "$ENV_FILE"
  fi
}

# URL de base Keycloak telle que vue par l'hôte ET par Keycloak lui-même (même port dedans/dehors).
kc_url() { cfg '.services.keycloak.environment.KC_HOSTNAME'; }

# Mêmes services vus depuis un pod du cluster k3d : k3d injecte host.k3d.internal dans CoreDNS.
kc_url_internal() { printf 'http://host.k3d.internal:%s' "$(published_port keycloak "$(cfg '.services.keycloak.environment.KC_HTTP_PORT')")"; }
s3_url_internal() { printf 'http://host.k3d.internal:%s' "$(published_port seaweedfs 8333)"; }

# host_gateway_ip <réseau> : l'IP qui, depuis un conteneur de <réseau>, joint les ports publiés de
# l'hôte. Docker Linux : la passerelle du réseau. Docker Desktop (constaté le 2026-10-21, 27.5.1
# sous WSL) : la passerelle (172.x.0.1) ne relaie PAS les ports publiés ; seule l'IP de
# `host-gateway` (192.168.65.254) le fait — l'init-container prepare-s3 d'un run expirait sur S3.
host_gateway_ip() {
  local net="$1"
  if [ "$(docker info --format '{{.OperatingSystem}}' 2>/dev/null)" = "Docker Desktop" ]; then
    docker image inspect busybox:1.37.0 >/dev/null 2>&1 || docker pull -q busybox:1.37.0 >/dev/null
    docker run --rm --network "$net" --add-host graal-hote:host-gateway busybox:1.37.0 \
      awk '$2=="graal-hote"{print $1; exit}' /etc/hosts
  else
    docker network inspect "$net" -f '{{(index .IPAM.Config 0).Gateway}}'
  fi
}

# setting <clé> <défaut> : variable d'environnement explicite > dev/.env > défaut.
setting() { local v="${!1:-}"; [ -n "$v" ] || v="$(env_get "$1")"; printf '%s' "${v:-$2}"; }

# Registre d'images local de k3d et image des pods de contrôle : un seul défaut pour up.sh et smoke.sh.
registry_port() { setting GRAAL_REGISTRY_PORT 5111; }
CHECK_IMAGE_SRC="busybox:1.37.0"
check_image() { printf 'localhost:%s/%s' "$(registry_port)" "$CHECK_IMAGE_SRC"; }

# Horodatage en millisecondes. `date +%s%3N` n'est pas portable : uutils-coreutils (Rust, défaut de
# certaines distributions et de WSL) ignore la précision et rend des nanosecondes. On part de %s%N
# et on coupe, avec un repli à la seconde si %N n'est pas géré du tout.
now_ms() {
  local t
  t="$(date +%s%N 2>/dev/null)"
  case "$t" in
    "" | *[!0-9]*) printf '%s' "$(( $(date +%s) * 1000 ))" ;;
    *) printf '%s' "$(( 10#${t:0:${#t}-6} ))" ;;
  esac
}

# jwt_payload <jeton>  → JSON du payload (sans vérification de signature : diagnostic uniquement).
jwt_payload() {
  local p
  p="$(printf '%s' "$1" | cut -d. -f2 | tr '_-' '/+')"
  case $(( ${#p} % 4 )) in 2) p="$p==";; 3) p="$p=";; esac
  printf '%s' "$p" | base64 -d 2>/dev/null
}

# user_token <realm> <client_id> <username> <password>  → access_token d'UTILISATEUR (vide si échec)
# Grant `password` : n'existe que si le client l'autorise (dev/keycloak/bootstrap.sh --direct-grants
# pour `admin/graal-ui` ; GRAAL_KEYCLOAK_UI_DIRECT_ACCESS_GRANTS=true côté API pour les realms tenants).
# Le mot de passe passe par stdin, jamais dans la liste des processus.
user_token() {
  printf '%s' "$4" | curl -sS --max-time 10 -X POST "$(kc_url)/realms/$1/protocol/openid-connect/token" \
    --data-urlencode grant_type=password \
    --data-urlencode "client_id=$2" \
    --data-urlencode "username=$3" \
    --data-urlencode "password@-" | jq -r '.access_token // empty'
}

# client_credentials_token <realm> <client_id> <client_secret>  → access_token (vide si échec)
# Le secret passe par stdin (pas dans la liste des processus).
client_credentials_token() {
  printf '%s' "$3" | curl -sS --max-time 10 -X POST "$(kc_url)/realms/$1/protocol/openid-connect/token" \
    --data-urlencode grant_type=client_credentials \
    --data-urlencode "client_id=$2" \
    --data-urlencode "client_secret@-" | jq -r '.access_token // empty'
}

# ── Le kubeconfig du ServiceAccount graal-api, et pourquoi il se réécrit souvent ──────────────
# `graal-api` tourne HORS du cluster dans la topologie locale : il pilote `graal-run` avec un
# jeton de SA, pas avec un jeton projeté. Ce jeton est lié à l'UID du ServiceAccount.
#
# ⚠️ TOUT REDÉPLOIEMENT DU CHART `graal` RECRÉE CE ServiceAccount, avec un AUTRE uid — donc
# invalide le jeton. Vrai pour `helm upgrade --install` (dev/k3d/platform/up.sh) comme pour un
# sync ArgoCD (dev/k3d/argocd-test.sh). Symptôme, mesuré le 2026-09-26 : les contrôles I8 et P7
# du smoke tombent sur « création du pod refusée (jeton graal-api expiré ?) » alors que le Role
# et le RoleBinding sont intacts.
#
# ⚠️ ET CE N'EST PAS TOUT : le seed copie ce kubeconfig, en base64, DANS l'infrastructure
# `ce-cluster` du locataire de démonstration. Régénérer le fichier ne suffit donc pas — il faut
# aussi recréer l'infrastructure, sinon `POST /jobs/{id}/runs` rend 500 avec le jeton périmé
# stocké en base. C'est la raison pour laquelle `dev/seed/seed.py --etapes infrastructure`
# existe.
#
# ⚠️ ÉCRIT EN BLOC, UNE LIGNE PAR CLÉ — jamais `cluster: {server: …}`. `dev/smoke/smoke.sh`
# réécrit l'adresse du serveur avant de ranger ce kubeconfig dans l'infrastructure, par un
# `sed "s|^\( *server: \).*|…|"`. En style flow, AUCUNE ligne ne commence par `server: `, le sed
# ne matche pas, l'infrastructure part avec l'adresse de l'HÔTE, et le conteneur graal-api
# compose vers 127.0.0.1:6550 — c'est-à-dire lui-même. Symptôme : `POST /jobs/{id}/runs` rend
# 500 après un timeout (`InterruptedIOException` dans `CreateOnlyResourceOperation.create`),
# mesuré le 2026-09-26 en introduisant exactement ce défaut ici.
#
#   write_sa_kubeconfig_lib <contexte> <chemin>
write_sa_kubeconfig_lib() {
  local ctx="$1" out="$2" token server ca
  token="$(kubectl --context "$ctx" -n graal create token graal-api --duration=720h 2>/dev/null)" || return 1
  server="$(kubectl --context "$ctx" config view --minify -o jsonpath='{.clusters[0].cluster.server}')"
  ca="$(kubectl --context "$ctx" config view --minify --raw -o jsonpath='{.clusters[0].cluster.certificate-authority-data}')"
  [ -n "$token" ] && [ -n "$server" ] && [ -n "$ca" ] || return 1
  ( umask 077
    cat > "$out" <<EOF
# Jeton du SA graal:graal-api (30 j), droits = Role graal-scheduler sur graal-run. Gitignore.
# Reecrit par write_sa_kubeconfig_lib() de dev/lib/common.sh : tout redeploiement du chart
# recree le ServiceAccount et perime l'ancien jeton. Penser aussi a recreer l'infrastructure
# du seed, qui en porte une COPIE en base64.
# UNE LIGNE PAR CLE, jamais de mapping en flow : dev/smoke/smoke.sh reecrit le serveur par un
# sed ancre sur une ligne qui commence par "server: ". Voir le bandeau de la fonction.
apiVersion: v1
kind: Config
clusters:
  - name: $ctx
    cluster:
      server: $server
      certificate-authority-data: $ca
users:
  - name: graal-api
    user:
      token: $token
contexts:
  - name: $ctx-graal-api
    context:
      cluster: $ctx
      user: graal-api
      namespace: graal-run
current-context: $ctx-graal-api
EOF
  )
}
