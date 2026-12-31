# SPDX-License-Identifier: Apache-2.0
# trino — the Trino of the PLATFORM (ADR 0020), derived from the byte-for-byte copy of
# trinodb/trino:483, with netty 4.2.18.Final instead of the
# 4.2.16.Final bundled by 15 plugins (including iceberg): CVE-2026-75595 (netty-handler, fixed
# in 4.2.17), whose .trivyignore.yaml exception expired on 2026-10-17 with no Trino 484 published.
#
# It is not a workload image: the conventions of runtime-images/README.md that target
# graal-run pods do not all apply (see the "trino" section of the README). We keep
# the identity, entrypoint and layout of the upstream image: only the jars named here change.
#
# Replacement: each jar `<prefix>_<artifact>-4.2.16.Final[-<classifier>].jar` of
# /usr/lib/trino (prefix `io.netty`, or TRUNCATED by upstream on long names: `i...y`, `io...y` —
# the linux-x86_64 epoll, the one of our nodes, is one of those; the prefix is kept) is replaced with the 4.2.18.Final artifact of the SAME name and SAME classifier,
# downloaded from Maven Central and verified against netty.sha256 BEFORE any use. The build FAILS if a
# 4.2.16 jar has no entry in the list, if a hash differs, or if a 4.2.16 remains.
#
# Since 2026-12-27, other libraries are replaced the same way (jars.sha256), the FULL name kept:
#   - httpclient5 5.6.2 -> 5.6.4: CVE-2026-71290 (CRITICAL, TLS host name verification);
#   - kafka-clients 4.3.1 -> 4.3.2: CVE-2026-111108 and CVE-2026-111115 (CRITICAL, denial of service);
#   - brotli4j 1.23.0 -> 1.24.0 with its natives (2026-12-31): GHSA-x524-jrqf-vwq6 (CRITICAL, brotli decoder).
# The `clickhouse` plugin is REMOVED: its JDBC driver melts httpclient5 5.4.4 into its own jar, which cannot be
# replaced from outside. The platform configures only the iceberg, hive and tpch connectors.
#
# BASE: the upstream image, pinned by the digest of its linux/amd64 manifest (the one of the copy the operator’s
# CI makes into its registry). Through the multi-architecture index:
#   --build-arg BASE=trinodb/trino@sha256:db58cc93e593a2706553745f276bb119c9810e69918be56ecde088ba7ccb0534
# (the upstream index, which resolves on amd64 to this same manifest).
ARG BASE=trinodb/trino:483@sha256:fca43d1fdfdcd45f36b791f7117a47f8ce69c58232e5398bfdb8539cd28e778b
FROM eclipse-temurin:25.0.5.1_2-jdk@sha256:eb239215d8ac266fa3bee3a79b24274dcfb53ce7e762d24d2147685435b1aaec AS jdk
FROM ${BASE}

USER 1000:1000
COPY --chown=1000:1000 netty.sha256 /tmp/netty.sha256
RUN set -eu; \
    cd /tmp; mkdir netty; \
    grep -v '^#' netty.sha256 | while read -r sha art cls; do \
      f="${art}-4.2.18.Final$( [ "$cls" = - ] || printf -- '-%s' "$cls").jar"; \
      curl -fsSL --retry 3 -o "netty/$f" "https://repo1.maven.org/maven2/io/netty/${art}/4.2.18.Final/${f}"; \
      echo "${sha}  netty/${f}" | sha256sum -c --quiet -; \
    done; \
    n=0; \
    for old in $(find /usr/lib/trino -name '*_netty-*-4.2.16.Final*.jar'); do \
      b="$(basename "$old")"; prefixe="${b%%_netty-*}_"; reste="${b#"$prefixe"}"; \
      new_row="$(printf '%s' "$reste" | sed 's/-4\.2\.16\.Final/-4.2.18.Final/')"; \
      [ -f "netty/$new_row" ] || { echo "no verified replacement for $b" >&2; exit 1; }; \
      cp "netty/$new_row" "$(dirname "$old")/${prefixe}${new_row}"; rm "$old"; n=$((n + 1)); \
    done; \
    echo "netty jars replaced: $n"; \
    [ "$n" -gt 0 ]; \
    leftovers="$(find /usr/lib/trino -name '*netty*4.2.16*' | wc -l)"; \
    [ "$leftovers" -eq 0 ] || { echo "netty 4.2.16 jars left: $leftovers" >&2; exit 1; }; \
    rm -rf /tmp/netty /tmp/netty.sha256

