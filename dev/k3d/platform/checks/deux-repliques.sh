#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# graal-api à DEUX répliques sur k3d : le run que `deploy/graal/values.yaml` exige avant de passer
# `replicaCount: 2` sur un vrai cluster (dette 23 de backend/CLAUDE.md).
#
#   dev/k3d/platform/up.sh                              # avec api.replicaCount: 2 (values-dev.yaml)
#   dev/k3d/platform/checks/deux-repliques.sh [--sans-demo] [--sans-espace]
#
# D1  deux pods graal-api prêts, PodDisruptionBudget rendu
# D2  un seul leader du watcher des runs (élection par verrou consultatif PostgreSQL)
# D3  aucune coupure pendant un `rollout restart` : sonde continue À TRAVERS l'ingress (le Service
#     répartit sur les deux pods ; un port-forward, lui, colle à un seul pod et mourrait avec lui)
# D4  démo en mode essai (locataire graal-admin, platform-admin joue claire : les outils lisent
#     dev/.env eux-mêmes, aucun mot de passe ne passe par la ligne de commande) : seed appliqué puis
#     `--check`, acte 4 (un run réel), smoke MCP
# D5  espace de travail : ticket ÉCHANGÉ sur une réplique, REJOUÉ sur l'autre → 401 attendu (usage
#     unique partagé). Avant le correctif des nonces en base, ce contrôle est ROUGE : c'est le défaut.
# D6  aucun 503 DATABASE_BUSY ni 504 DATABASE_TIMEOUT (pool R2DBC, 2eb44025) dans les journaux de
#     graal-api depuis le début de D3 — D7 en provoque un VOLONTAIREMENT : D6 est donc compté AVANT
# D8  stockage du locataire plateforme idempotent : second POST /tenants/graal-admin/storage, même
#     secret scellé (empreinte), même bucket, acte 4 toujours vert
# D7  base verrouillée 15 s (ACCESS EXCLUSIVE sur s_system.project) : GET /projects → 503
#     DATABASE_BUSY avec Retry-After, et pas un 500 ni une attente sans fin
#
# Rien n'est publié sur l'hôte : port-forwards éphémères, refermés à la sortie. Contexte k3d-graal seul.
set -euo pipefail
# shellcheck source=../../../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../../../lib/common.sh"
verrou_attendu pile-a
need kubectl
need curl
need uv

K3D_CONTEXT="${K3D_CONTEXT:-k3d-graal}"
NS=graal
DOMAIN="${GRAAL_K3D_DOMAIN:-graal.localhost}"
DEMO=1
ESPACE=1
for arg in "$@"; do
  case "$arg" in
    --sans-demo) DEMO=0 ;;
    --sans-espace) ESPACE=0 ;;
    *) die "option inconnue : $arg" ;;
  esac
done

kx() { kubectl --context "$K3D_CONTEXT" "$@"; }

PIDS="$(mktemp)"
trap '[ -s "$PIDS" ] && xargs -r kill 2>/dev/null < "$PIDS"; rm -f "$PIDS" "${CA_K3D:-}" "${CA_MCP:-}"' EXIT
# Port-forward éphémère (même contrat que `kpf` de dev/smoke/smoke.sh) : rend le port local.
kpf() {
  local target=$1 port=$2 ns=${3:-$NS} lp i
  lp="$(python3 -c 'import socket;s=socket.socket();s.bind(("127.0.0.1",0));print(s.getsockname()[1]);s.close()')"
  # kubectl DIRECTEMENT (pas la fonction `kx`) : `$!` est alors kubectl lui-même, et le trap le tue.
  # Lancer une fonction en arrière-plan crée un sous-shell : `$!` le désigne, le kill épargne kubectl,
  # qui survivait en gardant le descripteur hérité du verrou (8 h d'interblocage, 2026-10-04).
  # `setsid` le détache du groupe ; `9>&-` ferme le descripteur d'un éventuel verrou tenu par fd 9.
  setsid kubectl --context "$K3D_CONTEXT" -n "$ns" port-forward "$target" "$lp:$port" >/dev/null 2>&1 9>&- &
  printf '%s\n' "$!" >> "$PIDS"
  for i in $(seq 1 50); do
    if ( exec 3<>"/dev/tcp/127.0.0.1/$lp" ) 2>/dev/null; then printf '%s' "$lp"; return 0; fi
    sleep 0.2
  done
  return 1
}

