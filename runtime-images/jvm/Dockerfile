# SPDX-License-Identifier: Apache-2.0
# jvm: generic JRE 21 (docs/design/run-orchestrator.md §3.23 to §3.25, catalog §3.27):
#   - spring-batch            : java -XX:MaxRAMPercentage=70 -jar /workspace/files/<jar> ...
#   - spring-cloud-data-flow  : task = like spring-batch; stream = one Deployment per application,
#                               without SCDF server (D-O6)
#   - akka-data-pipeline      : through Apache Pekko (Apache-2.0; Akka is under BSL, discarded),
#                               java -cp /workspace/files/<jar> "$GRAAL_MAIN_CLASS"
# The image carries NO application library: Spring, Pekko, etc. come in the user's "fat"
# jar, placed by the `fetch` init in /workspace/files.
#
# Pod contract (§2.6, §6.4): command = /usr/bin/tini -g -- /bin/sh /opt/graal/run/entrypoint.sh <role>;
# tini as PID 1 (relays SIGTERM to the group, exit code of the child), curl for the unseal init
# and the s3-credentials script. Numeric uid/gid 10001 (runAsNonRoot verifiable by the kubelet).
# Nothing writes outside HOME, /tmp and /workspace: compatible with readOnlyRootFilesystem (the JVM puts
# hsperfdata in /tmp).
FROM eclipse-temurin:21.0.13.1_2-jre-noble@sha256:d8c4be3c3bfbb003cf84ce7ad32dd73533cee8f21bd8a0a1f9a38eaddcdfd443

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
# CVE-2026-114938 (CRITICAL, OpenJDK, JIT compiler on x86-64 AVX-512 VBMI): JDK of 2026-11-17 at least
# (11.0.33.1, 17.0.21.1, 21.0.13.1, 25.0.5.1). Guard: the build fails if the JVM is not at this version.
RUN /opt/java/openjdk/bin/java -version 2>&1 | grep -q 'version "21\.0\.13\.1' || { echo "expected JDK 21.0.13.1" >&2; /opt/java/openjdk/bin/java -version >&2; exit 1; }

# CVE-2026-114820 (CVSS 9.1, OpenJDK advisory of 2026-10-24, JDK-8395690): the keys of eight eMudhra
# intermediates are compromised; a JVM that trusts the emSign roots accepts a forged certificate.
# trivy does not see a JRE installed from an archive: no report flagged it. Procedure of
# https://openjdk.org/emudhra, same recipe as backend/Dockerfile (#801): removal BY PATTERN (alias or
# subject: Temurin's aliases are derived from the subject), then a guard: the build fails if the store is
# unreadable or if an eMudhra/emSign/"AAA Certificate Services" entry remains in it.
# Measured on 2026-11-11 in the pinned image (sha256:60da6a63…): Temurin 21.0.12.1+1, 118 entries, 4 of them
# emSign → 114.
# To be removed when the JRE ships JDK-8395690.
RUN ks=/opt/java/openjdk/lib/security/cacerts; \
    kt() { /opt/java/openjdk/bin/keytool -J-Duser.language=en -storepass changeit -keystore "$ks" "$@"; }; \
    kt -list >/dev/null \
    && kt -list -v \
       | awk '/^Alias name: /{a=substr($0,13)} /^Owner: /{if (tolower(a" "$0) ~ /emudhra|emsign|aaa certificate services/) print a}' \
       | while IFS= read -r a; do kt -delete -alias "$a" || exit 1; done \
    && ! kt -list -v | grep -iqE 'emudhra|emsign|AAA Certificate Services'

ENV HOME=/home/graal
WORKDIR /home/graal
USER 10001:10001

# The base ENTRYPOINT (/__cacert_entrypoint.sh) imports CAs into the JRE keystore, which
# requires root: replaced by tini. In a pod, `command` replaces it anyway (§6.4).
ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["java", "-version"]
