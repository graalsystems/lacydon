# SPDX-License-Identifier: Apache-2.0
# graal-api — API image.
#
# Target: <platform registry>/graal/graal-api:<tag>
# Nothing is pushed from this repository: the CI (Tekton + Kaniko) builds and pushes.
#
# ── Thin form, and why ────────────────────────────────────────────────────────────────────────
# When Kaniko starts, `backend/` ALREADY holds the `*/target/*.jar` produced by `mvnw verify`
# (CI pipeline contract). So we copy the jar, we do not rerun `mvn package`: a multi-stage build
# that recompiles would double the build time for an identical result. The corollary, not to be
# forgotten: a `.dockerignore` must NOT exclude `*/target/`.
#
# An extraction stage remains all the same — it compiles nothing, it splits the Boot jar into
# layers (dependencies / snapshots / application). The 577 dependencies almost never change,
# the application code changes at every commit: without this split, each build would push ~290 MB again.
#
# ── Fast startup: JDK 25 AOT cache (ADR 0103, 2026-11-03) ─────────────────────────────────────
# The image carries an AOT cache (JEP 483/514/515, "Leyden"): the ~30,000 classes that
# graal-api loads, already read, verified and linked, and the profiles of the hot methods. It is produced BY
# A TRAINING STARTUP in the final stage (see below) and read by the ENTRYPOINT.
# Measured on 2026-11-03 on the same base, JDK 25.0.5, 2 CPUs (the chart limit): ready in 16.1 s
# without the cache, 12.9 s with it; 13.0 s → 8.2 s on 4 CPUs. Skipping Liquibase when there is no changeset
# (GraalMigrations, same workstream) removes a further 3 to 5 s.
#
# Two consequences on the form, both intended:
#   1. the jar is extracted WITHOUT `--launcher`: `graal-api.jar` + `lib/*.jar`, started by `java -jar`.
#      The cache only archives the classes of the JDK class loaders read from JARS: those that
#      Boot's `JarLauncher` loads from BOOT-INF/ would not get into it (Spring Boot, "Efficient
#      deployments");
#   2. the training runs in the FINAL stage, on the exact files of the image: the JVM checks
#      the path, size and TIMESTAMP of each jar on the classpath. A jar copied elsewhere, or
#      touched afterwards, invalidates the cache (measured: "timestamp has changed" then "shared class
#      paths mismatch").
#
# If the cache does not match (different JVM, modified jar, incompatible module option), the JVM
# SAYS SO in the log (`[error][aot] … Unable to map shared spaces`) and starts without it, at the old
# speed: startup never fails because of the cache. That is the line to look for in the pod log
# if startup becomes slow again.
#
# ── Base pinned by digest ─────────────────────────────────────────────────────────────────────
# The `25-jre` tag moves with every patch. The digest below freezes exactly what was verified:
#   eclipse-temurin:25-jre  →  OpenJDK 25.0.4+7 LTS, linux/amd64  (recorded on 2026-09-25)
#   eclipse-temurin:25-jre  →  OpenJDK 25.0.5+8 LTS (index sha256:ecdc0adb…, image of 2026-10-29),
#     recorded on 2026-10-30: /usr/bin/pebble built with go1.27.3 (≥ 1.27.2, fix for
#     GO-2026-6604 / CVE-2026-56857 on the 1.27 branch) — the .trivyignore.yaml exception is removed.
# To bump it: `crane digest eclipse-temurin:25-jre` (DOCKER_CONFIG pointing to a `{}`: anonymous),
# and pebble's Go version with `crane export … | tar -x usr/bin/pebble` then `strings | grep go1.`.

FROM eclipse-temurin:25.0.5.1_2-jre@sha256:9d77fb5aea608a432ba5d27f56955e785b8f7f2f646672f702d1c662d4de556c AS layers
WORKDIR /src
COPY app/target/graal-api.jar graal-api.jar
# Without `--launcher`: each layer holds `graal-api.jar` (the code, and the Class-Path to lib/) or
# `lib/*.jar` (see the header: the AOT cache requires jars on the JDK classpath).
RUN java -Djarmode=tools -jar graal-api.jar extract --layers --destination /extract

FROM eclipse-temurin:25.0.5.1_2-jre@sha256:9d77fb5aea608a432ba5d27f56955e785b8f7f2f646672f702d1c662d4de556c

# PSA restricted: numeric uid/gid (runAsNonRoot refuses a user name), no useless
# home, no login shell.
RUN groupadd --gid 10001 graal \
 && useradd --uid 10001 --gid 10001 --no-create-home --shell /usr/sbin/nologin graal

# CVE-2026-114820 (CVSS 9.1, OpenJDK advisory of 2026-10-24, JDK-8395690): the private keys of eight
# eMudhra intermediate authorities are compromised; any JVM that trusts their roots
# accepts a forged certificate (TLS interception of Keycloak, S3, SMTP, customers' connections).
# Temurin 25.0.5+8 is in the affected range and has no fixed GA version as of 2026-11-11.
# Action requested (https://openjdk.org/emudhra): remove these roots from the JDK truststore. Temurin's aliases
# are not those of the advisory ("emsignrootcag1 [jdk]") but derived from the subject
# ("cn_emsign_root_ca__g1,o_emudhra_technologies_limited,…"): we remove by PATTERN, and the build
# fails if one remains. To be removed when the base moves to a version that includes JDK-8395690.
RUN keytool -list -cacerts -storepass changeit 2>/dev/null \
      | awk -F', ' '/trustedCertEntry/ {print $1}' \
      | grep -iE 'emsign|emudhra|comodoaaa|aaa_?certificate_?services' \
      | while IFS= read -r alias; do keytool -delete -cacerts -storepass changeit -alias "$alias"; done \
 && ! keytool -list -v -cacerts -storepass changeit 2>/dev/null | grep -iqE 'emudhra|emsign|AAA Certificate Services'

