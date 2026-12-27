# SPDX-License-Identifier: Apache-2.0
# spark-py — runtime of Spark jobs (`spark`, `hive`, `lowcode` pyspark types;
# run-orchestrator.md §3.3, §3.21, §3.27). Replaces
# graalsystems/spark:python-3.3.1-release-2. No k8s:// submission: local mode
# (`--master local[N]`) or the run’s own standalone master/workers/driver (§3.3).
#
# Java 17 base (the `-java17-python3` variant of the same Spark 3.5.9, same Ubuntu 22.04,
# same Python 3.10): iceberg-spark-runtime 1.12.0 is compiled for Java 17 (class
# version 61) and does not load on the Java 11 of the old base. 1.12.0 since
# 2026-12-27, same as flink and flink-beam: 1.11.0, the version of Trino 483 (ADR 0020), shades
# httpclient5 5.6.1 in its REST client (CVE-2026-71290, CRITICAL), 1.12.0 shades 5.6.4. Both
# read and write the same table format (v2 by default).
#
# Jars added to /opt/spark/jars (and, for a Hive 4.x metastore, an isolated Hive 3.1.3 client under
# /opt/graal/hive-3.1, see its block), each verified by sha256 AT BUILD:
# - Hadoop 3.4.2 instead of the base’s 3.3.4 (hadoop-client-api, hadoop-client-runtime,
#   hadoop-aws) and AWS SDK v2 (software.amazon.awssdk:bundle 2.55.10) instead of SDK v1:
#   S3A (2026-10-02). 3.3.4 shaded avro 1.7.7 (CVE-2024-47561, fixed in 1.11.4 as of
#   Hadoop 3.4.2) and SDK v1, even at 1.12.797, netty < 4.1.137
#   (CVE-2026-75595). Hadoop 3.4.2 pins bundle 2.29.52, which shades netty 4.1.115:
#   2.55.10 (netty 4.1.138). Signatures: Apache Hadoop KEYS (Ahmar Suhail), key
#   "AWS SDKs and Tools" FEB9209F…6692DADD;
# - iceberg-spark-runtime-3.5_2.12 1.12.0: Scala 2.12 like the base;
# - postgresql 42.7.13 (JDBC driver, 2026-10-02): the low-code SQL connectors (jdbc format)
#   failed with "No suitable driver". sha1 identical to the Maven Central .sha1, PGP
#   signature verified ("pgjdbc releases", 86C0 1449 0973 9E0E E3D1 B545 305F 296E AC47 556B).
# Hashes read on 2026-09-28: sha1 identical to the Maven Central .sha1,
# PGP signature verified (Iceberg: Apache Iceberg KEYS; hadoop-aws: Apache Hadoop
# KEYS; aws-java-sdk-bundle: key "AWS SDKs and Tools" FEB9209F…6692DADD),
# Iceberg sha256 identical to the published .sha256.
#
# Python: pandas and pyarrow (toPandas(), pandas UDFs) through a complete lock
# (requirements.in -> requirements.lock, transitive dependencies included), each
# wheel verified by its sha256 (--require-hashes), wheels only (--only-binary),
# nothing outside the lock (--no-deps). Ubuntu pip 22.0.2: no --root-user-action.
#
# tini (/usr/bin/tini, 0.19.0-1) and curl (7.81.0-1ubuntu1.25) are already in the
# base, frozen by its digest; the build VERIFIES these two versions (dpkg-query) and
# fails if the base changes. ENTRYPOINT = tini (PID 1, §6.4) THEN the upstream
# entrypoint /opt/entrypoint.sh: in normal mode it does `exec "$@"` (the command becomes
# the direct child of tini); it stays there for the driver/executor modes of
# Spark-on-k8s, which the legacy scheduler still uses (k8s:// submission with
# spark.kubernetes.container.image=…/spark-py:3.5.9) until the orchestrator has
# replaced it. The orchestrator pod sets its own `command` (tini included).
FROM eclipse-temurin:17.0.21.1_2-jdk@sha256:0a05b81b23c4695bbf6bfcd057feb642db27709891e77b97eedfd564800b4ffe AS jdk
FROM apache/spark:3.5.9-java17-python3@sha256:f3d6eaa8bab8ec2e38f3c3918a5b2f8b253c95bcb19f9e87ad0e0cdacf9df2d5

