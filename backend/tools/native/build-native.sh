#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Native compilation diagnostic of graal-api (native workstream, ADR 0103 condition 2, ADR 0107).
#
#   GRAALVM_HOME=<GraalVM 25> META=<unpacked graalvm-reachability-metadata> \
#     backend/tools/native/build-native.sh <working folder>
#
# Prerequisites: `cd backend && ./mvnw -T1C clean -DskipTests package` (the jar), a NEW PostgreSQL database (empty: see
# trace-agent.sh) and the startup environment variables
# (Spring's AOT starts the context at build time to process it). The metadata repository
# is downloaded from Maven Central: org.graalvm.buildtools:graalvm-reachability-metadata:<v>:repository@zip.
# MEMORY: 24 GB of heap (measured on 2026-11-06: 22.9 GB of RSS at peak, 10 min on 24 cores; killed on a 15 GB
# workstation).
#
# The options below are those that rounds 1 to 8 of 2026-11-05 required, each for a measured blocker:
#   - snowflake-jdbc ships a native config (missing gRPC feature, Logback/Netty at build): excluded;
#   - the AWS SDK (netty-nio-client) initializes all of io.netty at build: its config is excluded;
#   - Netty (initialized at build by its own config) creates SLF4J loggers: SLF4J and Logback at build;
#   - io.netty.handler.ssl.JdkDelegatingPrivateKeyMethod calls tcnative at initialization: at run time;
#   - io.netty.handler.ssl.SslContext holds a static SecureRandom since Netty 4.2.20: at run time, or its seed is in the image;
#   - Netty's BouncyCastleUtil stores a BouncyCastle provider in the heap: at run time;
#   - CleartextHttp2ServerUpgradeHandler keeps a direct ByteBuf in a constant: at run time (lifted at round 9, 2026-11-06:
#     binary produced, 10 min, 22.9 GB of RSS at peak on 24 cores);
#   - Netty 4.2 (CleanerJava25) frees its direct buffers through a SHARED Arena: without -H:+SharedArenaSupport,
#     "UnsupportedFeatureError: Support for Arena.ofShared is not active" on release (vert.x thread, measured on
#     2026-11-08 during the orchestration scenarios of the full test bench).
# The application classes are passed as a DIRECTORY (app/classes), as the Maven plugin does: Boot's hints
# for application*.yml (FilePatternResourceHintsRegistrar) are only written if the classpath root resolves
# to a directory. With the jar, the binary started without any configuration (round 11, 2026-11-06).
#
# Phases (2nd argument, `all` by default) — the native CI runs them in three images: `aot` (a JDK 25: extraction,
# Spring AOT, javac), `meta` (python3: choice of the metadata), `image` (GraalVM: agent then native-image).
# Neither unzip nor curl: `jar` and tools/native/http.sh, present wherever there is a JDK and bash.
set -euo pipefail
W=${1:?work directory}
PHASE=${2:-all}
B=$(cd "$(dirname "$0")/../.." && pwd)
mkdir -p "$W/native"
cd "$W"
if [ "$PHASE" = all ] || [ "$PHASE" = aot ]; then
  rm -rf app out
  java -Djarmode=tools -jar "$B/app/target/graal-api.jar" extract --destination app
  mkdir -p app/classes && (cd app/classes && jar xf ../graal-api.jar)
  # The MANAGEMENT context is a child context that AOT bakes in or not according to management.server.port AT BUILD:
  # without a distinct port here, the binary has no management port at all (the actuator stays on the API's one) and
  # trace-agent.sh/smoke-native.sh's readiness probe on GRAAL_MANAGEMENT_PORT is refused. Measured on `build` on
  # 2026-11-08 (graal-native-manual-xt8mv: "Netty started on port 18090" only); on the workstation, an env.sh set the
  # variable by chance. The PORTS, on the other hand, are read at startup: these values only serve to bake the context.
  SERVER_PORT=8080 GRAAL_MANAGEMENT_PORT=8081 \
  java -cp "app/classes:app/lib/*" org.springframework.boot.SpringApplicationAotProcessor \
    graal.systems.app.GraalApplication out/src out/res out/cls graal.systems app > native/aot.log 2>&1
  find out/src -name '*.java' > native/srcs.txt
  javac -nowarn -proc:none -d out/cls -cp "out/cls:app/classes:app/lib/*" @native/srcs.txt
fi
if [ "$PHASE" = all ] || [ "$PHASE" = meta ]; then
  : "${META:?unpacked metadata}"
  python3 -I "$B/tools/native/meta-dirs.py" "$META" app/lib > native/meta-dirs.txt
fi
[ "$PHASE" = all ] || [ "$PHASE" = image ] || exit 0
: "${GRAALVM_HOME:?GraalVM 25}"
BC=$("$GRAALVM_HOME/bin/jar" tf app/lib/netty-handler-4*.jar | grep -o 'io/netty/handler/ssl/util/BouncyCastleUtil[^ ]*\.class' | sed 's|/|.|g;s|\.class||' | paste -sd,)
unset JAVA_TOOL_OPTIONS
# What the GraalVM agent observes of a real AOT startup (RESTEasy reflection, router DTOs…): trace-agent.sh.
# AGENT=0 skips it (diagnosis of a build blocker); a tracing failure stops the script.
META_DIRS="$(cat native/meta-dirs.txt)"
# The VERSIONED traces of the paths a CI does not run (authenticated routes, real Keycloak): trace-run.sh.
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
  --initialize-at-run-time="io.netty.handler.ssl.JdkDelegatingPrivateKeyMethod,io.netty.handler.ssl.SslContext,$BC,io.netty.handler.codec.http2.CleartextHttp2ServerUpgradeHandler" \
  graal.systems.app.GraalApplication 2>&1 | tee native/build.log
