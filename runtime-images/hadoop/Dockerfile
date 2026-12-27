# SPDX-License-Identifier: Apache-2.0
# hadoop: runtime of the `hadoop` (command), `mapreduce` and, with reservations, `sqoop` types
# (docs/design/run-orchestrator.md §3.18 to §3.20, catalog §3.27). LOCAL mode (v1):
# mapreduce.framework.name=local (default of mapred-default.xml); fs.defaultFS stays file:/// (default,
# NO run sets it). S3 is named as s3a://<bucket>: for apachehadoop/apachemapreduce, graal-api
# (HadoopS3Access, 2026-10-19) copies etc/hadoop under /tmp and writes there a core-site.xml WITHOUT credentials
# (endpoint, region, path style, EnvironmentVariableCredentialsProvider provider); the bucket keys
# arrive as AWS_ACCESS_KEY_ID/AWS_SECRET_ACCESS_KEY through secretKeyRef of the run's Secret (ADR 0025).
# The run script is backend/app/src/main/resources/templates/hadoop.jar.run.sh.ftl (+ hadoop.env.sh.ftl):
#   apachehadoop / apachemapreduce: hadoop jar /workspace/<jar> [<class>] [-D k=v…] <parameters>
#
# Contents: JRE 11 (Hadoop 3.4 only supports Java 8 and 11 at run time), Hadoop 3.4.3
# (client, HDFS client, MapReduce, YARN client for the L-G3 bridge), and S3A: hadoop-aws 3.4.3 +
# AWS SDK v2 `bundle` + analyticsaccelerator-s3 1.3.1, versions read from the
# hadoop-project-3.4.3 POM (properties aws-java-sdk-v2.version and amazon-s3-analyticsaccelerator-s3.version),
# not guessed, except the bundle, raised from 2.35.4 to 2.55.10 on 2026-10-15 (shaded netty, see below).
# Since 3.4.2 the binary archive no longer ships hadoop-aws or the AWS SDK.
#
# SQOOP 1.4.7 IS NOT IN THE IMAGE: incompatible with Hadoop 3.4, measured on 2026-09-28 (import
# H2 -> local file in local mode, on this same Hadoop 3.4.3 / JDK 11). Sqoop 1.4.7 (only binary:
# bin__hadoop-2.6.0) parses its options by reflection on commons-cli 1.2
# (Option.addValueForProcessing, absent from commons-cli 1.9 shipped by Hadoop 3.4: "Missing
# argument for option: driver"); putting commons-cli 1.2 back in front breaks Hadoop itself
# (GenericOptionsParser -> NoSuchMethodError Option.builder, commons-cli API >= 1.3). No
# flat classpath satisfies both without patching Sqoop (project in the Attic since 2021). So the
# recommendation of the bridge file is applied (yarn-bridge.md §6, decision Q8): `sqoop` = Spark
# JDBC facade on the `spark` image. Without Sqoop, neither a JDK (Sqoop's codegen through javac) nor JDBC
# drivers here.
#
# Pod contract (§6.4): tini as PID 1, curl, uid/gid 10001; writes to /tmp (hadoop.tmp.dir =
# /tmp/hadoop-${user.name}, local directories of MapReduce), HOME and /workspace only.

FROM eclipse-temurin:11.0.33.1_1-jre-noble@sha256:da2beedfcb6fddc2bddb6b34acdcda398ecd462171a7129e39dd6377a6668c61

# Pinned Ubuntu 24.04 packages (curl is already in the base, its version is frozen).
# OpenShift (arbitrary UID, GID 0): writable paths as 10001:0, g=u (register F9.5, 2026-10-10).
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-1 \
        curl=8.5.0-2ubuntu10.17 \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd -g 10001 graal \
    && useradd -u 10001 -g graal -d /home/graal -m -s /bin/bash graal \
    && mkdir -p /workspace/files \
    && chown -R 10001:0 /workspace /home/graal \
    && chmod -R g=u /workspace /home/graal