USER root

COPY requirements.lock /tmp/requirements.lock
# Lot L07: pyiceberg also goes into spark-py (Iceberg write of low-code PySpark by the driver):
# the same fix for remote signing as the python image (python/patch_pyiceberg_signer.py,
# PR #40), proven at build by the same race test. Exact copies, kept identical.
COPY patch_pyiceberg_signer.py test_signer_race.py /tmp/
# PyPI index: CI (the catalog's `kaniko-build`) passes the platform cache (Artifact
# Keeper on build); elsewhere, PyPI. The files served are those of PyPI: --require-hashes holds.
ARG PIP_INDEX_URL=https://pypi.org/simple/
# Client timeout: CI passes 300 s — a silent
# upstream gets the stale index of the cache served in ~30 s. Defaults = those of pip and uv.
ARG PIP_DEFAULT_TIMEOUT=15
ARG UV_HTTP_TIMEOUT=30
# OpenShift (arbitrary UID, GID 0): writable paths as 10001:0, g=u (register F9.5, 2026-10-10).
RUN set -eux; \
    test -x /usr/bin/tini; \
    test "$(dpkg-query -W -f='${Version}' tini)" = "0.19.0-1"; \
    test "$(dpkg-query -W -f='${Version}' curl)" = "7.81.0-1ubuntu1.25"; \
    curl --version >/dev/null; \
    cd /opt/spark/jars; \
    rm hadoop-client-api-3.3.4.jar hadoop-client-runtime-3.3.4.jar hadoop-yarn-server-web-proxy-3.3.4.jar; \
    curl -fsSL -o hadoop-yarn-server-web-proxy-3.4.2.jar \
      https://repo1.maven.org/maven2/org/apache/hadoop/hadoop-yarn-server-web-proxy/3.4.2/hadoop-yarn-server-web-proxy-3.4.2.jar; \
    curl -fsSL -o hadoop-client-api-3.4.2.jar \
      https://repo1.maven.org/maven2/org/apache/hadoop/hadoop-client-api/3.4.2/hadoop-client-api-3.4.2.jar; \
    curl -fsSL -o hadoop-client-runtime-3.4.2.jar \
      https://repo1.maven.org/maven2/org/apache/hadoop/hadoop-client-runtime/3.4.2/hadoop-client-runtime-3.4.2.jar; \
    curl -fsSL -o hadoop-aws-3.4.2.jar \
      https://repo1.maven.org/maven2/org/apache/hadoop/hadoop-aws/3.4.2/hadoop-aws-3.4.2.jar; \
    curl -fsSL -o bundle-2.55.10.jar \
      https://repo1.maven.org/maven2/software/amazon/awssdk/bundle/2.55.10/bundle-2.55.10.jar; \
    curl -fsSL -o iceberg-spark-runtime-3.5_2.12-1.12.0.jar \
      https://repo1.maven.org/maven2/org/apache/iceberg/iceberg-spark-runtime-3.5_2.12/1.12.0/iceberg-spark-runtime-3.5_2.12-1.12.0.jar; \
    curl -fsSL -o postgresql-42.7.13.jar \
      https://repo1.maven.org/maven2/org/postgresql/postgresql/42.7.13/postgresql-42.7.13.jar; \