COPY --chown=1000:1000 jars.sha256 /tmp/jars.sha256
RUN set -eu; \
    rm -rf /usr/lib/trino/plugin/clickhouse; \
    cd /tmp; \
    grep -v '^#' jars.sha256 | while read -r sha path old new; do \
      art="$(basename "$path")"; \
      curl -fsSL --retry 3 -o "$art.jar" "https://repo1.maven.org/maven2/${path}/${new}/${art}-${new}.jar"; \
      echo "${sha}  ${art}.jar" | sha256sum -c --quiet -; \
      find /usr/lib/trino -name "*_${art}-${old}.jar" > found; \
      [ -s found ] || { echo "${art} ${old} not found: the base changed, read this file again" >&2; exit 1; }; \
      while read -r jar; do cp "$art.jar" "${jar%"${old}.jar"}${new}.jar"; rm "$jar"; done < found; \
      echo "${art} ${old} -> ${new}: $(wc -l < found) jars"; \
      [ -z "$(find /usr/lib/trino -name "*_${art}-*.jar" ! -name "*_${art}-${new}.jar")" ] \
        || { echo "another version of ${art} is left" >&2; exit 1; }; \
      rm "$art.jar" found; \
    done; \
    rm jars.sha256

# CVE-2026-114820 (CVSS 9.1, OpenJDK advisory of 2026-10-24, JDK-8395690): the keys of eight eMudhra
# intermediates are compromised; a JVM that trusts the emSign roots accepts a forged certificate.
# trivy does not see a JRE installed from an archive: no report flagged it. Procedure from
# https://openjdk.org/emudhra, same recipe as backend/Dockerfile (#801): removal BY PATTERN (alias or
# subject: Temurin aliases are derived from the subject), then a guard — the build fails if the store is
# unreadable or if an eMudhra/emSign/"AAA Certificate Services" entry remains.
# Measured on 2026-11-11 in the pinned image (sha256:a9e76033…): upstream Temurin JDK 25.0.3+9
# ($JAVA_HOME = /usr/lib/jvm/jdk-25.0.3+9, 144 entries including 4 emSign → 140) and the Java store of the
# UBI system (/etc/pki/ca-trust/extracted/java/cacerts, 146 including 4 → 142), read if a
# -Djavax.net.ssl.trustStore points to it: both. root for the duration of the RUN, then the upstream identity.
# To be removed when the JRE includes JDK-8395690.
USER root
# CVE-2026-114938 (CRITICAL, OpenJDK, JIT compiler on x86-64 AVX-512 VBMI): JDK of 2026-11-17 at least
# (11.0.33.1, 17.0.21.1, 21.0.13.1, 25.0.5.1). Guard: the build fails if the JVM is not at this version.
# trino 483 ships Temurin 25.0.3+9: replaced with 25.0.5.1+2 (new JAVA_HOME, the old one deleted).
COPY --from=jdk /opt/java/openjdk /usr/lib/jvm/jdk-25.0.5.1+2
RUN rm -rf /usr/lib/jvm/jdk-25.0.3+9
ENV JAVA_HOME=/usr/lib/jvm/jdk-25.0.5.1+2 \
    PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/usr/lib/jvm/jdk-25.0.5.1+2/bin
RUN /usr/lib/jvm/jdk-25.0.5.1+2/bin/java -version 2>&1 | grep -q 'version "25\.0\.5\.1' || { echo "expected JDK 25.0.5.1" >&2; /usr/lib/jvm/jdk-25.0.5.1+2/bin/java -version >&2; exit 1; }

RUN for ks in "$JAVA_HOME/lib/security/cacerts" /etc/pki/ca-trust/extracted/java/cacerts; do \
      kt() { "$JAVA_HOME/bin/keytool" -J-Duser.language=en -storepass changeit -keystore "$ks" "$@"; }; \
      kt -list >/dev/null \
      && kt -list -v \
         | awk '/^Alias name: /{a=substr($0,13)} /^Owner: /{if (tolower(a" "$0) ~ /emudhra|emsign|aaa certificate services/) print a}' \
         | while IFS= read -r a; do kt -delete -alias "$a" || exit 1; done \
      && ! kt -list -v | grep -iqE 'emudhra|emsign|AAA Certificate Services' \
      || { echo "store $ks: eMudhra removal failed" >&2; exit 1; }; \
    done

USER 1000:1000
