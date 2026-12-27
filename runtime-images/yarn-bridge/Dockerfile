# SPDX-License-Identifier: Apache-2.0
# yarn-bridge — graal’s YARN bridge (ADR 0054): an EMULATED ResourceManager and MapReduce history server,
# served by the Hadoop 3.4.3 RPC server (protobuf, SASL TOKEN), so that a stock Hadoop client submits
# `hadoop jar …` to graal as to a YARN cluster; and the RUN side (graal.systems.yarn.LocalReplay), which
# executes the submitted application in the pod of its run (local mode, D1). A single image: the bridge
# Deployment (graal namespace, no Kubernetes permission, no credential towards graal-api) and the runs.
#
# Pod contract (§6.4): tini as PID 1, curl, uid/gid 10001; writes to /tmp, HOME and /workspace.
#
# Hadoop is installed DIRECTLY in the final image, by the same two RUN as runtime-images/hadoop
# (word for word): no more "fetch" stage copied over by COPY --from (see below, Kaniko OOM).

# --- stage 1: compilation of the bridge against the jars of THIS distribution (Java 11 bytecode) ---
# Same archive, same hash as below; only the jars of the four modules are extracted (the
# rest is useless to javac; with --wildcards, "*" crosses "/": lib/ included), the archive
# is deleted in the same RUN.
FROM maven:3.9.16-eclipse-temurin-17-noble@sha256:f1ab639371711ac150c8e344bff7d39d8161c17a531b5dd653d3fa03af554807 AS build
COPY src /src
RUN set -eu; \
    p=hadoop/common/hadoop-3.4.3/hadoop-3.4.3.tar.gz; \
    curl -fsSL -o /tmp/hadoop.tgz "https://dlcdn.apache.org/$p" \
        || curl -fsSL -o /tmp/hadoop.tgz "https://archive.apache.org/dist/$p"; \
    echo "ca65b67a9cdad27b3aa1cb81496a3136de572bab3e8f2289c2aade965f687353  /tmp/hadoop.tgz" | sha256sum -c -; \
    mkdir -p /opt/hadoop; \
    tar -xzf /tmp/hadoop.tgz -C /opt/hadoop --strip-components=1 --no-same-owner --wildcards \
        'hadoop-3.4.3/share/hadoop/common/*.jar' \
        'hadoop-3.4.3/share/hadoop/yarn/*.jar' \
        'hadoop-3.4.3/share/hadoop/mapreduce/*.jar' \
        'hadoop-3.4.3/share/hadoop/hdfs/*.jar'; \
    rm /tmp/hadoop.tgz; \
    cp=$(find /opt/hadoop/share/hadoop/common /opt/hadoop/share/hadoop/yarn /opt/hadoop/share/hadoop/mapreduce \
              /opt/hadoop/share/hadoop/hdfs -maxdepth 2 -name '*.jar' | grep -v -e sources -e tests | sort | tr '\n' ':'); \
    mkdir -p /classes /out; \
    javac --release 11 -nowarn -encoding UTF-8 -cp "$cp" -d /classes $(find /src -name '*.java' | sort); \
    jar --create --file /out/yarn-bridge.jar -C /classes .; \
    rm -rf /opt/hadoop /classes

# --- stage 2: final image (same base, same packages and same Hadoop RUN as runtime-images/hadoop) ---
# PySpark on YARN (ADR 0054, phase 2): the driver (ApplicationMaster) and the executors launch `python3`. Python 3.11
# (supported by Spark 3.5) copied from the pinned official image (the same as runtime-images/sas), /usr/local prefix.
FROM python:3.11-slim-bookworm@sha256:a36c24f9cbdf4fd0f52d67f0823eeac19c2028c637cecc392d97f980d4fec56b AS python


FROM eclipse-temurin:11.0.33.1_1-jre-noble@sha256:da2beedfcb6fddc2bddb6b34acdcda398ecd462171a7129e39dd6377a6668c61

RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-1 \
        curl=8.5.0-2ubuntu10.17 \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd -g 10001 graal \
    && useradd -u 10001 -g graal -d /home/graal -m -s /bin/bash graal \
    && mkdir -p /workspace/files \
    && chown -R 10001:10001 /workspace /home/graal


COPY --from=python /usr/local/bin/python3.11 /usr/local/bin/python3.11
COPY --from=python /usr/local/lib/libpython3.11.so.1.0 /usr/local/lib/libpython3.11.so.1.0
COPY --from=python /usr/local/lib/python3.11 /usr/local/lib/python3.11
RUN ln -s python3.11 /usr/local/bin/python3 && ln -s libpython3.11.so.1.0 /usr/local/lib/libpython3.11.so \
    && rm -rf /usr/local/lib/python3.11/test /usr/local/lib/python3.11/site-packages/pip* \
    && ldconfig && python3 -c 'import socket, json, struct, random, operator; print("python", __import__("sys").version.split()[0])'


