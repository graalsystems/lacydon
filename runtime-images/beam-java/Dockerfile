# SPDX-License-Identifier: Apache-2.0
# beam-java: driver of Beam pipelines in Java (docs/design/run-orchestrator.md §3.22, catalog
# §3.27): JRE 17 + Beam 2.76.0 (SDK, DirectRunner, FlinkRunner 1.20, S3 I/O through the AWS SDK v2).
#   direct : java -cp /workspace/files/<jar> "$GRAAL_MAIN_CLASS" --runner=DirectRunner \
#            --targetParallelism=$GRAAL_CPUS
#   flink  : java -cp <jar> Main --runner=FlinkRunner --flinkMaster=jobmanager.r-<key>…:8081 …
# A standalone ("fat") jar of the user only needs the JRE. For a thin jar, Beam and its
# runners are in /opt/beam/lib: -cp "/workspace/files/<jar>:$BEAM_CLASSPATH" (user's jar
# FIRST).
#
# The jars of /opt/beam/lib are resolved from Maven Central at build time (`deps` stage, pom.xml) and
# checked one by one against lib.sha256 (exact list). JRE 17: that of the record; Flink 1.20 and Beam
# 2.76 support it.
# Pod contract (§6.4): tini as PID 1, curl, uid/gid 10001; writes to HOME, /tmp, /workspace
# (the DirectRunner and the Flink mini-cluster only write to java.io.tmpdir).

# --- stage 1: Maven resolution, sha256 check jar by jar ---
# No downloaded code is executed before it has been verified:
#   1. maven-dependency-plugin 3.8.1 and its whole closure (plugins.sha256: 219 .jar/.pom,
#      exact list) are downloaded by curl into the local repository and checked by
#      sha256sum -c BEFORE the first `mvn`;
#   2. Maven calls the plugin by its full coordinates (no prefix resolution) and
#      its plugin repository is unreachable (pom.xml): a plugin file absent from the list
#      makes the build fail instead of being downloaded;
#   3. the jars of the image, never executed here, are compared with lib.sha256 (exact list),
#      and the plugin closure is checked again afterwards.
# To regenerate plugins.sha256 (plugin version change): see runtime-images/README.md.
FROM maven:3.9.16-eclipse-temurin-17-noble@sha256:f1ab639371711ac150c8e344bff7d39d8161c17a531b5dd653d3fa03af554807 AS deps
# Maven Central through the platform cache (Artifact Keeper) when CI passes it
# (kaniko-build MAVEN_MIRROR_URL): same files, the sha256 below are authoritative.
ARG MAVEN_MIRROR_URL=https://repo1.maven.org/maven2
# `external:*` and not `central`: the pom's pluginRepository is also called `central` and points
# on purpose to file:///nonexistent (a plugin outside plugins.sha256 must fail, not be downloaded).
# `external:*` excludes file:// repositories: the guard holds, only the dependencies go to the cache.
COPY pom.xml lib.sha256 plugins.sha256 /build/
WORKDIR /build
RUN set -eu; \
    awk -v base="${MAVEN_MIRROR_URL%/}" '{ printf "url = \"%s/%s\"\noutput = \"/tmp/m2/%s\"\n", base, $2, $2 }' \
        /build/plugins.sha256 > /tmp/plugins.curl; \
    printf '<settings><mirrors><mirror><id>platform-cache</id><mirrorOf>external:*</mirrorOf><url>%s</url></mirror></mirrors></settings>\n' \
        "$MAVEN_MIRROR_URL" > /tmp/mirror-settings.xml; \
    curl -fsSL --create-dirs --parallel --parallel-max 8 -K /tmp/plugins.curl; \
    (cd /tmp/m2 && sha256sum -c --quiet --strict /build/plugins.sha256); \
    mvn -B -q --strict-checksums -s /tmp/mirror-settings.xml -Dmaven.repo.local=/tmp/m2 \
        org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies \
        -DincludeScope=runtime -DoutputDirectory=/opt/beam/lib; \
    (cd /tmp/m2 && sha256sum -c --quiet --strict /build/plugins.sha256); \
    cd /opt/beam/lib; \
    sha256sum *.jar | LC_ALL=C sort -k2 | diff -u /build/lib.sha256 -

# --- stage 2: final image ---
FROM eclipse-temurin:17.0.21.1_2-jre-noble@sha256:115348f555cbf3025f5e4815e942538d642038a74976b6236cd6130f3b039004

# Pinned Ubuntu 24.04 packages (curl is already in the base, its version is frozen).
# OpenShift (arbitrary UID, GID 0): writable paths as 10001:0, g=u (register F9.5, 2026-10-10).
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-1 \
        curl=8.5.0-2ubuntu10.16 \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd -g 10001 graal \
    && useradd -u 10001 -g graal -d /home/graal -m -s /bin/bash graal \
    && mkdir -p /workspace/files \
    && chown -R 10001:0 /workspace /home/graal \
    && chmod -R g=u /workspace /home/graal

COPY --from=deps /opt/beam/lib /opt/beam/lib
# CVE-2026-114938 (CRITICAL, OpenJDK, JIT compiler on x86-64 AVX-512 VBMI): JDK of 2026-11-17 at least
# (11.0.33.1, 17.0.21.1, 21.0.13.1, 25.0.5.1). Guard: the build fails if the JVM is not at this version.
RUN /opt/java/openjdk/bin/java -version 2>&1 | grep -q 'version "17\.0\.21\.1' || { echo "expected JDK 17.0.21.1" >&2; /opt/java/openjdk/bin/java -version >&2; exit 1; }

# CVE-2026-114820 (CVSS 9.1, OpenJDK advisory of 2026-10-24, JDK-8395690): the keys of eight eMudhra
# intermediates are compromised; a JVM that trusts the emSign roots accepts a forged certificate.
# trivy does not see a JRE installed from an archive: no report flagged it. Procedure of
# https://openjdk.org/emudhra, same recipe as backend/Dockerfile (#801): removal BY PATTERN (alias or
# subject: Temurin's aliases are derived from the subject), then a guard: the build fails if the store is
# unreadable or if an eMudhra/emSign/"AAA Certificate Services" entry remains in it.
# Measured on 2026-11-11 in the pinned image (sha256:ebefb41a…): Temurin 17.0.20.1+1, 118 entries, 4 of them
# emSign → 114.
# To be removed when the JRE ships JDK-8395690.
RUN ks=/opt/java/openjdk/lib/security/cacerts; \
    kt() { /opt/java/openjdk/bin/keytool -J-Duser.language=en -storepass changeit -keystore "$ks" "$@"; }; \
    kt -list >/dev/null \
    && kt -list -v \
       | awk '/^Alias name: /{a=substr($0,13)} /^Owner: /{if (tolower(a" "$0) ~ /emudhra|emsign|aaa certificate services/) print a}' \
       | while IFS= read -r a; do kt -delete -alias "$a" || exit 1; done \
    && ! kt -list -v | grep -iqE 'emudhra|emsign|AAA Certificate Services'

ENV HOME=/home/graal \
    BEAM_CLASSPATH=/opt/beam/lib/*
WORKDIR /home/graal
USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["java", "-version"]