# Lot L07 (2026-10-10, ADR 0070): the JDBC drivers of the other low-code DBMSs. MySQL AND MariaDB
# through MariaDB Connector/J (LGPL-2.1, unmodified jar), SQL Server through mssql-jdbc (MIT), Oracle
# through ojdbc11 (Oracle Free Use Terms). sha1 identical to the Maven Central .sha1, sha256 frozen.
    curl -fsSL -o mariadb-java-client-3.5.10.jar \
      https://repo1.maven.org/maven2/org/mariadb/jdbc/mariadb-java-client/3.5.10/mariadb-java-client-3.5.10.jar; \
    curl -fsSL -o mssql-jdbc-13.4.0.jre11.jar \
      https://repo1.maven.org/maven2/com/microsoft/sqlserver/mssql-jdbc/13.4.0.jre11/mssql-jdbc-13.4.0.jre11.jar; \
    curl -fsSL -o ojdbc11-23.26.3.0.0.jar \
      https://repo1.maven.org/maven2/com/oracle/database/jdbc/ojdbc11/23.26.3.0.0/ojdbc11-23.26.3.0.0.jar; \
# ADR 0105, lot H9 (2026-11-01): the Spark OpenLineage listener (Apache-2.0), set by the platform template
# (lineage.spark.sh.ftl, `file` transport) — never by spark-defaults.conf, which --properties-file disables.
# 1.54.0 published on 2026-10-12; sha1 identical to the Maven Central .sha1 (4aacb916…), sha256 frozen below.
    curl -fsSL -o openlineage-spark_2.12-1.54.0.jar \
      https://repo1.maven.org/maven2/io/openlineage/openlineage-spark_2.12/1.54.0/openlineage-spark_2.12-1.54.0.jar; \
    printf '%s  %s\n' \
      607c0299f4df33013bd0a0f37c8cf255c635bbaddd247b8fec68c210cc17d19f hadoop-client-api-3.4.2.jar \
      18d071c7f72f8a946677b398a57af9c7afa2dd41a81023c310f99373fec200b3 hadoop-client-runtime-3.4.2.jar \
      d2d24e6b715b5656b9d238bf13b6682a07e2004dd36aad74a73aeb854319f4d9 hadoop-aws-3.4.2.jar \
      ca3701d50a0f2c04d56a5d1d2499d0f227ad38c7a32d58e3e62e5eea6c8e25a7 hadoop-yarn-server-web-proxy-3.4.2.jar \
      d744dfce445b2ed348b83d3429f8aaaa3b8513ee2bb15e83497de27f8703492b bundle-2.55.10.jar \
      8dd8c90e54ed1a20f2461309d047a255ee56382eb7c0a46162b27a4936fd86dc iceberg-spark-runtime-3.5_2.12-1.12.0.jar \
      6e0e4cc2d8cae902084f8a2b18728b073a6fd9d1f87c9d8bff8f298c18185b93 postgresql-42.7.13.jar \
      919b8c1c771d9ee3465811462f242c9543ab401e140c64988ddbf1d8abcb18b2 mariadb-java-client-3.5.10.jar \
      e36f5237c1267983e5b88dc2169f6b9d7e50eceec6dc1ca31018e3877e14af66 mssql-jdbc-13.4.0.jre11.jar \
      764cc3f88454d1be117e155d01ed617467b984c9c68f13090dd6083799d2bb8c ojdbc11-23.26.3.0.0.jar \
      8e92f3d1b281c7a875574d015ceafdadc0b9701003a2d1ceb8c6d3004aec9222 openlineage-spark_2.12-1.54.0.jar \
      | sha256sum -c -; \
    chmod 0644 hadoop-yarn-server-web-proxy-3.4.2.jar hadoop-client-api-3.4.2.jar hadoop-client-runtime-3.4.2.jar hadoop-aws-3.4.2.jar bundle-2.55.10.jar iceberg-spark-runtime-3.5_2.12-1.12.0.jar postgresql-42.7.13.jar mariadb-java-client-3.5.10.jar mssql-jdbc-13.4.0.jre11.jar ojdbc11-23.26.3.0.0.jar openlineage-spark_2.12-1.54.0.jar; \
    test -z "$(ls | grep -E '^(hadoop-.*-3\.3\.|aws-java-sdk)')"; \
    pip3 install --no-cache-dir --no-deps --require-hashes --only-binary=:all: \
      -r /tmp/requirements.lock; \
    pip3 check; \
