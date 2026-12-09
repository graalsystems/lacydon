#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Balayage des drapeaux contre le BINAIRE natif (ADR 0107 « Natif », reprise §3 ligne 2a) : la table
# app/src/test/resources/flags/drapeaux.tsv de FeatureFlagsContractTest, rejouée drapeau par drapeau sur un
# binaire démarré avec `--<drapeau>=false`. Ce que la JVM prouve en contexte, le binaire doit le refaire :
# le drapeau est décidé AU DÉMARRAGE (le contexte AOT, lui, est figé), donc rien ne garantit l'équivalence.
#
# Usage : flags-native.sh <dossier des journaux> -- <lanceur…>
#   Le lanceur démarre le binaire avec SERVER_PORT/GRAAL_MANAGEMENT_PORT reçus et les arguments ajoutés
#   (`exec "$BIN" "$@"`), contre une base DÉJÀ migrée et le Keycloak de dev (le jeton platform-admin vient de
#   `admin/graal-seed`, comme dev/smoke/smoke.sh ; GRAAL_DEV_ENV désigne le dev/.env qui porte son secret).
# Lignes jouées : les opérations sous le jeton machine platform-admin (locataire graal-admin) et, pour CHAQUE drapeau,
# le refus de l'anonyme (401). Les lignes « A » (le harnais les joue avec une utilisatrice de son locataire de test) se
# jouent avec un jeton d'UTILISATEUR platform-admin (grant password sur admin/graal-ui : dev/keycloak/bootstrap.sh
# --direct-grants, PLATFORM_ADMIN_PASSWORD dans GRAAL_DEV_ENV) ; sans lui, sautées et comptées. Les lignes « port »
# (le harnais appelle le port en Java) se lisent dans la décision du démarrage : `… ports en 501 feature_disabled
# {<port>=<fonction>, …}` pour un bouchon GÉNÉRÉ, `Bouchons écrits à la main gardés … {<port>=<fonction>}` pour un
# @RuntimeFlagFallback (RuntimeFlagGate) — le bouchon est posé, sous cette fonction ; l'appel lui-même n'est pas joué.
# Mesuré le 2026-11-08 (pile À SOI, ADR 0107 « Banc complet ») : natif 51 ok / 5 rouges / 0 sautée, A et port
# compris ; la JVM, même jar et même pile : les mêmes 5 rouges (les lignes c7-* ci-dessous).
#
# ⚠️ Cinq lignes visent des lignes que FullContext crée en base (`c7-infra`, `c7-projet-admin`, `c7-locataire-a`) :
# hors du harnais elles rendent 404, 201 ou 200 au lieu de 501 (kubernetes-core, public-ips, baremetal-k8s,
# kubernetes-scheduler, s3-project-blob-storage). Le verdict qui compte est donc la PARITÉ : le même script,
# même base, avec le jar pour lanceur (`java -jar app/target/graal-api.jar "$@"`) ; un écart du natif est une
# ligne verte sur la JVM et rouge ici. Mesuré le 2026-11-07 : natif 40 ok / 7 rouges / 9 sautés ; les 5 lignes
# ci-dessus rouges À L'IDENTIQUE sur la JVM ; les 2 autres (iam.domain, iam.jdbc-iam-storage : le binaire ne
# démarrait pas, mandataire AOP du bouchon de RoleManagerInputPort non déclaré) vertes sur la JVM → corrigées
# (RuntimeFlagIndexAotProcessor#registerStubHints).
set -uo pipefail
LOGS=${1:?dossier des journaux} && shift && [ "${1:-}" = -- ] && shift
[ $# -gt 0 ] || { echo "lanceur manquant" >&2; exit 2; }
HERE="$(cd "$(dirname "$0")" && pwd)"
. "$HERE/http.sh"
. "$HERE/../../../dev/lib/common.sh"
TSV=${FLAGS_TSV:-$HERE/../../app/src/test/resources/flags/drapeaux.tsv}
[ -f "$TSV" ] || { echo "table des drapeaux absente : $TSV" >&2; exit 2; }
export SERVER_PORT=${FLAGS_PORT:-18290} GRAAL_MANAGEMENT_PORT=${FLAGS_MANAGEMENT_PORT:-18291}
READY=${FLAGS_READY_SECONDS:-60}
mkdir -p "$LOGS"
token() { client_credentials_token admin graal-seed "$(env_get GRAAL_SEED_CLIENT_SECRET)"; }
[ -n "$(token)" ] || { echo "aucun jeton platform-admin (GRAAL_DEV_ENV, dev/keycloak/bootstrap.sh)" >&2; exit 2; }
user() { local mdp; mdp="$(env_get PLATFORM_ADMIN_PASSWORD)"; [ -n "$mdp" ] && user_token admin graal-ui platform-admin "$mdp"; }
USER_OK=0; [ -n "$(user)" ] && USER_OK=1

VERTS=0 ROUGES=0 SAUTES=0
observe() { # opération → observation normalisée comme FeatureFlagsContractTest#call
  local op=$1 label method path type body code out tok who=''
  case "$op" in 'A '*) who='A '; op=${op#A } ;; esac
  label=${op%% | *}; method=${label%% *}; path=${label#* }
  IFS='|' read -r _ type body <<<"$op"
  type=$(sed 's/^ *//; s/ *$//' <<<"$type"); body=$(sed 's/^ *//; s/ *$//' <<<"$body")
  if [ -n "$who" ]; then tok=$(user); else tok=$(token); fi
  out="$LOGS/corps.txt"
  local args=(-s -m 30 -o "$out" -w '%{http_code}' -X "$method" -H "Authorization: Bearer $tok" -H 'X-Tenant: graal-admin' -H 'Accept: */*')
  if [ -n "$type" ] && [ "$type" = multipart/form-data ]; then
    args+=(-F "${body%%=*}=${body#*=};type=application/json;filename=${body%%=*}.json")
  elif [ -n "$type" ]; then
    args+=(-H "Content-Type: $type" --data-raw "$body")
  fi
  code=$(curl --noproxy '*' "${args[@]}" "http://127.0.0.1:$SERVER_PORT$path" || true)
  if [ "$code" = 501 ] && grep -q '"feature_disabled"' "$out"; then
    printf '501 %s%s (%s)' "$who" "$label" "$(grep -o '«[^»]*»' "$out" | head -1 | sed 's/^« *//; s/ *»$//')"
  else
    printf 'coupe, %s%s -> %s' "$who" "$label" "${code:-?}"
  fi
}

port_stub() { # port → « 501 port <Simple> (<fonction>) », lu dans la décision du démarrage
  local port=$1 feature
  feature=$(grep -oE "(Décidé au démarrage|Bouchons écrits à la main) .*" "$2" | grep -m1 -oE "[{ ]$port=[^,}]+" | sed 's/^.*=//')
  if [ -n "$feature" ]; then printf '501 port %s (%s)' "${port##*.}" "$feature"; else printf 'coupe, port %s sans bouchon' "${port##*.}"; fi
}

while IFS=$'\t' read -r flag op expected _; do
  case "$flag" in ''|'#'*) continue ;; esac
  case "$op" in 'A '*) [ "$USER_OK" = 1 ] || { SAUTES=$((SAUTES + 1)); printf 'sauté\t%s\tA (pas de jeton utilisateur platform-admin)\n' "$flag"; continue; } ;; esac
  log="$LOGS/$flag.log"
  "$@" "--$flag=false" > "$log" 2>&1 &
  pid=$! t0=$SECONDS ready=0
  while [ $((SECONDS - t0)) -lt "$READY" ] && alive "$pid"; do
    [ "$(http_code 127.0.0.1 "$GRAAL_MANAGEMENT_PORT" /actuator/health/readiness 1)" = 200 ] && { ready=1; break; }
    sleep 0.2
  done
  if [ "$ready" = 1 ]; then
    anon=$(http_code 127.0.0.1 "$SERVER_PORT" /api/v1/tenants)
    if [ "$anon" != 401 ]; then observed="FAILLE securite : anonyme $anon"
    elif [ "${op%% *}" = port ]; then observed=$(port_stub "${op#port }" "$log")
    else observed=$(observe "$op"); fi
  else
    observed="ne demarre pas"
  fi
  kill -TERM "$pid" 2>/dev/null; wait "$pid" 2>/dev/null
  if [ "$observed" = "$expected" ]; then
    VERTS=$((VERTS + 1)); printf 'ok\t%s\t%s\n' "$flag" "$observed"
  else
    ROUGES=$((ROUGES + 1)); printf 'ÉCHEC\t%s\t%s (attendu %s ; %s)\n' "$flag" "$observed" "$expected" "$log"
  fi
done < "$TSV"

echo "DRAPEAUX NATIFS : $VERTS ok, $ROUGES échec(s), $SAUTES sautés (lignes A sans jeton utilisateur)"
exit $((ROUGES > 0))
