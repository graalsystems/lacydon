#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Diagnostic de compilation native de graal-api (chantier natif, ADR 0103 condition 2, ADR 0107).
#
#   GRAALVM_HOME=<GraalVM 25> META=<graalvm-reachability-metadata décompressé> \
#     backend/tools/native/build-native.sh <dossier de travail>
#
# Préalables : `cd backend && ./mvnw -T1C clean -DskipTests package` (le jar), une base PostgreSQL NEUVE (vide : voir
# trace-agent.sh) et les variables
# d'environnement de démarrage (l'AOT de Spring démarre le contexte au build pour le traiter). Le dépôt de métadonnées
# se télécharge sur Maven Central : org.graalvm.buildtools:graalvm-reachability-metadata:<v>:repository@zip.
# MÉMOIRE : 24 Go de tas (mesuré le 2026-11-06 : 22,9 Go de RSS au pic, 10 min sur 24 cœurs ; tué sur un poste de 15 Go).
#
# Les options ci-dessous sont celles qu'ont exigées les tours 1 à 8 du 2026-11-05, chacune pour un bloqueur mesuré :
#   - snowflake-jdbc embarque une config native (fonctionnalité gRPC absente, Logback/Netty au build) : exclue ;
#   - le SDK AWS (netty-nio-client) initialise tout io.netty au build : sa config est exclue ;
#   - Netty (initialisé au build par sa propre config) crée des loggers SLF4J : SLF4J et Logback au build ;
#   - io.netty.handler.ssl.JdkDelegatingPrivateKeyMethod appelle tcnative à l'initialisation : à l'exécution ;
#   - BouncyCastleUtil de Netty range un fournisseur BouncyCastle dans le tas : à l'exécution ;
#   - CleartextHttp2ServerUpgradeHandler garde un ByteBuf direct en constante : à l'exécution (levé au tour 9, 2026-11-06 :
#     binaire produit, 10 min, 22,9 Go de RSS au pic sur 24 cœurs) ;
#   - Netty 4.2 (CleanerJava25) libère ses tampons directs par une Arena PARTAGÉE : sans -H:+SharedArenaSupport,
#     « UnsupportedFeatureError: Support for Arena.ofShared is not active » à la libération (fil vert.x, mesuré le
#     2026-11-08 pendant les scénarios d'orchestration du banc complet).
# Les classes de l'application sont passées en RÉPERTOIRE (app/classes), comme le fait le plugin Maven : les indices de
# Boot pour application*.yml (FilePatternResourceHintsRegistrar) ne sont écrits que si la racine du classpath se résout
# en répertoire. Avec le jar, le binaire démarrait sans aucune configuration (tour 11, 2026-11-06).
#
# Phases (2e argument, `all` par défaut) — la CI native les joue dans trois images : `aot` (un JDK 25 : extraction,
# AOT de Spring, javac), `meta` (python3 : choix des métadonnées), `image` (GraalVM : agent puis native-image).
# Ni unzip ni curl : `jar` et tools/native/http.sh, présents partout où il y a un JDK et bash.
set -euo pipefail
W=${1:?dossier de travail}
PHASE=${2:-all}
B=$(cd "$(dirname "$0")/../.." && pwd)
mkdir -p "$W/native"
cd "$W"
if [ "$PHASE" = all ] || [ "$PHASE" = aot ]; then
  rm -rf app out
  java -Djarmode=tools -jar "$B/app/target/graal-api.jar" extract --destination app
  mkdir -p app/classes && (cd app/classes && jar xf ../graal-api.jar)
  # Le contexte de GESTION est un contexte enfant que l'AOT grave ou non selon management.server.port AU BUILD : sans
  # port distinct ici, le binaire n'a pas de port de gestion du tout (l'actuator reste sur celui de l'API) et la sonde
  # de readiness de trace-agent.sh/smoke-native.sh sur GRAAL_MANAGEMENT_PORT est refusée. Mesuré sur `build` le
  # 2026-11-08 (graal-native-manual-xt8mv : « Netty started on port 18090 » seul) ; sur le poste, un env.sh posait la
  # variable par hasard. Les PORTS, eux, se lisent au démarrage : ces valeurs ne servent qu'à graver le contexte.
  SERVER_PORT=8080 GRAAL_MANAGEMENT_PORT=8081 \
  java -cp "app/classes:app/lib/*" org.springframework.boot.SpringApplicationAotProcessor \
    graal.systems.app.GraalApplication out/src out/res out/cls graal.systems app > native/aot.log 2>&1
  find out/src -name '*.java' > native/srcs.txt
  javac -nowarn -proc:none -d out/cls -cp "out/cls:app/classes:app/lib/*" @native/srcs.txt
fi
if [ "$PHASE" = all ] || [ "$PHASE" = meta ]; then
  : "${META:?métadonnées décompressées}"
  python3 -I "$B/tools/native/meta-dirs.py" "$META" app/lib > native/meta-dirs.txt
fi
[ "$PHASE" = all ] || [ "$PHASE" = image ] || exit 0
: "${GRAALVM_HOME:?GraalVM 25}"
BC=$("$GRAALVM_HOME/bin/jar" tf app/lib/netty-handler-4*.jar | grep -o 'io/netty/handler/ssl/util/BouncyCastleUtil[^ ]*\.class' | sed 's|/|.|g;s|\.class||' | paste -sd,)
unset JAVA_TOOL_OPTIONS
# Ce que l'agent de GraalVM observe d'un démarrage AOT réel (réflexion RESTEasy, DTO des routeurs…) : trace-agent.sh.
# AGENT=0 le saute (diagnostic d'un bloqueur de build) ; un échec du traçage arrête le script.
META_DIRS="$(cat native/meta-dirs.txt)"
# Les traces VERSIONNÉES des chemins qu'une CI ne joue pas (routes authentifiées, Keycloak réel) : trace-run.sh.
for d in "$B"/tools/native/metadata/*/; do
  if [ -f "$d/reachability-metadata.json" ]; then META_DIRS="$META_DIRS,${d%/}"; fi
done
if [ "${AGENT:-1}" = 1 ]; then "$B/tools/native/trace-agent.sh"; META_DIRS="$META_DIRS,$PWD/native/agent"; fi
"$GRAALVM_HOME/bin/native-image" -cp "out/cls:out/res:app/classes:$(ls app/lib/*.jar | paste -sd:)" \
  -o native/graal-api --no-fallback -J-Xmx${NATIVE_XMX:-24g} -march=compatibility -H:+ReportExceptionStackTraces \
  -H:+UnlockExperimentalVMOptions -H:+SharedArenaSupport -H:ConfigurationFileDirectories="$META_DIRS" \
  --exclude-config 'snowflake-jdbc-.*\.jar' 'META-INF/native-image/.*' \
  --exclude-config 'netty-nio-client-.*\.jar' 'META-INF/native-image/.*' \
  --initialize-at-build-time=ch.qos.logback,org.slf4j \
  --initialize-at-run-time="io.netty.handler.ssl.JdkDelegatingPrivateKeyMethod,$BC,io.netty.handler.codec.http2.CleartextHttp2ServerUpgradeHandler" \
  graal.systems.app.GraalApplication 2>&1 | tee native/build.log