# CRITICAL CVEs of the blocking Trivy scan (2026-10-02, Trivy 0.75.0): netty 4.1.96 of
# Spark (CVE-2026-75595) → 4.1.137.Final, same 4.1 line, the 18 modules together;
# ZooKeeper 3.6.3 (CVE-2023-44981, client of the HA modes only) → 3.9.6, jute with it.
# Each jar: sha1 identical to the Maven Central .sha1, PGP signature verified
# (netty: "Netty Project Bot" 0D35D3F600786551 26908E8AF3D1600878E85A3D;
# ZooKeeper: Apache ZooKeeper KEYS, Andor Molnar), sha256 frozen below.
    cd /opt/spark/jars; \
    for old in netty-all netty-buffer netty-codec netty-codec-http2 netty-codec-http \
               netty-codec-socks netty-common netty-handler netty-handler-proxy netty-resolver \
               netty-transport netty-transport-classes-epoll netty-transport-classes-kqueue \
               netty-transport-native-unix-common; do \
      test -f "$old-4.1.96.Final.jar"; rm "$old-4.1.96.Final.jar"; \
    done; \
    rm netty-transport-native-epoll-4.1.96.Final-linux-aarch_64.jar netty-transport-native-epoll-4.1.96.Final-linux-x86_64.jar \
       netty-transport-native-kqueue-4.1.96.Final-osx-aarch_64.jar netty-transport-native-kqueue-4.1.96.Final-osx-x86_64.jar \
       zookeeper-3.6.3.jar zookeeper-jute-3.6.3.jar; \
    curl -fsSL -o netty-all-4.1.137.Final.jar https://repo1.maven.org/maven2/io/netty/netty-all/4.1.137.Final/netty-all-4.1.137.Final.jar; \
    curl -fsSL -o netty-buffer-4.1.137.Final.jar https://repo1.maven.org/maven2/io/netty/netty-buffer/4.1.137.Final/netty-buffer-4.1.137.Final.jar; \
    curl -fsSL -o netty-codec-4.1.137.Final.jar https://repo1.maven.org/maven2/io/netty/netty-codec/4.1.137.Final/netty-codec-4.1.137.Final.jar; \
    curl -fsSL -o netty-codec-http2-4.1.137.Final.jar https://repo1.maven.org/maven2/io/netty/netty-codec-http2/4.1.137.Final/netty-codec-http2-4.1.137.Final.jar; \
    curl -fsSL -o netty-codec-http-4.1.137.Final.jar https://repo1.maven.org/maven2/io/netty/netty-codec-http/4.1.137.Final/netty-codec-http-4.1.137.Final.jar; \
    curl -fsSL -o netty-codec-socks-4.1.137.Final.jar https://repo1.maven.org/maven2/io/netty/netty-codec-socks/4.1.137.Final/netty-codec-socks-4.1.137.Final.jar; \
    curl -fsSL -o netty-common-4.1.137.Final.jar https://repo1.maven.org/maven2/io/netty/netty-common/4.1.137.Final/netty-common-4.1.137.Final.jar; \
    curl -fsSL -o netty-handler-4.1.137.Final.jar https://repo1.maven.org/maven2/io/netty/netty-handler/4.1.137.Final/netty-handler-4.1.137.Final.jar; \
    curl -fsSL -o netty-handler-proxy-4.1.137.Final.jar https://repo1.maven.org/maven2/io/netty/netty-handler-proxy/4.1.137.Final/netty-handler-proxy-4.1.137.Final.jar; \
    curl -fsSL -o netty-resolver-4.1.137.Final.jar https://repo1.maven.org/maven2/io/netty/netty-resolver/4.1.137.Final/netty-resolver-4.1.137.Final.jar; \
    curl -fsSL -o netty-transport-4.1.137.Final.jar https://repo1.maven.org/maven2/io/netty/netty-transport/4.1.137.Final/netty-transport-4.1.137.Final.jar; \
    curl -fsSL -o netty-transport-classes-epoll-4.1.137.Final.jar https://repo1.maven.org/maven2/io/netty/netty-transport-classes-epoll/4.1.137.Final/netty-transport-classes-epoll-4.1.137.Final.jar; \
    curl -fsSL -o netty-transport-classes-kqueue-4.1.137.Final.jar https://repo1.maven.org/maven2/io/netty/netty-transport-classes-kqueue/4.1.137.Final/netty-transport-classes-kqueue-4.1.137.Final.jar; \
    curl -fsSL -o netty-transport-native-unix-common-4.1.137.Final.jar https://repo1.maven.org/maven2/io/netty/netty-transport-native-unix-common/4.1.137.Final/netty-transport-native-unix-common-4.1.137.Final.jar; \
    curl -fsSL -o netty-transport-native-epoll-4.1.137.Final-linux-aarch_64.jar https://repo1.maven.org/maven2/io/netty/netty-transport-native-epoll/4.1.137.Final/netty-transport-native-epoll-4.1.137.Final-linux-aarch_64.jar; \
    curl -fsSL -o netty-transport-native-epoll-4.1.137.Final-linux-x86_64.jar https://repo1.maven.org/maven2/io/netty/netty-transport-native-epoll/4.1.137.Final/netty-transport-native-epoll-4.1.137.Final-linux-x86_64.jar; \
    curl -fsSL -o netty-transport-native-kqueue-4.1.137.Final-osx-aarch_64.jar https://repo1.maven.org/maven2/io/netty/netty-transport-native-kqueue/4.1.137.Final/netty-transport-native-kqueue-4.1.137.Final-osx-aarch_64.jar; \
    curl -fsSL -o netty-transport-native-kqueue-4.1.137.Final-osx-x86_64.jar https://repo1.maven.org/maven2/io/netty/netty-transport-native-kqueue/4.1.137.Final/netty-transport-native-kqueue-4.1.137.Final-osx-x86_64.jar; \
    curl -fsSL -o zookeeper-3.9.6.jar https://repo1.maven.org/maven2/org/apache/zookeeper/zookeeper/3.9.6/zookeeper-3.9.6.jar; \
    curl -fsSL -o zookeeper-jute-3.9.6.jar https://repo1.maven.org/maven2/org/apache/zookeeper/zookeeper-jute/3.9.6/zookeeper-jute-3.9.6.jar; \
    printf '%s  %s\n' \
      3c21d10662148be5e1dc37adea6866faf0e43096a2174c2ef12a4553b45c3af2 netty-all-4.1.137.Final.jar \
      f474b14c7734f15e0540394cb6f39d67777b7581a42919e4ac89d253d4efd929 netty-buffer-4.1.137.Final.jar \
      9987b6a660b0a6b1f0d791485dae33180b3d1c63687c006fe6d3fd025e9e3798 netty-codec-4.1.137.Final.jar \
      576ddcfb51b78e86f145c9a52b60e500b1a1d5a257cafec8aa5416ffba044b49 netty-codec-http2-4.1.137.Final.jar \
      0535bb5a736472bef5c948d15eb273c4ab9f796656fc7c5d6b982ad92bddbd49 netty-codec-http-4.1.137.Final.jar \
      4a6190e08988c058bfeef2b5965e71946439c771abf721c68f4039b4e7b023e8 netty-codec-socks-4.1.137.Final.jar \
      d31926b01adcc07af86f5e27b81b6d6c115df17d366e835d1fc3f5a1924e7e52 netty-common-4.1.137.Final.jar \
      d0e4c6ee4779f59f6ab2fb5d388e4f57147c82270164b37945764bb9bda96a44 netty-handler-4.1.137.Final.jar \
      843de10c4cef34cbc1a5344090f1b57db532fbebf141559862da675f6b656df4 netty-handler-proxy-4.1.137.Final.jar \
      b4cf2aeedd9fc7c8c439bbfe574f63cfe5b83392e88bbc07ca0e8424b7cff955 netty-resolver-4.1.137.Final.jar \
      6251adc2a2921572382732a2db188d4f4f2251fd6ebb49c5d44bbf33d6bfb1a7 netty-transport-4.1.137.Final.jar \
      55049554b799dc8e53bf234fffa36e001f7b5b65c32994b9bd59fc6356f1c52f netty-transport-classes-epoll-4.1.137.Final.jar \
      88d0ac216f9c7be690a9d0157778570d6f4c61f885863da1fccec7fcaee35557 netty-transport-classes-kqueue-4.1.137.Final.jar \
      8056e7637f9948f953314894cf995ab664711b66c73c4cd5b593ae84f0b1048c netty-transport-native-unix-common-4.1.137.Final.jar \
      82fb63a2dc90c0bddb81e04065a1c06fb4c5be722ad5d64b46491daf8b6f9a01 netty-transport-native-epoll-4.1.137.Final-linux-aarch_64.jar \
      185db6053e0e9573d36fa4eb6567b26139afaa4daa7bf5a068e661568304542b netty-transport-native-epoll-4.1.137.Final-linux-x86_64.jar \
      6745bb54be0a9105c40c045dcc322b107ac16abf82716963fd64ee921dc5408a netty-transport-native-kqueue-4.1.137.Final-osx-aarch_64.jar \
      29f96e4f350df9467e5cf49e83c0be27a094a6a1f6dfc1bf0e0be9af84333729 netty-transport-native-kqueue-4.1.137.Final-osx-x86_64.jar \
      09bdf93be7c0b5b7cd9fe51bee6abe424796cd5aaf75cf0c10bbd6f1273562ee zookeeper-3.9.6.jar \
      74f9cb1e4ba899ecc4b816201b4afd1c63c256705bd9176393fac4071597c75f zookeeper-jute-3.9.6.jar \
      | sha256sum -c -; \
    chmod 0644 netty-*-4.1.137.Final*.jar zookeeper-3.9.6.jar zookeeper-jute-3.9.6.jar; \
    test -z "$(ls | grep -E '^(netty-.*4\.1\.96|zookeeper(-jute)?-3\.6)')"; \
