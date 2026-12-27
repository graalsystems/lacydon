# SPDX-License-Identifier: Apache-2.0
# flink: runtime of the Flink jobs (docs/design/run-orchestrator.md §3.9, catalog §3.27), and
# jobmanager of the Beam on Flink runs (§3.22). Flink 1.20 (LTS), rebuilt from the official
# image with:
#   - numeric USER 10001 (upstream runs as root then drops to `flink` 9999 through gosu: under
#     PSA restricted, neither root nor gosu);
#   - tini as PID 1 (§6.4); curl is already in the base (unseal init, s3-credentials script);
#   - S3 plugin `flink-s3-fs-hadoop` enabled AT BUILD (ENABLE_BUILT_IN_PLUGINS of the upstream
#     entrypoint does it at every startup, writing into the image: incompatible with readOnlyRootFilesystem);
#   - Iceberg **1.12.0** (`iceberg-flink-runtime-1.20` and `iceberg-aws-bundle`, the AWS SDK v2 relocated), the
#     same jars as flink-beam. 1.11.0 (2026-10-19 to 2026-12-27, aligned with Spark and Trino) shades httpclient5
#     5.6.1 in the REST client: CVE-2026-71290 (CRITICAL, TLS host name verification), 5.6.4 in 1.12.0. The
#     1.12.0 code uses the `apache5` HTTP client of the bundle: `apache-client` and httpclient 4 are no longer added.
#     And the shaded Hadoop client (`hadoop-client-api`/`-runtime` + commons-logging):
#     Flink's Iceberg catalog requires org.apache.hadoop.conf.Configuration on the classpath.
#     All jars come from Maven Central, sha256 verified.
#
# Startup (record §3.9): local = `flink run -t local -c "$GRAAL_MAIN_CLASS" /workspace/files/<jar>`;
# distributed = `standalone-job.sh start-foreground …` / `taskmanager.sh start-foreground …` with
# FLINK_CONF_DIR=/opt/graal/conf/flink (ConfigMap) and the member-specific values as -D. The upstream
# entrypoint (/docker-entrypoint.sh, which rewrites conf/config.yaml at every startup) is no longer the
# ENTRYPOINT.
# Writes: FLINK_LOG_DIR and io.tmp.dirs under /tmp; nothing else outside HOME and /workspace.
FROM flink:1.20.5-scala_2.12-java17@sha256:b5f45470f4fb459b074e9da0ffe6ccf1f6b653d99b315a7b74563ceb5c2df2b8

USER root

# Pinned Ubuntu 22.04 package (eclipse-temurin:17-jre-jammy base).
RUN apt-get update \
    && apt-get install -y --no-install-recommends tini=0.19.0-1 \
    && rm -rf /var/lib/apt/lists/*

# The installation stays owned by `flink` (9999, upstream uid): the run's uid 10001 can modify neither
# lib/ nor plugins/ (no global `chown -R`, which would copy all of /opt/flink into a layer).
# conf/, log/ and usrlib/ go to 10001 for use outside a pod without readOnlyRootFilesystem.
# OpenShift (arbitrary UID, GID 0): writable paths as 10001:0, g=u (register F9.5, 2026-10-10).
RUN set -eu; \
    mkdir -p /opt/flink/plugins/s3-fs-hadoop; \
    cp /opt/flink/opt/flink-s3-fs-hadoop-1.20.5.jar /opt/flink/plugins/s3-fs-hadoop/; \
    m2=https://repo1.maven.org/maven2; \
    fetch() { curl -fsSL -o "/opt/flink/lib/$(basename "$1")" "$m2/$1"; \
              echo "$2  /opt/flink/lib/$(basename "$1")" | sha256sum -c -; }; \
    fetch org/apache/iceberg/iceberg-flink-runtime-1.20/1.12.0/iceberg-flink-runtime-1.20-1.12.0.jar \
          ee41221e55af021b61e485c2a22585bc8ada096c1cb81c470c832324fb0429f2; \
    fetch org/apache/iceberg/iceberg-aws-bundle/1.12.0/iceberg-aws-bundle-1.12.0.jar \
          dd7e49ffa4ac9b215bed846581991259e3aec9bb2fa08d6cec029c46cd66d957; \
    fetch org/apache/hadoop/hadoop-client-api/3.4.3/hadoop-client-api-3.4.3.jar \
          6443332781f26a7199009d9517cd1eb013fbf54ca1c9759a2a9e487542b1d52a; \
    fetch org/apache/hadoop/hadoop-client-runtime/3.4.3/hadoop-client-runtime-3.4.3.jar \
          bd20267b0555766ae84697dd888f074ca326d8e2ec3c0008928a6ac2966c67de; \
    fetch commons-logging/commons-logging/1.3.5/commons-logging-1.3.5.jar \
          6d7a744e4027649fbb50895df9497d109f98c766a637062fe8d2eabbb3140ba4; \
    groupadd -g 10001 graal; \
    useradd -u 10001 -g graal -d /home/graal -m -s /bin/bash graal; \
    mkdir -p /workspace/files /opt/flink/usrlib; \
    chown -R 10001:0 /opt/flink/conf /opt/flink/log /opt/flink/usrlib /workspace /home/graal; \
    chmod -R g=u /opt/flink/conf /opt/flink/log /opt/flink/usrlib /workspace /home/graal
# CVE-2026-114938 (CRITICAL, OpenJDK, JIT compiler on x86-64 AVX-512 VBMI): JDK of 2026-11-17 at least
# (11.0.33.1, 17.0.21.1, 21.0.13.1, 25.0.5.1). Guard: the build fails if the JVM is not at this version.
RUN /opt/java/openjdk/bin/java -version 2>&1 | grep -q 'version "17\.0\.21\.1' || { echo "expected JDK 17.0.21.1" >&2; /opt/java/openjdk/bin/java -version >&2; exit 1; }

# CVE-2026-114820 (CVSS 9.1, OpenJDK advisory of 2026-10-24, JDK-8395690): the keys of eight eMudhra
# intermediates are compromised; a JVM that trusts the emSign roots accepts a forged certificate.
# trivy does not see a JRE installed from an archive: no report flagged it. Procedure of
# https://openjdk.org/emudhra, same recipe as backend/Dockerfile (#801): removal BY PATTERN (alias or
# subject: Temurin's aliases are derived from the subject), then a guard: the build fails if the store is
# unreadable or if an eMudhra/emSign/"AAA Certificate Services" entry remains in it.
# Measured on 2026-11-11 in the pinned image (sha256:1ce8018f…): Temurin 17.0.20.1+1 of the flink base, 118
# entries, 4 of them emSign → 114.
# To be removed when the JRE ships JDK-8395690.
RUN ks=/opt/java/openjdk/lib/security/cacerts; \
    kt() { /opt/java/openjdk/bin/keytool -J-Duser.language=en -storepass changeit -keystore "$ks" "$@"; }; \
    kt -list >/dev/null \
    && kt -list -v \
       | awk '/^Alias name: /{a=substr($0,13)} /^Owner: /{if (tolower(a" "$0) ~ /emudhra|emsign|aaa certificate services/) print a}' \
       | while IFS= read -r a; do kt -delete -alias "$a" || exit 1; done \
    && ! kt -list -v | grep -iqE 'emudhra|emsign|AAA Certificate Services'

ENV HOME=/home/graal \
    FLINK_LOG_DIR=/tmp/flink-log
WORKDIR /opt/flink
USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["flink", "--version"]