VERTS=0
ROUGES=0
ATTENDUS=0
verdict() {
  if [ "$1" = 0 ]; then VERTS=$((VERTS + 1)); printf '%s\n' "${C_GREEN}✔${C_OFF} $2"
  else ROUGES=$((ROUGES + 1)); printf '%s\n' "${C_RED}✘${C_OFF} $2"; fi
}
# Un échec CONNU et NOMMÉ (sa cause, sa dette) : affiché, compté à part, il ne fait pas échouer le run.
attendu() { ATTENDUS=$((ATTENDUS + 1)); printf '%s\n' "◌ $1 — échec ATTENDU : $2"; }

# ── D1 ──────────────────────────────────────────────────────────────────────────────────────────
pods() { kx -n "$NS" get pods -l app=graal-api --field-selector=status.phase=Running \
  -o jsonpath='{range .items[?(@.status.containerStatuses[0].ready==true)]}{.metadata.name}{"\n"}{end}'; }
mapfile -t API_PODS < <(pods)
verdict "$([ "${#API_PODS[@]}" -eq 2 ] && echo 0 || echo 1)" "D1 deux pods graal-api prêts : ${API_PODS[*]:-aucun}"
kx -n "$NS" get pdb graal-api >/dev/null 2>&1
verdict $? "D1 PodDisruptionBudget graal-api rendu"
[ "${#API_PODS[@]}" -eq 2 ] || die "il faut deux répliques prêtes (api.replicaCount: 2, puis dev/k3d/platform/up.sh)"

# ── D2 ──────────────────────────────────────────────────────────────────────────────────────────
# Dernier état journalisé par chaque pod pour l'élection du watcher des runs.
leaders=0
for pod in "${API_PODS[@]}"; do
  last="$(kx -n "$NS" logs "$pod" 2>/dev/null | grep -E 'Élection .*cette réplique (DEVIENT|N.EST PLUS) leader' | tail -1 || true)"
  case "$last" in *DEVIENT*) leaders=$((leaders + 1)) ;; esac
done
verdict "$([ "$leaders" -eq 1 ] && echo 0 || echo 1)" "D2 un seul leader parmi les deux répliques (trouvés : $leaders)"

# Début de la fenêtre où l'on relève les 503/504 de la base dans les journaux (D6).
DEBUT_JOURNAUX="$(date -u +%Y-%m-%dT%H:%M:%SZ)"

