# SPDX-License-Identifier: Apache-2.0
# metabase — Metabase OSS workspace (docs/design/run-orchestrator.md §4.2; catalog
# §3.27). Base: official Metabase image v0.63.18.2 (Alpine 3.24, Temurin JRE 25),
# its code UNMODIFIED. curl is in the base (8.22.0-r0, frozen by the digest): the
# build VERIFIES that version (apk database) and runs curl, and fails if the base changes.
#
# LICENSE: Metabase OSS is under AGPL-3.0. The image is distributed separately, without
# modifying the software (only uid, tini, variables): to be stated in
# runtime-images/README.md, not blocking. Metabase SSO/JWT authentication is
# reserved to the paid editions (commercial license): the workspace keeps a local account.
#
# Contract (§4.2): `java -jar metabase.jar` on 127.0.0.1:3000 (MB_JETTY_HOST) behind
# `guard` (8443); ephemeral H2 application database and plugins in /tmp/metabase:
# compatible with readOnlyRootFilesystem.
#
# Deviations from the base: tini (PID 1); uid/gid 10001 (the base runs as root and only switches
# user if MUID/MGID are set); direct java command instead of
# /app/run_metabase.sh; telemetry and update check turned off.
FROM eclipse-temurin:25.0.5.1_2-jre-alpine@sha256:69c2a26e9894016e274c880fa542956d005b3755f84db765145185e87405bd89 AS jre
FROM metabase/metabase:v0.63.18.2@sha256:ca6d63cbedfd0a66a3c0239ac79a9df5f7ef3f2455027ab97e3bb26cbf281999

LABEL org.opencontainers.image.title="graal-runtime/metabase" \
      org.opencontainers.image.licenses="AGPL-3.0-only"

USER root

# OpenShift (arbitrary UID, GID 0): writable paths as 10001:0, g=u (register F9.5, 2026-10-10).
# CVE-2026-111497 (CRITICAL, brotli decoder): the base ships brotli-libs 1.2.0; Alpine publishes 1.2.1-r0
# (checked on 2026-11-08). Same fix as web/apps/console/docker/Dockerfile; remove it when the base
# ships >= 1.2.1-r0. The .trivyignore.yaml exception expires on 2026-11-21.
RUN apk add --no-cache tini=0.19.0-r3 \
    && ln -s /sbin/tini /usr/bin/tini \
    && test "$(awk '/^P:/ { p = substr($0, 3) } /^V:/ && p == "curl" { print substr($0, 3) }' /lib/apk/db/installed)" = "8.22.0-r0" \
    && curl --version >/dev/null \
    && addgroup -g 10001 graal \
    && adduser -D -u 10001 -G graal -h /home/graal -s /bin/bash graal \
    && chown -R 10001:0 /home/graal \
    && chmod -R g=u /home/graal \
    && apk upgrade --no-cache brotli-libs \
    && [ "$(apk version -t "$(apk info -e -v brotli-libs | sed 's/^brotli-libs-//')" 1.2.1-r0)" != "<" ]
# CVE-2026-114938 (CRITICAL, OpenJDK, JIT compiler on x86-64 AVX-512 VBMI): JDK of 2026-11-17 at least
# (11.0.33.1, 17.0.21.1, 21.0.13.1, 25.0.5.1). Guard: the build fails if the JVM is not at this version.
# metabase/metabase:v0.63.18.2 ships Temurin 25.0.4 (musl): replaced, same path.
RUN rm -rf /opt/java/openjdk
COPY --from=jre /opt/java/openjdk /opt/java/openjdk
RUN /opt/java/openjdk/bin/java -version 2>&1 | grep -q 'version "25\.0\.5\.1' || { echo "expected JDK 25.0.5.1" >&2; /opt/java/openjdk/bin/java -version >&2; exit 1; }

# CVE-2026-114820 (CVSS 9.1, OpenJDK advisory of 2026-10-24, JDK-8395690): the keys of eight eMudhra
# intermediates are compromised; a JVM that trusts the emSign roots accepts a forged certificate.
# trivy does not see a JRE installed from an archive: no report flagged it. Procedure from
# https://openjdk.org/emudhra, same recipe as backend/Dockerfile (#801): removal BY PATTERN (alias or
# subject: Temurin aliases are derived from the subject), then a guard — the build fails if the store is
# unreadable or if an eMudhra/emSign/"AAA Certificate Services" entry remains.
# Measured on 2026-11-11 in the pinned image (sha256:d9805da1…): Temurin 25.0.4+7 and TWO Java
# stores, the JRE one (118 entries including 4 emSign → 114) and Alpine’s /etc/ssl/certs/java/cacerts (123
# including 4 → 119), read if a -Djavax.net.ssl.trustStore points to it: both. The system store
# (/usr/share/ca-certificates, CVE-2026-114406) is not touched here.
# To be removed when the JRE includes JDK-8395690.
RUN for ks in /opt/java/openjdk/lib/security/cacerts /etc/ssl/certs/java/cacerts; do \
      kt() { /opt/java/openjdk/bin/keytool -J-Duser.language=en -storepass changeit -keystore "$ks" "$@"; }; \
      kt -list >/dev/null \
      && kt -list -v \
         | awk '/^Alias name: /{a=substr($0,13)} /^Owner: /{if (tolower(a" "$0) ~ /emudhra|emsign|aaa certificate services/) print a}' \
         | while IFS= read -r a; do kt -delete -alias "$a" || exit 1; done \
      && ! kt -list -v | grep -iqE 'emudhra|emsign|AAA Certificate Services' \
      || { echo "store $ks: eMudhra removal failed" >&2; exit 1; }; \
    done

ENV HOME=/home/graal \
    MB_JETTY_HOST=127.0.0.1 \
    MB_JETTY_PORT=3000 \
    MB_DB_TYPE=h2 \
    MB_DB_FILE=/tmp/metabase/metabase.db \
    MB_PLUGINS_DIR=/tmp/metabase/plugins \
    MB_CHECK_FOR_UPDATES=false \
    MB_ANON_TRACKING_ENABLED=false
WORKDIR /home/graal
USER 10001:10001

EXPOSE 3000
ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["java", "-XX:+IgnoreUnrecognizedVMOptions", "-Dfile.encoding=UTF-8", "-Djava.io.tmpdir=/tmp", "-jar", "/app/metabase.jar"]