# ISOLATED Hive 3.1.3 client for a Hive 4.x metastore (2026-11-07): Spark’s built-in client (2.3.9) calls
# `get_table`, which the 4.0 metastore no longer serves. A `hive-metastore` connection declared `hive_version: 4` makes
# graal-api set spark.sql.hive.metastore.version=3.1.3, .jars=path, .jars.path=file:///opt/graal/hive-3.1/*.jar: this
# client serves ONLY Spark’s session catalog, never the main classpath. The smallest set that works,
# measured against real 4.0.1 and 3.1.3 metastores (read, partitions, copy, snapshot, add_files; tables created and
# read back as Parquet, ORC, text and Avro): eight Hive 3.1.3 jars (hive-exec with the `core` classifier, without
# shaded dependencies), calcite-core required when the `Hive` class loads (1.42.0 and not the 1.16.0 of Hive 3.1.3:
# CVE-2022-39135, critical) and, through LINKS, fifteen jars that Spark already carries (logging, commons, thrift 0.12.0
# instead of Hive’s 0.9.3, servlet, storage-api 2.8.1, and for the SerDes: parquet-hadoop, orc-core, avro, joda-time,
# jackson). sha1
# identical to the Maven Central .sha1 files, PGP signatures verified (Apache Hive KEYS: Naveen Gangam
# 0042A0F1…ED75ECEE, key since expired, signature valid; Apache Calcite KEYS: Stamatis Zampetakis
# 04749577…F1927570), sha256 frozen below.
    mkdir -p /opt/graal/hive-3.1; \
    cd /opt/graal/hive-3.1; \
    curl -fsSL -o hive-exec-3.1.3-core.jar https://repo1.maven.org/maven2/org/apache/hive/hive-exec/3.1.3/hive-exec-3.1.3-core.jar; \
    curl -fsSL -o hive-common-3.1.3.jar https://repo1.maven.org/maven2/org/apache/hive/hive-common/3.1.3/hive-common-3.1.3.jar; \
    curl -fsSL -o hive-serde-3.1.3.jar https://repo1.maven.org/maven2/org/apache/hive/hive-serde/3.1.3/hive-serde-3.1.3.jar; \
    curl -fsSL -o hive-shims-3.1.3.jar https://repo1.maven.org/maven2/org/apache/hive/hive-shims/3.1.3/hive-shims-3.1.3.jar; \
    curl -fsSL -o hive-shims-common-3.1.3.jar https://repo1.maven.org/maven2/org/apache/hive/shims/hive-shims-common/3.1.3/hive-shims-common-3.1.3.jar; \
    curl -fsSL -o hive-shims-0.23-3.1.3.jar https://repo1.maven.org/maven2/org/apache/hive/shims/hive-shims-0.23/3.1.3/hive-shims-0.23-3.1.3.jar; \
    curl -fsSL -o hive-metastore-3.1.3.jar https://repo1.maven.org/maven2/org/apache/hive/hive-metastore/3.1.3/hive-metastore-3.1.3.jar; \
    curl -fsSL -o hive-standalone-metastore-3.1.3.jar https://repo1.maven.org/maven2/org/apache/hive/hive-standalone-metastore/3.1.3/hive-standalone-metastore-3.1.3.jar; \
    curl -fsSL -o calcite-core-1.42.0.jar https://repo1.maven.org/maven2/org/apache/calcite/calcite-core/1.42.0/calcite-core-1.42.0.jar; \
    printf '%s  %s\n' \
      96a8184d0bf7fad6554af1f3893eb42de73a193d3f1f00e674244809a502d770 hive-exec-3.1.3-core.jar \
      a39058a6028ad36a74f97639663c94d9d4c52d9d32fab31032270565d01424af hive-common-3.1.3.jar \
      a2e3ae733170afe809f746855ce30567e3c72932953755ee930bd3bee0f0647e hive-serde-3.1.3.jar \
      aa845f06da6baa1a928cb3cf82e46979ee15eea8b1dd4acdbdba69bc475b8e50 hive-shims-3.1.3.jar \
      86d60b313a997705e26d75d32af46d50aa92538186167e5732765a2fd7ce4439 hive-shims-common-3.1.3.jar \
      586595d5fc5be90f0b52645f2d912a0a4cc1f148756dda3c8a2c8f38dce5f487 hive-shims-0.23-3.1.3.jar \
      6af6ec693134e7db237ec2cc20a3cbd0e49834021fc989446fd61068d0331bf9 hive-metastore-3.1.3.jar \
      779d11d856d9f41b5f78658fdf7ddf1626f03c7ae5d808582484c3744597a1f3 hive-standalone-metastore-3.1.3.jar \
      2ed5489201baab842001c95f939a0829849cf3cdaed9cdbf4b9078633c35792b calcite-core-1.42.0.jar \
      | sha256sum -c -; \
    chmod 0644 *.jar; \
    for j in commons-logging-1.1.3 commons-lang-2.6 commons-io-2.16.1 commons-lang3-3.12.0 jakarta.servlet-api-4.0.3 \
             libthrift-0.12.0 libfb303-0.9.3 hive-storage-api-2.8.1 parquet-hadoop-1.13.1 orc-core-1.9.8-shaded-protobuf \
             avro-1.11.5 joda-time-2.12.5 jackson-core-2.15.2 jackson-databind-2.15.2 jackson-annotations-2.15.2; do \
      test -f "/opt/spark/jars/$j.jar"; ln -s "/opt/spark/jars/$j.jar" "$j.jar"; \
    done; \
    test "$(ls /opt/graal/hive-3.1 | wc -l)" = 24; \
