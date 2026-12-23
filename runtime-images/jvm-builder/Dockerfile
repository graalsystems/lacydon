# SPDX-License-Identifier: Apache-2.0
# jvm-builder: image of the `compile` init of the lowcode type in flink mode (docs/design/run-orchestrator.md
# §3.4, catalog §3.27: "JDK 17 + Maven + offline repository (Beam, Flink Table API)"). The lowcode
# generator produces Java and a pom.xml (lowcode/src/etl/dag/visitors/languages/flink/buffer.py);
# the init runs `mvn -B package` in /workspace and the produced jar goes to the `main` container (§3.9).
#
# OFFLINE: graal-run's egress is closed. Everything that `mvn clean package` requires for
#   - the lowcode pom, with all the dependencies its visitors can add
#     (seed/lowcode-flink), versions replaced by the "graal" profile of settings.xml;
#   - a Beam 2.76.0 pipeline as a standalone jar, Direct and Flink 1.20 runners (seed/beam);
# is put down at BUILD (`seed` stage) from the exact list repo.sha256 (2057 .jar and .pom from Maven
# Central): curl, then sha256sum -c BEFORE the first `mvn`, plugins included, nothing downloaded
# is executed without having been verified. The two projects of seed/ are then built OFFLINE
# (-o): what would be missing from the list makes the build fail instead of being downloaded; the
# final repository is compared again with repo.sha256 (one file more, less or modified: failure).
# At run time, Maven reads this repository read only
# (`maven.repo.local.tail`, settings.xml) and writes only to HOME (~/.m2) and /workspace.
# To add a dependency: add it to a project of seed/, rebuild, regenerate repo.sha256.
#
# Size: since 2026-10-15 the lowcode template no longer pulls hadoop-client, hadoop-aws (AWS SDK
# `bundle`, ~690 MB) or flink-test-utils, useless to the generated Flink code (Table API only, S3 through the
# plugin of the flink image): 2468 -> 2057 files, image 1.67 GB -> 0.83 GB. repo.sha256 regenerated
# by resolving ONLINE the two projects of seed/ in this same maven image ("graal" profile).
# Pod contract (§6.4): tini as PID 1, curl, uid/gid 10001, nothing written outside HOME, /tmp, /workspace.

# --- stage 1: bootstrapping the offline repository ---
FROM maven:3.9.16-eclipse-temurin-17-noble@sha256:f1ab639371711ac150c8e344bff7d39d8161c17a531b5dd653d3fa03af554807 AS seed
# Maven Central through the platform cache (Artifact Keeper) when CI passes it
# (kaniko-build MAVEN_MIRROR_URL): same files, the sha256 below are authoritative.
ARG MAVEN_MIRROR_URL=https://repo1.maven.org/maven2
COPY settings.xml repo.sha256 /build/
COPY seed /build/seed
RUN set -eu; \
    sed -e '/maven.repo.local.tail/d' /build/settings.xml > /build/seed-settings.xml; \
    awk -v base="${MAVEN_MIRROR_URL%/}" '{ p = substr($2, 3); printf "url = \"%s/%s\"\noutput = \"/opt/graal/maven-repo/%s\"\n", base, p, p }' \
        /build/repo.sha256 > /tmp/repo.curl; \
    curl -fsSL --retry 5 --retry-all-errors --create-dirs --parallel --parallel-max 16 -K /tmp/repo.curl; \
    (cd /opt/graal/maven-repo && sha256sum -c --quiet --strict /build/repo.sha256); \
    chmod -R a+rX,go-w /opt/graal/maven-repo
# chmod: `curl --create-dirs` creates its directories as 0750 (root); without it, uid 10001 does not read
# the repository and `mvn` goes looking for maven-clean-plugin on the network (measured on 2026-09-28).
#
# TWO `RUN`s, not one: with a single one, Kaniko (CI) died OOM (8Gi, the LimitRange cap) on
# the "full filesystem" snapshot that follows download AND compilation (PipelineRun
# runtime-jvm-builder-d6bv8, 2026-10-15, three attempts). Replayed outside the cluster with Kaniko v1.23.2
# under --memory=8g and --cache=true: a single RUN -> OOMKilled; two RUNs -> image pushed. The chmod
# stays in the download RUN (redoing it after compilation would copy the whole repository
# into a new layer); offline compilation adds no .jar/.pom (diff below)
# and the second RUN checks that the whole repository stays readable.
RUN set -eu; \
    for p in lowcode-flink beam; do \
        cd /build/seed/$p; \
        mvn -B -q -o -s /build/seed-settings.xml -Dmaven.repo.local=/opt/graal/maven-repo \
            clean package; \
    done; \
    rm -rf /build/seed/lowcode-flink/target /build/seed/beam/target; \
    cd /opt/graal/maven-repo; \
    find . -type f \( -name '*.lastUpdated' -o -name 'resolver-status.properties' \) -delete; \
    find . -type f \( -name '*.jar' -o -name '*.pom' \) -print0 | LC_ALL=C sort -z | xargs -0 sha256sum \
        | diff -u /build/repo.sha256 -; \
    test -z "$(find /opt/graal/maven-repo ! -perm -a+r -print -quit)"

# --- stage 2: final image ---
FROM maven:3.9.16-eclipse-temurin-17-noble@sha256:f1ab639371711ac150c8e344bff7d39d8161c17a531b5dd653d3fa03af554807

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

COPY --from=seed /opt/graal/maven-repo /opt/graal/maven-repo
COPY settings.xml /usr/share/maven/conf/settings.xml

# MAVEN_CONFIG: the maven image sets it to /root/.m2 for its entrypoint (replaced here by tini);
# the mvn script copies it into its command line: it is pointed at the run's HOME.
# CVE-2026-114820 (CVSS 9.1, OpenJDK advisory of 2026-10-24, JDK-8395690): the keys of eight eMudhra
# intermediates are compromised; a JVM that trusts the emSign roots accepts a forged certificate.
# trivy does not see a JRE installed from an archive: no report flagged it. Procedure of
# https://openjdk.org/emudhra, same recipe as backend/Dockerfile (#801): removal BY PATTERN (alias or
# subject: Temurin's aliases are derived from the subject), then a guard: the build fails if the store is
# unreadable or if an eMudhra/emSign/"AAA Certificate Services" entry remains in it.
# Never published; base maven:3.9.16-eclipse-temurin-17-noble (sha256:f1ab6393…): Temurin JDK
# 17.0.20.1+1, 118 entries, 4 of them emSign → 114.
# To be removed when the JRE ships JDK-8395690.
RUN ks=/opt/java/openjdk/lib/security/cacerts; \
    kt() { /opt/java/openjdk/bin/keytool -J-Duser.language=en -storepass changeit -keystore "$ks" "$@"; }; \
    kt -list >/dev/null \
    && kt -list -v \
       | awk '/^Alias name: /{a=substr($0,13)} /^Owner: /{if (tolower(a" "$0) ~ /emudhra|emsign|aaa certificate services/) print a}' \
       | while IFS= read -r a; do kt -delete -alias "$a" || exit 1; done \
    && ! kt -list -v | grep -iqE 'emudhra|emsign|AAA Certificate Services'

ENV HOME=/home/graal \
    MAVEN_CONFIG=/home/graal/.m2
WORKDIR /workspace
USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["mvn", "-v"]