# SMALL LAYERS, ON PURPOSE (2026-10-15): a single "archive + jars" RUN made a layer of
# ~1.1 GB (including the AWS SDK, 720 MB in ONE file) and Kaniko died OOM at 8Gi, the cap of the
# LimitRange, on the "full filesystem" snapshot that follows it (PipelineRun runtime-hadoop-fhkpl;
# replayed outside the cluster: Kaniko v1.23.2 under --memory=8g, OOMKilled). Now: (1) the archive, already
# slimmed down, fixed (jars replaced, servers removed) in the SAME layer, the .tgz archive and the
# temporary files deleted in that RUN; (2) the AWS SDK alone in its own. No more "fetch" stage
# copied over (COPY --from, ~1.1 GB handled twice): Kaniko’s memory grows with the
# volume written (replayed on hadoop: 7.8 GB peak with two stages, OOM under 6 GB; one stage: OK).
#
# sha256 of the archive computed after verification of the .sha512 published by Apache
# (e25be7e5…c7290e1) and of the GPG signature (key 38237EE4 25050285 077DB57A D22CF846 DBB162A0,
# Steve Loughran, in the Hadoop KEYS).
#
# CRITICAL CVEs of the blocking scan (2026-10-15, PipelineRun runtime-hadoop-tbldm): netty-handler
# 4.1.127 (CVE-2026-75595) and bcprov 1.82 (CVE-2025-14813, CVE-2026-8763) shipped by the archive.
#   - the AWS SDK v2 goes from 2.35.4 (shaded netty 4.1.126) to 2.55.10 (netty 4.1.138), like spark-py;
#   - each netty 4.1.127 and bouncycastle 1.82 jar is replaced with the artifact of the SAME name in 4.1.139 /
#     1.86, verified against replacements.sha256 BEFORE use; the build FAILS if a replacement is missing
#     or if an old version remains;
#   - kafka-clients 3.9.0 (CVE-2026-111108, CVE-2026-111115), used by the optional Kafka metrics sink only, goes
#     to 4.2.2 the same way (2026-12-27; Java 11 is enough for the 4.x client);
#   - removed: the YARN "applications catalog" webapp (.war, which bundles netty and bcprov) and the
#     timeline service v2 (ATSv2 server on HBase, hbase-shaded-netty 4.1.5 = netty 4.1.97):
#     YARN SERVERS, which neither local mode nor the bridge (yarn-bridge) launches.
COPY replacements.sha256 /tmp/replacements.sha256
RUN set -eu; \
    # dlcdn (Apache's CDN) first, archive.apache.org next: the archive caps at around
    # 100 KB/s (measured on 2026-09-28: 515 MB, more than an hour) and dlcdn only keeps the
    # current versions. The digest below judges the archive, wherever it comes from.
    p=hadoop/common/hadoop-3.4.3/hadoop-3.4.3.tar.gz; \
    curl -fsSL -o /tmp/hadoop.tgz "https://dlcdn.apache.org/$p" \
        || curl -fsSL -o /tmp/hadoop.tgz "https://archive.apache.org/dist/$p"; \
    echo "ca65b67a9cdad27b3aa1cb81496a3136de572bab3e8f2289c2aade965f687353  /tmp/hadoop.tgz" | sha256sum -c -; \
    mkdir -p /opt/hadoop; \
    tar -xzf /tmp/hadoop.tgz -C /opt/hadoop --strip-components=1 --no-same-owner; \
    rm /tmp/hadoop.tgz; \
    rm -rf /opt/hadoop/share/doc /opt/hadoop/lib/native/*.a /opt/hadoop/lib/native/examples \
           /opt/hadoop/share/hadoop/client/hadoop-client-minicluster-*.jar \
           /opt/hadoop/share/hadoop/yarn/hadoop-yarn-applications-catalog-webapp-3.4.3.war \
           /opt/hadoop/share/hadoop/yarn/timelineservice; \
    m2=https://repo1.maven.org/maven2; lib=/opt/hadoop/share/hadoop/common/lib; \
    fetch() { curl -fsSL -o "$lib/$(basename "$1")" "$m2/$1"; \
              echo "$2  $lib/$(basename "$1")" | sha256sum -c -; }; \
    fetch org/apache/hadoop/hadoop-aws/3.4.3/hadoop-aws-3.4.3.jar \
          810a7fb66d613501ec28648ff4f6b6a250d324fa9ff357c9ab89a212360e0e6a; \
    fetch software/amazon/s3/analyticsaccelerator/analyticsaccelerator-s3/1.3.1/analyticsaccelerator-s3-1.3.1.jar \
          4959a9747cbb479c73c3ffbcd479bee5b014f8b2880994585a8693fb9d24675e; \
    mkdir /tmp/repl; \
    grep -v '^#' /tmp/replacements.sha256 | while read -r sha file_or_url_path; do \
      f="/tmp/repl/${file_or_url_path##*/}"; \
      curl -fsSL --retry 3 -o "$f" "$m2/$file_or_url_path"; \
      echo "$sha  $f" | sha256sum -c --quiet -; \
    done; \
    n=0; \
    for old in $(find /opt/hadoop -name 'netty-*-4.1.127.Final*.jar' -o -name 'bc*-jdk18on-1.82.jar' -o -name 'kafka-clients-3.9.0.jar'); do \
      b="$(basename "$old")"; \
      new_row="$(printf '%s' "$b" | sed -e 's/-4\.1\.127\.Final/-4.1.139.Final/' -e 's/-jdk18on-1\.82\.jar$/-jdk18on-1.86.jar/' \
        -e 's/^kafka-clients-3\.9\.0\.jar$/kafka-clients-4.2.2.jar/')"; \
      [ -f "/tmp/repl/$new_row" ] || { echo "no verified replacement for $old" >&2; exit 1; }; \
      cp "/tmp/repl/$new_row" "$(dirname "$old")/$new_row"; rm "$old"; n=$((n + 1)); \
    done; \
    echo "jars replaced: $n"; \
    [ "$n" -gt 0 ]; \
    leftovers="$(find /opt/hadoop \( -name '*4.1.127.Final*' -o -name '*-jdk18on-1.82.jar' -o -name 'kafka-clients-3.9.0.jar' -o -name 'bundle-*.jar' -o -name '*.war' \) | wc -l)"; \
    [ "$leftovers" -eq 0 ] || { echo "old versions left: $leftovers" >&2; exit 1; }; \
    rm -rf /tmp/repl /tmp/replacements.sha256