# linux-libc-dev (8 CRITICAL kernel CVEs, 4 of them without an upstream fix) is only there for
# the base’s compilation toolchain (gcc, g++, build-essential, python3-dev, libc6-dev).
# Nothing compiles here: pip only installs wheels (--only-binary). Purged.
    apt-get purge -y --auto-remove build-essential gcc g++ gcc-11 g++-11 cpp cpp-11 \
      python3-dev libpython3-dev libpython3.10-dev libc6-dev linux-libc-dev libgcc-11-dev libstdc++-11-dev; \
    rm -rf /var/lib/apt/lists/*; \
    if dpkg-query -W linux-libc-dev >/dev/null 2>&1 || command -v gcc; then echo 'compilation toolchain still present' >&2; exit 1; fi; \
    python3 -c 'import pandas, pyarrow, fsspec, paramiko, requests, pyiceberg, psycopg2'; \
    python3 /tmp/patch_pyiceberg_signer.py; \
    python3 /tmp/test_signer_race.py; \
    rm /tmp/patch_pyiceberg_signer.py /tmp/test_signer_race.py; \
    cd /; \
    rm /tmp/requirements.lock; \
    groupadd -g 10001 graal; \
    useradd -u 10001 -g graal -d /home/graal -m -s /bin/bash graal; \
    mkdir -p /opt/spark/conf /workspace; \
    chown -R 10001:0 /opt/spark/work-dir /opt/spark/conf /home/graal /workspace; \
    chmod -R g=u /opt/spark/work-dir /opt/spark/conf /home/graal /workspace
# CVE-2026-114938 (CRITICAL, OpenJDK, JIT compiler on x86-64 AVX-512 VBMI): JDK of 2026-11-17 at least
# (11.0.33.1, 17.0.21.1, 21.0.13.1, 25.0.5.1). Guard: the build fails if the JVM is not at this version.
# apache/spark:3.5.9-java17-python3 ships Temurin 17.0.19: JDK replaced, same path.
RUN rm -rf /opt/java/openjdk
COPY --from=jdk /opt/java/openjdk /opt/java/openjdk
RUN /opt/java/openjdk/bin/java -version 2>&1 | grep -q 'version "17\.0\.21\.1' || { echo "expected JDK 17.0.21.1" >&2; /opt/java/openjdk/bin/java -version >&2; exit 1; }

# CVE-2026-114820 (CVSS 9.1, OpenJDK advisory of 2026-10-24, JDK-8395690): the keys of eight eMudhra
# intermediates are compromised; a JVM that trusts the emSign roots accepts a forged certificate.
# trivy does not see a JRE installed from an archive: no report flagged it. Procedure from
# https://openjdk.org/emudhra, same recipe as backend/Dockerfile (#801): removal BY PATTERN (alias or
# subject: Temurin aliases are derived from the subject), then a guard — the build fails if the store is
# unreadable or if an eMudhra/emSign/"AAA Certificate Services" entry remains.
# Measured on 2026-11-11 in the pinned image (sha256:14bd49fb…): Temurin 17.0.19+10 of the apache/spark base, 144 entries including 4 emSign → 140.
# To be removed when the JRE includes JDK-8395690.
RUN ks=/opt/java/openjdk/lib/security/cacerts; \
    kt() { /opt/java/openjdk/bin/keytool -J-Duser.language=en -storepass changeit -keystore "$ks" "$@"; }; \
    kt -list >/dev/null \
    && kt -list -v \
       | awk '/^Alias name: /{a=substr($0,13)} /^Owner: /{if (tolower(a" "$0) ~ /emudhra|emsign|aaa certificate services/) print a}' \
       | while IFS= read -r a; do kt -delete -alias "$a" || exit 1; done \
    && ! kt -list -v | grep -iqE 'emudhra|emsign|AAA Certificate Services'

ENV HOME=/home/graal
ENV PYSPARK_PYTHON=python3
WORKDIR /opt/spark/work-dir
USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "-g", "--", "/opt/entrypoint.sh"]
CMD ["/bin/bash"]
