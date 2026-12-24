# graal-api for the "all-in-one" compose stack (`app` profile of dev/compose.yaml).
#
#   docker compose -f dev/compose.yaml --profile app build api
#
# Context: backend/. Only Docker is required on the workstation: neither JDK 25 nor Maven.
#
# ── Why a second Dockerfile ────────────────────────────────────────────────────────────────────
# `backend/Dockerfile` is the PRODUCTION image and it is THIN by CI contract: it copies
# `app/target/graal-api.jar`, already produced by `mvnw verify` in the Tekton pipeline, and compiles
# nothing. For a workstation that only has Docker, a step that compiles is needed: that is this file, and
# it is its ONLY difference. The runtime stage reuses that of `backend/Dockerfile` (same base
# pinned to the same digest, same uid 10001) so that the compose stack runs what goes to
# production, down to the compiler. A base upgrade is done IN BOTH files.
# ASSUMED gap since #550 (ADR 0103, 2026-11-04): the production image runs `java -jar` with an
# AOT cache trained at build time (startup 16 → 13 s on 2 CPUs); this one keeps the JarLauncher, without
# a cache. Same code, same dependencies, a few seconds more at startup: nothing a workstation sees.
#
# The build is COMPLETE (`clean package`, without `-pl`): a `-pl app -am` produces an incomplete
# jar (backend/CLAUDE.md, "-pl … -am produces an INCOMPLETE jar"). The tests do not run
# here: their proof is `./mvnw -T1C verify`, not an image build.
#
# Bases pinned by digest (read on 2026-11-03):
#   eclipse-temurin:25-jdk  →  OpenJDK 25.0.5+8 LTS  (`crane digest eclipse-temurin:25-jdk`)
#   eclipse-temurin:25-jre  →  the digest of backend/Dockerfile, to be kept identical

FROM eclipse-temurin:25-jdk@sha256:83f4a7fc27df94dcc7b8de04d14cbbba8da14406f921e966969c3b09000aa507 AS build
# Corporate network that intercepts TLS: its authority arrives as a build SECRET (`build_ca`,
# GRAAL_BUILD_CA_FILE in dev/.env), optional. It only enters this COMPILATION stage
# (system and JDK stores); the final image starts from another base and never carries it.
# Absent (the common case), this RUN does nothing.
# ⚠️ BuildKit does NOT put the content of a secret in the cache key: without this fingerprint, the layer
# built WITHOUT the authority (first attempt, failing further down) was reused as is once
# the authority was given: Maven fell back on "PKIX path building failed" (measured on 2026-11-04).
# The fingerprint is not secret; dev/up.sh computes it (sha256 of the file).
ARG GRAAL_BUILD_CA_SHA=
RUN --mount=type=secret,id=build_ca,required=false \
    if [ -s /run/secrets/build_ca ]; then \
      cd /usr/local/share/ca-certificates \
      && csplit -s -z -f graal-build-ca- -b '%02d.crt' /run/secrets/build_ca '/-----BEGIN CERTIFICATE-----/' '{*}' \
      && for c in graal-build-ca-*.crt; do \
           if grep -q 'BEGIN CERTIFICATE' "$c"; then \
             keytool -importcert -noprompt -cacerts -storepass changeit -alias "${c%.crt}" -file "$c" >/dev/null; \
           else rm -f "$c"; fi; \
         done \
      && update-ca-certificates >/dev/null; \
    fi
WORKDIR /src
COPY . .
# `-Dgraal.git.native=false`: the image has no git binary and the context has no .git
# (git-commit-id tolerates the absence, `failOnNoGitDirectory=false`, but not a missing `git`).
# The ~/.m2 cache survives from one build to the next: only the first one downloads the dependencies.
RUN --mount=type=cache,target=/root/.m2 \
    ./mvnw -T1C -q -DskipTests -Dgraal.git.native=false clean package \
 && java -Djarmode=tools -jar app/target/graal-api.jar extract --layers --launcher --destination /extract

FROM eclipse-temurin:25.0.5.1_2-jre@sha256:9d77fb5aea608a432ba5d27f56955e785b8f7f2f646672f702d1c662d4de556c

RUN groupadd --gid 10001 graal \
 && useradd --uid 10001 --gid 10001 --no-create-home --shell /usr/sbin/nologin graal

WORKDIR /app

COPY --from=build --chown=10001:10001 /extract/dependencies/ ./
COPY --from=build --chown=10001:10001 /extract/spring-boot-loader/ ./
COPY --from=build --chown=10001:10001 /extract/snapshot-dependencies/ ./
COPY --from=build --chown=10001:10001 /extract/application/ ./

USER 10001:10001

ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75"
ENV GRAAL_MANAGEMENT_PORT=8081

EXPOSE 8080 8081

ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