# The AWS SDK v2, ALONE in its layer (720 MB, one file).
RUN set -eu; \
    curl -fsSL -o /opt/hadoop/share/hadoop/common/lib/bundle-2.55.10.jar \
        https://repo1.maven.org/maven2/software/amazon/awssdk/bundle/2.55.10/bundle-2.55.10.jar; \
    echo "d744dfce445b2ed348b83d3429f8aaaa3b8513ee2bb15e83497de27f8703492b  /opt/hadoop/share/hadoop/common/lib/bundle-2.55.10.jar" \
        | sha256sum -c -; \
    chmod 0644 /opt/hadoop/share/hadoop/common/lib/bundle-2.55.10.jar

COPY --from=build /out/yarn-bridge.jar /opt/graal/yarn-bridge/lib/yarn-bridge.jar
COPY bin/yarn-bridge /usr/local/bin/yarn-bridge
# CVE-2026-114938 (CRITICAL, OpenJDK, JIT compiler on x86-64 AVX-512 VBMI): JDK of 2026-11-17 at least
# (11.0.33.1, 17.0.21.1, 21.0.13.1, 25.0.5.1). Guard: the build fails if the JVM is not at this version.
RUN /opt/java/openjdk/bin/java -version 2>&1 | grep -q 'version "11\.0\.33\.1' || { echo "expected JDK 11.0.33.1" >&2; /opt/java/openjdk/bin/java -version >&2; exit 1; }

# CVE-2026-114820 (CVSS 9.1, OpenJDK advisory of 2026-10-24, JDK-8395690): the keys of eight eMudhra
# intermediates are compromised; a JVM that trusts the emSign roots accepts a forged certificate.
# trivy does not see a JRE installed from an archive: no report flagged it. Procedure from
# https://openjdk.org/emudhra, same recipe as backend/Dockerfile (#801): removal BY PATTERN (alias or
# subject: Temurin aliases are derived from the subject), then a guard — the build fails if the store is
# unreadable or if an eMudhra/emSign/"AAA Certificate Services" entry remains.
# Measured on 2026-11-11 in the pinned images (sha256:3942e688… and 42baf06b…): Temurin 11.0.32.1+1,
# 118 entries including 4 emSign → 114.
# To be removed when the JRE includes JDK-8395690.
RUN ks=/opt/java/openjdk/lib/security/cacerts; \
    kt() { /opt/java/openjdk/bin/keytool -J-Duser.language=en -storepass changeit -keystore "$ks" "$@"; }; \
    kt -list >/dev/null \
    && kt -list -v \
       | awk '/^Alias name: /{a=substr($0,13)} /^Owner: /{if (tolower(a" "$0) ~ /emudhra|emsign|aaa certificate services/) print a}' \
       | while IFS= read -r a; do kt -delete -alias "$a" || exit 1; done \
    && ! kt -list -v | grep -iqE 'emudhra|emsign|AAA Certificate Services'

ENV HOME=/home/graal \
    HADOOP_HOME=/opt/hadoop \
    HADOOP_CONF_DIR=/opt/hadoop/etc/hadoop \
    HADOOP_LOG_DIR=/tmp/hadoop-log \
    HADOOP_PID_DIR=/tmp \
    PATH=/opt/hadoop/bin:/opt/java/openjdk/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
WORKDIR /home/graal
USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["yarn-bridge"]
