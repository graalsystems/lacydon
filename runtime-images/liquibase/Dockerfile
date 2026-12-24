# SPDX-License-Identifier: Apache-2.0
# liquibase — runtime of the `database-migration` type (docs/design/run-orchestrator.md §3.15,
# catalog §3.27): JRE 21 + Liquibase 4.33.0 + free JDBC drivers (PostgreSQL, MariaDB). MariaDB Connector/J
# (LGPL-2.1) ALSO serves MySQL (URL jdbc:mariadb://, JdbcUtils backend; proven against mysql:8.4 on 2026-11-12):
# Oracle’s Connector/J (GPLv2 + Universal FOSS Exception) does not go into this public image (README).
# Startup (record §3.15): `liquibase --defaults-file=/opt/graal/run/liquibase.properties update`,
# password through LIQUIBASE_COMMAND_PASSWORD (unseal), never in the ConfigMap.
#
# LICENSE: Liquibase 5.x is under FSL-1.1-ALv2 (Functional Source License), hence excluded; 4.33.0 is
# the last 4.x, under Apache-2.0 (see pom.xml). The official archive is not used (it
# bundles liquibase-commercial, proprietary, and non-free drivers): the jars are resolved
# from Maven Central (`deps` stage) and each one is verified against lib.sha256 (exact list: one jar
# more or less fails the build). Proprietary drivers (Oracle, SQL Server, DB2): not
# included; they are added at run time through --classpath if their license allows it.
#
# Pod contract (§6.4): tini as PID 1, curl, git, jq, uid/gid 10001. Liquibase writes only to /tmp
# (java.io.tmpdir): compatible with readOnlyRootFilesystem. The anonymous usage statistics that
# Liquibase sends by default since 4.30 are turned off (graal-run egress is closed anyway).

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
        -DincludeScope=runtime -DoutputDirectory=/opt/liquibase/lib; \
    (cd /tmp/m2 && sha256sum -c --quiet --strict /build/plugins.sha256); \
    cd /opt/liquibase/lib; \
    sha256sum *.jar | LC_ALL=C sort -k2 | diff -u /build/lib.sha256 -

# --- stage 2: final image ---
FROM eclipse-temurin:21.0.13.1_2-jre-noble@sha256:d8c4be3c3bfbb003cf84ce7ad32dd73533cee8f21bd8a0a1f9a38eaddcdfd443

# Pinned Ubuntu 24.04 packages (curl is already in the base, its version is frozen).
# git and jq (2026-10-06): the run script (database-migration.run.sh.ftl backend) clones the changelog
# repository (`git clone`) and reads the identity token (`jq`). The image published at SHA 9ff29ca0
# had neither: no database-migration run could succeed (measured on k3d).
# OpenShift (arbitrary UID, GID 0): writable paths as 10001:0, g=u (register F9.5, 2026-10-10).
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-1 \
        curl=8.5.0-2ubuntu10.16 \
        git=1:2.43.0-1ubuntu7.5 \
        jq=1.7.1-3ubuntu0.24.04.3 \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd -g 10001 graal \
    && useradd -u 10001 -g graal -d /home/graal -m -s /bin/bash graal \
    && mkdir -p /workspace/files \
    && chown -R 10001:0 /workspace /home/graal \
    && chmod -R g=u /workspace /home/graal

COPY --from=deps /opt/liquibase/lib /opt/liquibase/lib
COPY --chmod=0755 liquibase /usr/local/bin/liquibase
# CVE-2026-114938 (CRITICAL, OpenJDK, JIT compiler on x86-64 AVX-512 VBMI): JDK of 2026-11-17 at least
# (11.0.33.1, 17.0.21.1, 21.0.13.1, 25.0.5.1). Guard: the build fails if the JVM is not at this version.
RUN /opt/java/openjdk/bin/java -version 2>&1 | grep -q 'version "21\.0\.13\.1' || { echo "expected JDK 21.0.13.1" >&2; /opt/java/openjdk/bin/java -version >&2; exit 1; }

# CVE-2026-114820 (CVSS 9.1, OpenJDK advisory of 2026-10-24, JDK-8395690): the keys of eight eMudhra
# intermediates are compromised; a JVM that trusts the emSign roots accepts a forged certificate.
# trivy does not see a JRE installed from an archive: no report flagged it. Procedure from
# https://openjdk.org/emudhra, same recipe as backend/Dockerfile (#801): removal BY PATTERN (alias or
# subject: Temurin aliases are derived from the subject), then a guard — the build fails if the store is
# unreadable or if an eMudhra/emSign/"AAA Certificate Services" entry remains.
# Measured on 2026-11-11 in the pinned image (sha256:b0c11cc6…): Temurin 21.0.12.1+1, 118 entries including 4
# emSign → 114.
# To be removed when the JRE includes JDK-8395690.
RUN ks=/opt/java/openjdk/lib/security/cacerts; \
    kt() { /opt/java/openjdk/bin/keytool -J-Duser.language=en -storepass changeit -keystore "$ks" "$@"; }; \
    kt -list >/dev/null \
    && kt -list -v \
       | awk '/^Alias name: /{a=substr($0,13)} /^Owner: /{if (tolower(a" "$0) ~ /emudhra|emsign|aaa certificate services/) print a}' \
       | while IFS= read -r a; do kt -delete -alias "$a" || exit 1; done \
    && ! kt -list -v | grep -iqE 'emudhra|emsign|AAA Certificate Services'

ENV HOME=/home/graal \
    LIQUIBASE_HOME=/opt/liquibase \
    LIQUIBASE_ANALYTICS_ENABLED=false
WORKDIR /home/graal
USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["liquibase", "--version"]
