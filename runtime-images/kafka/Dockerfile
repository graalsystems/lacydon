# SPDX-License-Identifier: Apache-2.0
# kafka: Kafka 4 stream in combined KRaft (broker + controller), one node per pod
# (docs/design/run-orchestrator.md §4.4; catalog §3.27).
# Base: official Apache Kafka 4.3.1 image (Alpine 3.23, Temurin JRE 21), Apache-2.0.
#
# Differences from the base:
# - tini (PID 1) and curl (unseal init, §6.4) added, pinned apk versions;
# - uid/gid 10001 (instead of appuser/1000);
# - /opt/kafka/config becomes a link to /tmp/kafka/config: the upstream scripts
#   (/etc/kafka/docker/run) write the final configuration there at startup, which
#   makes the image compatible with readOnlyRootFilesystem (only /tmp must be writable).
#   The original files stay in /opt/kafka/config.dist and are copied back by
#   graal-kafka-start; LOG_DIR also points into /tmp.
FROM eclipse-temurin:21.0.13.1_2-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70 AS jre
FROM apache/kafka:4.3.1@sha256:77e3df9054047a88b520d0cc46e16696d3b22022e1d580aeccd2632df6532837

USER root

# OpenShift (arbitrary UID, GID 0): writable paths as 10001:0, g=u (register F9.5, 2026-10-10).
# CVE-2026-111497 (CRITICAL, brotli decoder): the base ships brotli-libs 1.2.0; Alpine publishes 1.2.1-r0
# (checked on 2026-11-08). Same fix as web/apps/console/docker/Dockerfile; remove it when the base
# ships >= 1.2.1-r0. The .trivyignore.yaml exception expires on 2026-11-21.
RUN apk add --no-cache \
        tini=0.19.0-r3 \
        curl=8.23.0-r0 \
    && ln -s /sbin/tini /usr/bin/tini \
    && addgroup -g 10001 graal \
    && adduser -D -u 10001 -G graal -h /home/graal -s /bin/bash graal \
    && mv /opt/kafka/config /opt/kafka/config.dist \
    && ln -s /tmp/kafka/config /opt/kafka/config \
    && mkdir -p /var/lib/kafka/data \
    && chown -R 10001:0 /var/lib/kafka /home/graal \
    && chmod -R g=u /var/lib/kafka /home/graal \
    && apk upgrade --no-cache brotli-libs \
    && [ "$(apk version -t "$(apk info -e -v brotli-libs | sed 's/^brotli-libs-//')" 1.2.1-r0)" != "<" ]

COPY --chmod=0755 graal-kafka-start.sh /usr/local/bin/graal-kafka-start
# CVE-2026-114938 (CRITICAL, OpenJDK, JIT compiler on x86-64 AVX-512 VBMI): JDK of 2026-11-17 at least
# (11.0.33.1, 17.0.21.1, 21.0.13.1, 25.0.5.1). Guard: the build fails if the JVM is not at this version.
# apache/kafka:4.3.1 ships Temurin 21.0.11 (musl): replaced with the fixed Temurin musl JRE.
RUN rm -rf /opt/java/openjdk
COPY --from=jre /opt/java/openjdk /opt/java/openjdk
RUN /opt/java/openjdk/bin/java -version 2>&1 | grep -q 'version "21\.0\.13\.1' || { echo "expected JDK 21.0.13.1" >&2; /opt/java/openjdk/bin/java -version >&2; exit 1; }

# LOG_DIR: GC logs and files of kafka-run-class.sh (upstream default /opt/kafka/logs).
# CVE-2026-114820 (CVSS 9.1, OpenJDK advisory of 2026-10-24, JDK-8395690): the keys of eight eMudhra
# intermediates are compromised; a JVM that trusts the emSign roots accepts a forged certificate.
# trivy does not see a JRE installed from an archive: no report flagged it. Procedure of
# https://openjdk.org/emudhra, same recipe as backend/Dockerfile (#801): removal BY PATTERN (alias or
# subject: Temurin's aliases are derived from the subject), then a guard: the build fails if the store is
# unreadable or if an eMudhra/emSign/"AAA Certificate Services" entry remains in it.
# Measured on 2026-11-11 in the pinned image (sha256:82ebea95…): Temurin 21.0.11+10 of the
# apache/kafka base, 144 entries, 4 of them emSign → 140.
# To be removed when the JRE ships JDK-8395690.
RUN ks=/opt/java/openjdk/lib/security/cacerts; \
    kt() { /opt/java/openjdk/bin/keytool -J-Duser.language=en -storepass changeit -keystore "$ks" "$@"; }; \
    kt -list >/dev/null \
    && kt -list -v \
       | awk '/^Alias name: /{a=substr($0,13)} /^Owner: /{if (tolower(a" "$0) ~ /emudhra|emsign|aaa certificate services/) print a}' \
       | while IFS= read -r a; do kt -delete -alias "$a" || exit 1; done \
    && ! kt -list -v | grep -iqE 'emudhra|emsign|AAA Certificate Services'

ENV HOME=/home/graal \
    LOG_DIR=/tmp/kafka/logs
WORKDIR /home/graal
USER 10001:10001

EXPOSE 9092 9093
ENTRYPOINT ["/usr/bin/tini", "-g", "--", "/__cacert_entrypoint.sh"]
CMD ["/usr/local/bin/graal-kafka-start"]
