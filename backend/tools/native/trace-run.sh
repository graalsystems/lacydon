#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Trace sous l'agent de GraalVM un démarrage AOT réel PENDANT une commande (chantier natif, ADR 0107 « Natif »).
# Sert à enregistrer ce qu'une CI sans Keycloak ne joue jamais : les routes AUTHENTIFIÉES. Le résultat est VERSIONNÉ
# (backend/tools/native/metadata/<nom>/) et build-native.sh le passe à native-image avec la sortie de trace-agent.sh.
#
# Usage, depuis le dossier de travail de build-native.sh (après sa phase `aot`) :
#   trace-run.sh <nom> -- <commande…>
# Environnement : celui du démarrage de graal-api (SERVER_PORT, GRAAL_MANAGEMENT_PORT distincts, base, Keycloak…).
# Rejoué le 2026-11-07 avec la pile de dev du poste et le smoke de dev :
#   SERVER_PORT=8080 GRAAL_MANAGEMENT_PORT=8081 <variables de dev/compose.yaml, profil app> \
#     backend/tools/native/trace-run.sh authenticated -- \
#     env GRAAL_API_MANAGEMENT_URL=http://localhost:8081 dev/smoke/smoke.sh http://localhost:8080 --sans-k3d
# La commande peut échouer (un contrôle rouge n'empêche pas l'enregistrement) ; l'application doit être prête.
set -euo pipefail
: "${GRAALVM_HOME:?GraalVM 25}" "${SERVER_PORT:?}" "${GRAAL_MANAGEMENT_PORT:?}"
NAME=${1:?nom} && shift && [ "${1:-}" = -- ] && shift
. "$(dirname "$0")/http.sh"
OUT="$(cd "$(dirname "$0")" && pwd)/metadata/$NAME"
# La trace versionnée n'est REMPLACÉE qu'à la fin d'un passage réussi : un échec (application jamais prête) laisserait
# sinon à build-native.sh une trace tronquée, sans aucune route authentifiée (revue du 2026-11-07).
TMP=$(mktemp -d) && mkdir -p native
trap 'rm -rf "$TMP"' EXIT
"$GRAALVM_HOME/bin/java" -agentlib:native-image-agent=config-output-dir="$TMP" -Dspring.aot.enabled=true \
  -cp "out/cls:out/res:app/classes:app/lib/*" graal.systems.app.GraalApplication > "native/trace-$NAME.log" 2>&1 &
pid=$! deadline=$((SECONDS + ${TRACE_READY_SECONDS:-900}))
until [ "$(http_code 127.0.0.1 "$GRAAL_MANAGEMENT_PORT" /actuator/health/readiness 1)" = 200 ]; do
  alive "$pid" || { echo "trace $NAME : l'application s'est arrêtée (native/trace-$NAME.log), trace inchangée" >&2; exit 1; }
  [ "$SECONDS" -lt "$deadline" ] || { kill -KILL "$pid"; echo "trace $NAME : pas prête, trace inchangée" >&2; exit 1; }
  sleep 0.5
done
rc=0; "$@" || rc=$?
kill -TERM "$pid"; wait "$pid" || true   # l'agent écrit à l'arrêt de la JVM
[ -s "$TMP/reachability-metadata.json" ] || { echo "trace $NAME : l'agent n'a rien écrit, trace inchangée" >&2; exit 1; }
rm -rf "$OUT" && mkdir -p "$(dirname "$OUT")" && cp -r "$TMP" "$OUT"
echo "trace $NAME : commande rc=$rc, $(wc -c < "$OUT/reachability-metadata.json") octets dans $OUT"