# ── D3 ──────────────────────────────────────────────────────────────────────────────────────────
INGRESS_SVC="$(kx get svc -A -l app.kubernetes.io/name=nginx-ingress -o jsonpath='{.items[0].metadata.namespace}/{.items[0].metadata.name}')"
lp_ing="$(kpf "svc/${INGRESS_SVC#*/}" 443 "${INGRESS_SVC%/*}")" || die "port-forward vers l'ingress impossible"
sonde="$(mktemp)"
(
  end=$((SECONDS + 600))
  while [ "$SECONDS" -lt "$end" ] && [ ! -f "$sonde.stop" ]; do
    curl -sk -o /dev/null -w '%{http_code}\n' --max-time 5 --resolve "app.$DOMAIN:$lp_ing:127.0.0.1" \
      "https://app.$DOMAIN:$lp_ing/api/v1/tenants/graal-admin?attribute=realm" >> "$sonde" || echo 000 >> "$sonde"
    sleep 0.25
  done
) &
SONDE_PID=$!
kx -n "$NS" rollout restart deploy/graal-api >/dev/null
kx -n "$NS" rollout status deploy/graal-api --timeout=10m >/dev/null
sleep 5
touch "$sonde.stop"; wait "$SONDE_PID" 2>/dev/null || true
total="$(wc -l < "$sonde")"; ko="$(grep -vc '^200$' "$sonde" || true)"
# `|| true` : sans réponse non 200, grep -v sort en 1 — sous pipefail + set -e, l'affectation
# arrêtait le script EN SILENCE juste quand D3 était parfait (mesuré le 2026-10-03).
codes="$( { grep -v '^200$' "$sonde" || true; } | sort | uniq -c | awk '{printf "%s×%s ", $1, $2}')"
verdict "$([ "$total" -gt 20 ] && [ "$ko" -eq 0 ] && echo 0 || echo 1)" \
  "D3 rollout restart sans coupure : $ko réponse(s) non 200 sur $total sondes à travers l'ingress${codes:+ ($codes)}"
rm -f "$sonde" "$sonde.stop"
mapfile -t API_PODS < <(pods)

# ── Jetons de k3d pour D4 et D5 ─────────────────────────────────────────────────────────────────
# Le seed prend ses jetons au Keycloak de la PILE A (localhost:8089) par défaut : l'API de k3d les
# refuse (401, émetteur attendu https://identity.graal.localhost). On le pointe sur le Keycloak de
# k3d À TRAVERS l'ingress (même port-forward que D3) : `KC_HOSTNAME` fige l'émetteur sans port, et
# *.localhost se résout en local. TLS auto-signé : on fait confiance au certificat PUBLIC de l'hôte
# (tls.crt de son Secret ; la clé n'est jamais lue). Aucun mot de passe ne passe par ici : le seed
# lit dev/.env lui-même.
CA_K3D="$(mktemp)"
kx -n "$NS" get secret graal-identity-certificate-secret -o jsonpath='{.data.tls\.crt}' | base64 -d > "$CA_K3D"
export KEYCLOAK_URL="https://identity.$DOMAIN:$lp_ing" SSL_CERT_FILE="$CA_K3D"

# ── D4 ──────────────────────────────────────────────────────────────────────────────────────────
if [ "$DEMO" = 1 ]; then
  lp_api="$(kpf svc/graal-api-svc 80)" || die "port-forward vers graal-api-svc impossible"
  API="http://127.0.0.1:$lp_api"
  # --sans-env : JAMAIS dans le dev/.env de la pile A (l'agent MCP de k3d y remplaçait le sien).
  # --in-cluster : graal-api tourne DANS k3d, l'infrastructure ce-cluster est en mode in-cluster.
  # --ouvrir-grant : sur ce Keycloak JETABLE seulement, le grant password de graal-ui, que le seed
  # emploie pour agir en utilisateur (comme `dev/keycloak/bootstrap.sh --direct-grants` sur la pile A).
  # Sous `set -e`, un sous-shell en échec ARRÊTAIT le script avant son verdict (D4 rouge → ni MCP
  # ni D5 joués) : chaque contrôle recueille son code dans `rc`.
  ( cd "$REPO_ROOT/dev/seed" && uv run --quiet python seed.py --api "$API" --tenant graal-admin --sans-donnees \
      --ouvrir-grant --sans-env --in-cluster >/dev/null 2>&1 ) || true
  rc=0; ( cd "$REPO_ROOT/dev/seed" && uv run --quiet python seed.py --api "$API" --tenant graal-admin --sans-donnees --sans-env --in-cluster --check ) || rc=$?
  verdict "$rc" "D4 seed --check (mode essai, graal-admin)"
  rc=0; ( cd "$REPO_ROOT/dev/seed" && uv run --quiet python acte4.py --api "$API" --tenant graal-admin ) || rc=$?
  stockage=""
  [ "$rc" = 0 ] || stockage="$(cd "$REPO_ROOT/dev/seed" && uv run --quiet python \
      "$REPO_ROOT/dev/k3d/platform/checks/stockage_bibliotheques.py" --api "$API" 2>/dev/null | tail -1)" || true
  if [ "$rc" != 0 ] && [ "$stockage" = "sans-stockage" ]; then
    attendu "D4 acte 4 : un run réel lancé et terminé" \
      "graal-admin n'a pas de stockage de bibliothèques sur k3d (GET /libraries → 400 TENANT_CONFIGURATION_ERROR), le code du job n'est pas rattaché ; dette backend : reprovisionner le stockage d'un locataire existant"
  else
    verdict "$rc" "D4 acte 4 : un run réel lancé et terminé${stockage:+ (stockage : $stockage)}"
  fi
  # Le MCP n'accepte que les noms déclarés (GRAAL_MCP_ALLOWED_HOSTS, anti-DNS-rebinding) : on passe par
  # l'ingress avec son hôte, comme un client réel, et Node fait confiance au tls.crt public de l'hôte.
  CA_MCP="$(mktemp)"
  kx -n "$NS" get secret graal-mcp-certificate-secret -o jsonpath='{.data.tls\.crt}' | base64 -d > "$CA_MCP"
  # Le MCP du chart exige un jeton porteur (GRAAL_MCP_REQUIRE_BEARER=1) ; pour graal-admin, c'est
  # le jeton machine du client graal-seed, obtenu par le seed (jamais affiché, jamais écrit).
  mcp_jeton="$(cd "$REPO_ROOT/dev/seed" && uv run --quiet python -c '
from graal_seed import config
from graal_seed.etapes import Options, construire
ctx = construire(config.charger(__import__("sys").argv[1], "graal-admin", None), Options(), lambda _m: None)
print(ctx.api_seed._jeton())' "$API")" || mcp_jeton=""   # sans jeton, le smoke échoue : son verdict le dira
  rc=0; ( cd "$REPO_ROOT/web/apps/mcp" && GRAAL_MCP_URL="https://mcp.$DOMAIN:$lp_ing/mcp" GRAAL_MCP_TENANT=graal-admin \
      NODE_EXTRA_CA_CERTS="$CA_MCP" GRAAL_MCP_BEARER="$mcp_jeton" node scripts/smoke.ts ) || rc=$?
  verdict "$rc" "D4 MCP : list_projects répond avec le compte de l'agent"
fi

# ── D8 ──────────────────────────────────────────────────────────────────────────────────────────
# Le stockage du locataire plateforme (POST /tenants/<id>/storage, 9e27385b ; posé par le seed en
# mode essai) se rappelle sans casse : second appel accepté, MÊME bucket, acte 4 toujours vert.
# L'empreinte du secret SCELLÉ (SHA-256 de la valeur en base k3d, jamais le clair) est donnée pour
# information : le scellement tire un nonce à chaque fois, un chiffré différent ne dit donc PAS que le
# secret a changé. Sur k3d (SeaweedFS), l'adaptateur Minio retombe sur les identifiants d'administration :
# le clair est le même. Sur un vrai MinIO, chaque appel régénère le secret (randomSecret + addUser).
if [ "$DEMO" = 1 ]; then
  empreinte() { kx -n "$NS" exec graal-postgres-cluster-0 -c postgres -- psql -U postgres -d graal -At -c \
    "select encode(sha256(convert_to(coalesce(metadata::json->>'libraries-blob-storage-access-id','')||'|'||coalesce(metadata::json->>'libraries-blob-storage-access-secret',''),'UTF8')),'hex') from s_tenant.tenant where id='graal-admin'" 2>/dev/null; }
  avant="$(empreinte)"
  rc=0; bucket="$(cd "$REPO_ROOT/dev/seed" && uv run --quiet python "$REPO_ROOT/dev/k3d/platform/checks/stockage_rappel.py" \
      --api "$API" 2>/dev/null | tail -1)" || rc=$?
  apres="$(empreinte)"
  [ "$rc" = 0 ] && [ "$bucket" = "graal-admin-libraries" ] || rc=1
  verdict "$rc" "D8 second POST /tenants/graal-admin/storage accepté, même bucket ($bucket) — chiffré ${avant:0:8}… → ${apres:0:8}… (rescellé)"
  rc=0; ( cd "$REPO_ROOT/dev/seed" && uv run --quiet python acte4.py --api "$API" --tenant graal-admin ) || rc=$?
  verdict "$rc" "D8 acte 4 après le second appel : run réel toujours vert"
fi

# ── D5 ──────────────────────────────────────────────────────────────────────────────────────────
if [ "$ESPACE" = 1 ]; then
  lp_a="$(kpf "pod/${API_PODS[0]}" 8080)" || die "port-forward vers ${API_PODS[0]} impossible"
  lp_b="$(kpf "pod/${API_PODS[1]}" 8080)" || die "port-forward vers ${API_PODS[1]} impossible"
  rc=0; ( cd "$REPO_ROOT/dev/seed" && uv run --quiet python "$REPO_ROOT/dev/k3d/platform/checks/espace_deux_repliques.py" \
      --replique-a "http://127.0.0.1:$lp_a" --replique-b "http://127.0.0.1:$lp_b" --domaine "$DOMAIN" ) || rc=$?
  verdict "$rc" "D5 espace de travail : ticket à usage unique sur les DEUX répliques"
fi

# ── D6 ──────────────────────────────────────────────────────────────────────────────────────────
# Base saturée ou lente pendant D3–D5 : le pool R2DBC (2eb44025) rend 503 DATABASE_BUSY (attente
# d'une connexion > 5 s, lock_timeout) ou 504 DATABASE_TIMEOUT (statement_timeout). Journaux des
# pods ACTUELS depuis le début de D3 (ceux remplacés par le rollout de D3 sont perdus ; leurs 503
# éventuels se voient dans les codes de la sonde D3).
busy=0
for pod in $(pods); do
  n="$(kx -n "$NS" logs "$pod" --since-time="$DEBUT_JOURNAUX" 2>/dev/null \
       | grep -c -E 'DATABASE_BUSY|DATABASE_TIMEOUT|Connection acquisition timed out' || true)"
  busy=$((busy + n))
done
verdict "$([ "$busy" -eq 0 ] && echo 0 || echo 1)" "D6 aucune base saturée ni lente dans les journaux depuis D3 ($busy ligne(s) DATABASE_BUSY/DATABASE_TIMEOUT)"

# ── D7 ──────────────────────────────────────────────────────────────────────────────────────────
# Une base OCCUPÉE se dit en 503 nommé, pas en 500 ni en attente sans fin (2eb44025) : une session
# psql tient `s_system.project` en ACCESS EXCLUSIVE 15 s ; pendant ce temps GET /projects doit
# rendre 503 DATABASE_BUSY avec Retry-After (lock_timeout 5 s). Hors D3 : le verrou ne coupe pas
# le reste de l'API, mais on ne mélange pas les mesures.
if [ "$DEMO" = 1 ]; then
  kx -n "$NS" exec graal-postgres-cluster-0 -c postgres -- psql -U postgres -d graal -qAt \
    -c "begin; lock table s_system.project in access exclusive mode; select pg_sleep(15); commit;" >/dev/null 2>&1 &
  VERROU_PID=$!
  sleep 2
  rc=0; d7="$(cd "$REPO_ROOT/dev/seed" && uv run --quiet python "$REPO_ROOT/dev/k3d/platform/checks/base_occupee.py" \
      --api "$API" 2>&1 | tail -1)" || rc=$?
  wait "$VERROU_PID" 2>/dev/null || true
  verdict "$rc" "D7 base verrouillée : GET /projects → 503 DATABASE_BUSY avec Retry-After ($d7)"
fi

printf '\n%s verts, %s rouges, %s attendu(s)\n' "$VERTS" "$ROUGES" "$ATTENDUS"
[ "$ROUGES" -eq 0 ]
