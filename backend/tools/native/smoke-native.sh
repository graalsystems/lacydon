#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke du BINAIRE natif (ADR 0103, condition 3 ; ADR 0107 « Natif ») : deux démarrages sur une base PostgreSQL NEUVE,
# chaque attendu VÉRIFIÉ (trace-agent.sh, lui, relève des statuts sans les juger). Code de sortie ≠ 0 au premier rouge.
#
# Usage : smoke-native.sh <binaire> <dossier des journaux>
# Environnement : celui du démarrage de graal-api (SPRING_R2DBC_URL d'une base NEUVE, secrets JETABLES, Keycloak
# injoignable accepté), comme pour trace-agent.sh. Ports : SMOKE_PORT (18190) et SMOKE_MANAGEMENT_PORT (18191) —
# DISTINCTS : le contexte de gestion est gravé enfant à l'AOT, un port commun fait refuser le démarrage.
#
# Ce que ce smoke NE prouve PAS : une route authentifiée (pas de Keycloak ; dev/smoke/smoke.sh contre le binaire l'a
# fait à la main le 2026-11-07), l'appel d'un bouchon 501 de port, le client Kubernetes. Ce n'est pas la suite de
# contexte : c'est le plancher qu'une CI peut tenir sans Keycloak.
set -uo pipefail
BIN=${1:?binaire natif} LOGS=${2:?dossier des journaux}
. "$(dirname "$0")/http.sh"
PORT=${SMOKE_PORT:-18190} MGMT=${SMOKE_MANAGEMENT_PORT:-18191} READY=${SMOKE_READY_SECONDS:-60}
mkdir -p "$LOGS"
ROUGES=0
ok() { printf 'ok\t%s\t%s\n' "$1" "$2"; }
ko() { printf 'ÉCHEC\t%s\t%s\n' "$1" "$2"; ROUGES=$((ROUGES + 1)); }
expect() { # id attendu obtenu détail
  if [ "$2" = "$3" ]; then ok "$1" "$4 → $3"; else ko "$1" "$4 → $3 (attendu $2)"; fi
}

PID=""
start() { # nom, puis les arguments du binaire ; pose PID, rend 1 si pas prêt
  local name=$1; shift
  SERVER_PORT=$PORT GRAAL_MANAGEMENT_PORT=$MGMT "$BIN" "$@" > "$LOGS/$name.log" 2>&1 &
  PID=$!
  local t0=$SECONDS code=000
  while [ $((SECONDS - t0)) -lt "$READY" ]; do
    alive "$PID" || { ko "$name.demarrage" "arrêté avant d'être prêt ($LOGS/$name.log)"; wait "$PID"; return 1; }
    code=$(http_code 127.0.0.1 "$MGMT" /actuator/health/readiness 1)
    [ "$code" = 200 ] && { ok "$name.demarrage" "prêt en $((SECONDS - t0)) s"; return 0; }
    sleep 0.2
  done
  ko "$name.demarrage" "pas prêt en $READY s (dernier code $code)"; kill -KILL "$PID"; wait "$PID"; return 1
}
stop() { # nom
  kill -TERM "$PID"; wait "$PID"; local rc=$?
  # 143 = 128 + SIGTERM : un arrêt propre sur signal, comme la JVM.
  if [ "$rc" = 0 ] || [ "$rc" = 143 ]; then ok "$1.arret" "SIGTERM → $rc"; else ko "$1.arret" "SIGTERM → $rc"; fi
}

# 1. Base neuve, drapeaux par défaut + doc activée : le binaire joue TOUTES les migrations.
if start defaut --graal.system.api-docs.enabled=true; then
  L="$LOGS/defaut.log"
  if grep -qE 'Previously run: +[1-9]' "$L" || ! grep -qE 'Previously run: +0$' "$L"; then
    ko defaut.migrations "la base n'était pas neuve, ou Liquibase n'a pas tourné ($L)"
  else
    ok defaut.migrations "$(grep -cE 'Previously run: +0$' "$L") changelogs joués sur base neuve"
  fi
  if grep -qE 'Décidé au démarrage .* 0 ports en 501' "$L"; then ok defaut.drapeaux "0 port en 501"; else ko defaut.drapeaux "ligne « Décidé au démarrage … 0 ports en 501 » absente"; fi
  expect defaut.anonyme 401 "$(http_code 127.0.0.1 "$PORT" /api/v1/tenants)" "GET /api/v1/tenants sans jeton"
  expect defaut.realm 200 "$(http_code 127.0.0.1 "$PORT" '/api/v1/tenants/graal-admin?attribute=realm')" "GET /tenants/graal-admin?attribute=realm"
  expect defaut.doc 200 "$(http_code 127.0.0.1 "$PORT" /api/v1/docs)" "GET /api/v1/docs, doc activée"
  expect defaut.prometheus 200 "$(http_code 127.0.0.1 "$MGMT" /actuator/prometheus)" "GET /actuator/prometheus (port de gestion)"
  expect defaut.actuator-api 401 "$(http_code 127.0.0.1 "$PORT" /actuator/prometheus)" "GET /actuator/prometheus (port de l'API)"
  stop defaut
fi

# 2. Même base (déjà migrée : saut par empreinte), doc et facturation coupées AU DÉMARRAGE : les bouchons 501.
if start coupe --graal.system.api-docs.enabled=false --graal.billing.domain.enabled=false; then
  L="$LOGS/coupe.log"
  n=$(grep -oE 'Décidé au démarrage .* ([0-9]+) ports en 501' "$L" | grep -oE '[0-9]+ ports en 501' | grep -oE '^[0-9]+')
  if [ -n "$n" ] && [ "$n" -gt 0 ]; then ok coupe.bouchons "$n ports en 501 (mandataires JDK créés en natif)"; else ko coupe.bouchons "aucun port en 501 ($L)"; fi
  expect coupe.doc 501 "$(http_code 127.0.0.1 "$PORT" /api/v1/docs)" "GET /api/v1/docs, doc coupée"
  if http_body 127.0.0.1 "$PORT" /api/v1/docs | grep -q feature_disabled; then ok coupe.corps "feature_disabled"; else ko coupe.corps "corps sans feature_disabled"; fi
  expect coupe.anonyme 401 "$(http_code 127.0.0.1 "$PORT" /api/v1/tenants)" "GET /api/v1/tenants sans jeton"
  stop coupe
fi

if [ "$ROUGES" -eq 0 ]; then echo "SMOKE NATIF VERT"; else echo "SMOKE NATIF ROUGE : $ROUGES échec(s)"; fi
exit $((ROUGES > 0))