# SMALL LAYERS, ON PURPOSE (2026-10-15): a single "archive + jars" RUN made a layer of
# ~1.1 GB (of which the AWS SDK, 720 MB in ONE file) and Kaniko died OOM at 8Gi, the LimitRange
# cap, on the "full filesystem" snapshot that follows it (PipelineRun runtime-hadoop-fhkpl;
# replayed outside the cluster: Kaniko v1.23.2 under --memory=8g, OOMKilled). Now: (1) the archive, already
# slimmed, fixed (jars replaced, servers removed) in the SAME layer, the .tgz archive and the
# temporary files erased in that RUN; (2) the AWS SDK alone in its own. And ONE SINGLE stage:
# the former "fetch" stage copied by COPY --from made Kaniko handle ~1.1 GB twice,
# and its memory grows with the volume written (replayed: 7.8 GB peak with two stages, OOM under 6 GB).
# No layer rewrites what a previous one put down (no duplicate).
#
# sha256 of the archive computed after checking the .sha512 published by Apache
# (e25be7e5…c7290e1) and the GPG signature (key 38237EE4 25050285 077DB57A D22CF846 DBB162A0,
# Steve Loughran, in Hadoop's KEYS).
#
# CRITICAL CVEs of the blocking scan (2026-10-15, PipelineRun runtime-hadoop-tbldm): netty-handler
# 4.1.127 (CVE-2026-75595) and bcprov 1.82 (CVE-2025-14813, CVE-2026-8763) shipped by the archive.
#   - the AWS SDK v2 goes from 2.35.4 (shaded netty 4.1.126) to 2.55.10 (netty 4.1.138), like spark-py;
#   - each netty 4.1.127 and bouncycastle 1.82 jar is replaced with the artifact of the SAME name in 4.1.139 /
#     1.86, checked against replacements.sha256 BEFORE use; the build FAILS if a replacement is missing
#     or if an old version remains;
#   - kafka-clients 3.9.0 (CVE-2026-111108, CVE-2026-111115), used by the optional Kafka metrics sink only, goes
#     to 4.2.2 the same way (2026-12-27; Java 11 is enough for the 4.x client);
#   - deleted: YARN's "applications catalog" webapp (.war, which bundles netty and bcprov) and the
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
# root:root, read only for 10001; etc/hadoop is replaced by a mount (HADOOP_CONF_DIR).
RUN set -eu; \
    curl -fsSL -o /opt/hadoop/share/hadoop/common/lib/bundle-2.55.10.jar \
        https://repo1.maven.org/maven2/software/amazon/awssdk/bundle/2.55.10/bundle-2.55.10.jar; \
    echo "d744dfce445b2ed348b83d3429f8aaaa3b8513ee2bb15e83497de27f8703492b  /opt/hadoop/share/hadoop/common/lib/bundle-2.55.10.jar" \
        | sha256sum -c -; \
    chmod 0644 /opt/hadoop/share/hadoop/common/lib/bundle-2.55.10.jar

# CVE-2026-114938 (CRITICAL, OpenJDK, JIT compiler on x86-64 AVX-512 VBMI): JDK of 2026-11-17 at least
# (11.0.33.1, 17.0.21.1, 21.0.13.1, 25.0.5.1). Guard: the build fails if the JVM is not at this version.
RUN /opt/java/openjdk/bin/java -version 2>&1 | grep -q 'version "11\.0\.33\.1' || { echo "expected JDK 11.0.33.1" >&2; /opt/java/openjdk/bin/java -version >&2; exit 1; }

# CVE-2026-114820 (CVSS 9.1, OpenJDK advisory of 2026-10-24, JDK-8395690): the keys of eight eMudhra
# intermediates are compromised; a JVM that trusts the emSign roots accepts a forged certificate.
# trivy does not see a JRE installed from an archive: no report flagged it. Procedure of
# https://openjdk.org/emudhra, same recipe as backend/Dockerfile (#801): removal BY PATTERN (alias or
# subject: Temurin's aliases are derived from the subject), then a guard: the build fails if the store is
# unreadable or if an eMudhra/emSign/"AAA Certificate Services" entry remains in it.
# Measured on 2026-11-11 in the pinned image (sha256:be87164d…): Temurin 11.0.32.1+1, 118 entries, 4 of them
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
    HADOOP_HOME=/opt/hadoop \
    HADOOP_CONF_DIR=/opt/hadoop/etc/hadoop \
    HADOOP_LOG_DIR=/tmp/hadoop-log \
    HADOOP_PID_DIR=/tmp \
    PATH=/opt/hadoop/bin:/opt/java/openjdk/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
WORKDIR /home/graal
USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["hadoop", "version"]