WORKDIR /app

# Layers from the most stable to the most volatile: only one is rewritten at each commit (plus the AOT
# cache, which necessarily follows the code). `spring-boot-loader` is empty without `--launcher`: no more
# JarLauncher, the JVM launches the `Main-Class` of graal-api.jar itself.
COPY --from=layers --chown=10001:10001 /extract/dependencies/ ./
COPY --from=layers --chown=10001:10001 /extract/snapshot-dependencies/ ./
COPY --from=layers --chown=10001:10001 /extract/application/ ./

# ── AOT cache training ────────────────────────────────────────────────────────────────────────
# A graal-api startup stopped right after bean creation (`spring.context.exit=onRefresh`:
# no Lifecycle started, hence no Netty server, scheduler or consumer), and the JVM writes
# the cache on exit (-XX:AOTCacheOutput). ~30 s, no network. Heap fixed at 512 MiB (384 are enough,
# measured on 2026-11-03): without -Xmx, the JVM would take 25 % of the Kaniko pod limit, unknown here.
# A heap different from the pod's does not hinder the cache (measured: trained at 3.8 GiB, served at 1.4):
#   - WITHOUT A DATABASE: `GRAAL_LIQUIBASE_ENABLED=false`, and the R2DBC URL is never opened before the
#     Lifecycles start. The Liquibase classes are therefore not in the cache — which does not
#     matter when GraalMigrations skips Liquibase (database already up to date), the common case;
#   - WITHOUT SECRETS: the salt below is a training value required by the vault's startup
#     check (TenantSecretStore), never a key; no data is sealed;
#   - the flags remain the default ones. The cache FREEZES NOTHING: a class missing from the cache is
#     loaded the old way, a flag changed by the chart still applies (that is the difference with
#     Spring AOT and with GraalVM native — ADR 0103).
# The file is owned by root, readable by all: the pod (uid 10001, read-only rootfs)
# only maps it into memory.
#   - WITHOUT TRACING: BuildKit with the docker-container driver (the one GitHub Actions uses) injects into
#     each RUN OTEL_TRACES_EXPORTER=otlp and OTEL_EXPORTER_OTLP_TRACES_ENDPOINT=unix:///dev/otel-grpc.sock
#     (its own tracing); Spring reads them and refuses the unix:// address at startup (2026-12-09). `env -u`
#     removes them for this single java; kaniko sets none of them.
# On failure, the end of the log WITHOUT the thousands of "[aot] Skipping" warnings that hid the cause.
RUN env -u OTEL_TRACES_EXPORTER -u OTEL_EXPORTER_OTLP_TRACES_ENDPOINT -u OTEL_EXPORTER_OTLP_TRACES_PROTOCOL \
    GRAAL_LIQUIBASE_ENABLED=false \
    GRAAL_SECRETS_SALT_KEY=aot-cache-training-not-a-secret \
    java -Xmx512m -XX:AOTCacheOutput=/app/graal-api.aot -Dspring.context.exit=onRefresh -jar /app/graal-api.jar \
      > /tmp/aot-training.log 2>&1 \
 || { grep -v '\[aot\] Skipping' /tmp/aot-training.log | tail -n 80; exit 1; } \
 && test -s /app/graal-api.aot \
 && rm -f /tmp/aot-training.log

USER 10001:10001

# ── Read-only rootfs, and who decides the JVM flags ───────────────────────────────────────────
# The image runs with a frozen rootfs: the chart sets `readOnlyRootFilesystem: true` and mounts an
# emptyDir on /tmp (deploy/graal/templates/api-deployment.yaml). Verified right here with
# `docker run --read-only --tmpfs /tmp`: startup, /actuator/health 200, Liquibase run.
#
# ⚠️ WHAT FOLLOWS DOES NOT SURVIVE DEPLOYMENT. The chart's ConfigMap also sets
# JAVA_TOOL_OPTIONS, and a container `env:` REPLACES the image's `ENV` — it does not add
# to it. This line carried -XX:-UsePerfData, -Djava.io.tmpdir and -Djava.security.egd while
# explaining that they were necessary; none of the three ever reached the pod, and
# nobody had noticed. So only the minimum for a bare `docker run` is kept here, and the
# chart is authoritative in the cluster. (All three were superfluous anyway: /tmp is
# writable so hsperfdata has its place, java.io.tmpdir already is /tmp, and `egd` has been useless
# since JDK 8 on Linux.)
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75"

# The actuator (health, info, prometheus) on its OWN port (2026-10-19), never on the API port:
# /actuator/prometheus was permitAll on 8080, and an installation without a console routes `/` to the API.
# The chart sets the same value (`api.managementPort` → GRAAL_MANAGEMENT_PORT). Without this variable
# (local loop, `mvnw spring-boot:run`), application.yml keeps a single port.
ENV GRAAL_MANAGEMENT_PORT=8081

EXPOSE 8080 8081

# No Docker HEALTHCHECK: Kubernetes does the probing, through the chart's probes on
# /actuator/health/liveness and /actuator/health/readiness, management port 8081.

# `-XX:AOTCache` is in the ENTRYPOINT, NOT in JAVA_TOOL_OPTIONS: the chart overwrites that
# variable (see above), the cache would be lost in the cluster. ABSOLUTE paths, identical to those of
# the training: the JVM compares the classpath.
ENTRYPOINT ["java", "-XX:AOTCache=/app/graal-api.aot", "-jar", "/app/graal-api.jar"]
