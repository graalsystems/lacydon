#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Traçage de la réflexion, des ressources et des mandataires par l'agent de GraalVM (chantier natif, ADR 0107 « Natif »).
# Appelé par build-native.sh, depuis son dossier de travail, après la compilation du code AOT et avant native-image.
#
# Pourquoi : lever les MissingReflectionRegistrationError un tour de native-image (10 min) à la fois ne converge pas —
# RESTEasy (client d'administration Keycloak) n'a pas de métadonnées dans le dépôt d'accessibilité, et les routeurs
# fonctionnels de graal échappent à l'inférence de l'AOT de Spring. L'agent observe un VRAI démarrage en mode AOT
# (mêmes variables que l'AOT : une base PostgreSQL), puis les requêtes de la preuve, et écrit ce qui a été touché.
#
# Deux démarrages fusionnés dans native/agent : drapeaux par défaut + doc active, puis doc et facturation coupées (les
# bouchons 501). LIMITE : seul ce qui est exercé est enregistré ; un chemin jamais joué ici peut encore manquer.
#
# La base désignée (SPRING_R2DBC_URL) doit être NEUVE : le premier passage y joue alors toutes les migrations sous
# l'agent. Sur une base déjà migrée, le saut par empreinte (ADR 0103) évitait Liquibase, et le binaire mourait à sa
# première base vide (NoSuchMethodException: liquibase…ConfiguredValueModifierFactory.<init>(), 2026-11-06) ; le premier
# passage force donc aussi skip-when-unchanged=false, qui fait au moins lire tous les changelogs.
# Délai de readiness (AGENT_READY_SECONDS, 2400 s) : sous l'agent, les migrations d'une base neuve dépassent 300 s sur un
# poste chargé (mesuré le 2026-11-07), et 900 s à 8 CPU sur `build` (2026-11-08).
set -euo pipefail
: "${GRAALVM_HOME:?GraalVM 25}"
. "$(dirname "$0")/http.sh"
PORT=${AGENT_PORT:-18090} MGMT=${AGENT_MANAGEMENT_PORT:-18091}
rm -rf native/agent native/agent-*.status && mkdir -p native/agent

run() { # $1 = nom du passage, puis les arguments de l'application
  local name=$1; shift
  SERVER_PORT=$PORT GRAAL_MANAGEMENT_PORT=$MGMT "$GRAALVM_HOME/bin/java" \
    -agentlib:native-image-agent=config-merge-dir=native/agent -Dspring.aot.enabled=true \
    -cp "out/cls:out/res:app/classes:app/lib/*" graal.systems.app.GraalApplication "$@" > "native/agent-$name.log" 2>&1 &
  local pid=$! code=000 deadline=$((SECONDS + ${AGENT_READY_SECONDS:-2400}))
  while [ "$SECONDS" -lt "$deadline" ]; do
    # Pas `kill -0` : un fils mort reste un zombie jusqu'au `wait`, et un zombie répond encore à kill -0.
    if ! alive "$pid"; then
      echo "agent $name : l'application s'est arrêtée (native/agent-$name.log)"; wait "$pid" || true
      tail -n 40 "native/agent-$name.log" >&2; return 1
    fi
    code=$(http_code 127.0.0.1 "$MGMT" /actuator/health/readiness 1)
    [ "$code" = 200 ] && break
    sleep 0.5
  done
  # En CI, le journal meurt avec le workspace du pod : on en imprime la fin (premier run sur `build`, 2026-11-08, muet).
  [ "$code" = 200 ] || { kill "$pid"; echo "agent $name : pas prêt en ${AGENT_READY_SECONDS:-2400} s (dernier code $code)"
    tail -n 40 "native/agent-$name.log" >&2; return 1; }
  # Les requêtes de la preuve : statuts dans native/agent-<passage>.status (un fichier à part : l'application écrit son
  # journal sans O_APPEND et écraserait des lignes ajoutées), relevés, pas vérifiés ici.
  : > "native/agent-$name.status"
  for path in /api/v1/docs /api/v1/docs/ /api/v1/tenants /api/v1/tenants/graal-admin?attribute=realm \
              /api/v1/runtimes /api/v1/invoices /api/v1/edge/keys; do
    printf '%s %s\n' "$(http_code 127.0.0.1 "$PORT" "$path")" "$path" \
      >> "native/agent-$name.status"
  done
  for path in /actuator/health /actuator/health/liveness /actuator/prometheus; do
    http_code 127.0.0.1 "$MGMT" "$path" >/dev/null
  done
  kill -TERM "$pid"; wait "$pid" || true   # l'agent écrit à l'arrêt de la JVM
}

run defaut --graal.system.api-docs.enabled=true --graal.liquibase.skip-when-unchanged=false
# La base NEUVE se vérifie, elle ne se suppose pas : chaque changelog doit avoir tout joué (« Previously run: 0 »).
# Liquibase aligne la valeur (« Previously run:               0 ») : d'où les ` +`.
if grep -qE 'Previously run: +[1-9]' native/agent-defaut.log || ! grep -qE 'Previously run: +0$' native/agent-defaut.log; then
  echo "agent : la base de SPRING_R2DBC_URL n'est pas NEUVE (Liquibase n'a pas tout joué, native/agent-defaut.log)." >&2
  echo "        L'agent n'aurait pas vu les migrations : le binaire mourrait sur une base vide. Créer une base neuve." >&2
  exit 1
fi
run coupe --graal.system.api-docs.enabled=false --graal.billing.domain.enabled=false
echo "agent : $(ls native/agent | paste -sd' ')"
