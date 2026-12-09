# SPDX-License-Identifier: Apache-2.0
# spark-py — runtime des jobs Spark (types `spark`, `hive`, `lowcode` pyspark ;
# orchestrateur-runs.md §3.3, §3.21, §3.27). Remplace
# graalsystems/spark:python-3.3.1-release-2. Pas de soumission k8s:// : mode local
# (`--master local[N]`) ou standalone master/workers/driver du run (§3.3).
#
# Socle Java 17 (variante `-java17-python3` du même Spark 3.5.9, même Ubuntu 22.04,
# même Python 3.10) : iceberg-spark-runtime 1.11.0 est compilé pour Java 17 (classes
# version 61) et ne se charge pas sur le Java 11 de l'ancien socle. 1.11.0 est la
# version d'Iceberg de Trino 483 (dep.iceberg.version du POM trino-root-483) : un
# seul Iceberg entre Spark et Trino (ADR 0020 « compatibles entre elles et avec
# Trino »).
#
# Jars ajoutés dans /opt/spark/jars (et, pour un métastore Hive 4.x, un client Hive 3.1.3 isolé sous
# /opt/graal/hive-3.1, voir son bloc), chacun vérifié par sha256 AU BUILD :
# - Hadoop 3.4.2 à la place du 3.3.4 du socle (hadoop-client-api, hadoop-client-runtime,
#   hadoop-aws) et SDK AWS v2 (software.amazon.awssdk:bundle 2.55.10) à la place du SDK v1 :
#   S3A (2026-10-02). Le 3.3.4 ombrait avro 1.7.7 (CVE-2024-47561, corrigé en 1.11.4 à
#   partir de Hadoop 3.4.2) et le SDK v1, même en 1.12.797, netty < 4.1.137
#   (CVE-2026-75595). Hadoop 3.4.2 épingle le bundle 2.29.52, qui ombre netty 4.1.115 :
#   2.55.10 (netty 4.1.138). Signatures : KEYS Apache Hadoop (Ahmar Suhail), clé
#   « AWS SDKs and Tools » FEB9209F…6692DADD ;
# - iceberg-spark-runtime-3.5_2.12 1.11.0 : Scala 2.12 comme le socle ;
# - postgresql 42.7.13 (pilote JDBC, 2026-10-02) : les connecteurs SQL low-code (format jdbc)
#   échouaient en « No suitable driver ». sha1 identique au .sha1 de Maven Central, signature
#   PGP vérifiée (« pgjdbc releases », 86C0 1449 0973 9E0E E3D1 B545 305F 296E AC47 556B).
# Empreintes relevées le 2026-09-28 : sha1 identique au .sha1 de Maven Central,
# signature PGP vérifiée (Iceberg : KEYS Apache Iceberg ; hadoop-aws : KEYS Apache
# Hadoop ; aws-java-sdk-bundle : clé « AWS SDKs and Tools » FEB9209F…6692DADD),
# sha256 Iceberg identique au .sha256 publié.
#
# Python : pandas et pyarrow (toPandas(), UDF pandas) par un verrou complet
# (requirements.in -> requirements.lock, dépendances transitives comprises), chaque
# roue vérifiée par son sha256 (--require-hashes), roues seulement (--only-binary),
# rien hors du verrou (--no-deps). pip 22.0.2 d'Ubuntu : pas de --root-user-action.
#
# tini (/usr/bin/tini, 0.19.0-1) et curl (7.81.0-1ubuntu1.25) sont déjà dans le
# socle, figés par son digest ; le build VÉRIFIE ces deux versions (dpkg-query) et
# échoue si le socle change. ENTRYPOINT = tini (PID 1, §6.4) PUIS l'entrypoint
# amont /opt/entrypoint.sh : en mode normal il fait `exec "$@"` (la commande devient
# l'enfant direct de tini) ; il reste là pour les modes driver/executor de
# Spark-on-k8s, que le scheduler legacy utilise encore (soumission k8s:// avec
# spark.kubernetes.container.image=…/spark-py:3.5.9) tant que l'orchestrateur ne l'a
# pas remplacé. Le pod de l'orchestrateur pose sa propre `command` (tini compris).
FROM eclipse-temurin:17.0.21.1_2-jdk@sha256:0a05b81b23c4695bbf6bfcd057feb642db27709891e77b97eedfd564800b4ffe AS jdk
FROM apache/spark:3.5.9-java17-python3@sha256:f3d6eaa8bab8ec2e38f3c3918a5b2f8b253c95bcb19f9e87ad0e0cdacf9df2d5

USER root

COPY requirements.lock /tmp/requirements.lock
# Lot L07 : pyiceberg entre aussi dans spark-py (écriture Iceberg du low-code PySpark par le driver) :
# le même correctif de la signature distante que l'image python (python/patch_pyiceberg_signer.py,
# PR #40), prouvé au build par le même test de course. Copies conformes, gardées à l'identique.
COPY patch_pyiceberg_signer.py test_signer_race.py /tmp/
# Index PyPI : la CI (`kaniko-build` du catalogue) passe le cache de la plateforme (Artifact
# Keeper sur build) ; ailleurs, PyPI. Les fichiers servis sont ceux de PyPI : --require-hashes tient.
ARG PIP_INDEX_URL=https://pypi.org/simple/
# Délai des clients : la CI passe 300 s — un amont
# muet fait servir l'index périmé du cache en ~30 s. Défauts = ceux de pip et uv.
ARG PIP_DEFAULT_TIMEOUT=15
ARG UV_HTTP_TIMEOUT=30
# OpenShift (UID arbitraire, GID 0) : chemins inscriptibles en 10001:0, g=u (registre F9.5, 2026-10-10).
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
    curl -fsSL -o iceberg-spark-runtime-3.5_2.12-1.11.0.jar \
      https://repo1.maven.org/maven2/org/apache/iceberg/iceberg-spark-runtime-3.5_2.12/1.11.0/iceberg-spark-runtime-3.5_2.12-1.11.0.jar; \
    curl -fsSL -o postgresql-42.7.13.jar \
      https://repo1.maven.org/maven2/org/postgresql/postgresql/42.7.13/postgresql-42.7.13.jar; \
# Lot L07 (2026-10-10, ADR 0070) : les pilotes JDBC des autres SGBD du low-code. MySQL ET MariaDB
# par MariaDB Connector/J (LGPL-2.1, jar non modifié), SQL Server par mssql-jdbc (MIT), Oracle
# par ojdbc11 (Oracle Free Use Terms). sha1 identique au .sha1 de Maven Central, sha256 figé.
    curl -fsSL -o mariadb-java-client-3.5.10.jar \
      https://repo1.maven.org/maven2/org/mariadb/jdbc/mariadb-java-client/3.5.10/mariadb-java-client-3.5.10.jar; \
    curl -fsSL -o mssql-jdbc-13.4.0.jre11.jar \
      https://repo1.maven.org/maven2/com/microsoft/sqlserver/mssql-jdbc/13.4.0.jre11/mssql-jdbc-13.4.0.jre11.jar; \
    curl -fsSL -o ojdbc11-23.26.3.0.0.jar \
      https://repo1.maven.org/maven2/com/oracle/database/jdbc/ojdbc11/23.26.3.0.0/ojdbc11-23.26.3.0.0.jar; \
# ADR 0105, lot H9 (2026-11-01) : l'auditeur OpenLineage de Spark (Apache-2.0), posé par le gabarit de la plateforme
# (lineage.spark.sh.ftl, transport `file`) — jamais par spark-defaults.conf, que --properties-file rend inopérant.
# 1.54.0 publiée le 2026-10-12 ; sha1 identique au .sha1 de Maven Central (4aacb916…), sha256 figé ci-dessous.
    curl -fsSL -o openlineage-spark_2.12-1.54.0.jar \
      https://repo1.maven.org/maven2/io/openlineage/openlineage-spark_2.12/1.54.0/openlineage-spark_2.12-1.54.0.jar; \
    printf '%s  %s\n' \
      607c0299f4df33013bd0a0f37c8cf255c635bbaddd247b8fec68c210cc17d19f hadoop-client-api-3.4.2.jar \
      18d071c7f72f8a946677b398a57af9c7afa2dd41a81023c310f99373fec200b3 hadoop-client-runtime-3.4.2.jar \
      d2d24e6b715b5656b9d238bf13b6682a07e2004dd36aad74a73aeb854319f4d9 hadoop-aws-3.4.2.jar \
      ca3701d50a0f2c04d56a5d1d2499d0f227ad38c7a32d58e3e62e5eea6c8e25a7 hadoop-yarn-server-web-proxy-3.4.2.jar \
      d744dfce445b2ed348b83d3429f8aaaa3b8513ee2bb15e83497de27f8703492b bundle-2.55.10.jar \
      94b8e36fc329f0293d44ba9e01b784a56e9501affec1842d898144c51f6e486a iceberg-spark-runtime-3.5_2.12-1.11.0.jar \
      6e0e4cc2d8cae902084f8a2b18728b073a6fd9d1f87c9d8bff8f298c18185b93 postgresql-42.7.13.jar \
      919b8c1c771d9ee3465811462f242c9543ab401e140c64988ddbf1d8abcb18b2 mariadb-java-client-3.5.10.jar \
      e36f5237c1267983e5b88dc2169f6b9d7e50eceec6dc1ca31018e3877e14af66 mssql-jdbc-13.4.0.jre11.jar \
      764cc3f88454d1be117e155d01ed617467b984c9c68f13090dd6083799d2bb8c ojdbc11-23.26.3.0.0.jar \
      8e92f3d1b281c7a875574d015ceafdadc0b9701003a2d1ceb8c6d3004aec9222 openlineage-spark_2.12-1.54.0.jar \
      | sha256sum -c -; \
    chmod 0644 hadoop-yarn-server-web-proxy-3.4.2.jar hadoop-client-api-3.4.2.jar hadoop-client-runtime-3.4.2.jar hadoop-aws-3.4.2.jar bundle-2.55.10.jar iceberg-spark-runtime-3.5_2.12-1.11.0.jar postgresql-42.7.13.jar mariadb-java-client-3.5.10.jar mssql-jdbc-13.4.0.jre11.jar ojdbc11-23.26.3.0.0.jar openlineage-spark_2.12-1.54.0.jar; \
    test -z "$(ls | grep -E '^(hadoop-.*-3\.3\.|aws-java-sdk)')"; \
    pip3 install --no-cache-dir --no-deps --require-hashes --only-binary=:all: \
      -r /tmp/requirements.lock; \
    pip3 check; \
# CVE CRITICAL du scan Trivy bloquant (2026-10-02, Trivy 0.75.0) : netty 4.1.96 de
# Spark (CVE-2026-75595) → 4.1.137.Final, même ligne 4.1, les 18 modules ensemble ;
# ZooKeeper 3.6.3 (CVE-2023-44981, client des seuls modes HA) → 3.9.6, jute avec.
# Chaque jar : sha1 identique au .sha1 de Maven Central, signature PGP vérifiée
# (netty : « Netty Project Bot » 0D35D3F600786551 26908E8AF3D1600878E85A3D ;
# ZooKeeper : KEYS Apache ZooKeeper, Andor Molnar), sha256 figé ci-dessous.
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
# Client Hive 3.1.3 ISOLÉ pour un métastore Hive 4.x (2026-11-07) : le client intégré de Spark (2.3.9) appelle
# `get_table`, que le métastore 4.0 ne sert plus. Une connexion `hive-metastore` déclarée `hive_version: 4` fait poser
# par graal-api spark.sql.hive.metastore.version=3.1.3, .jars=path, .jars.path=file:///opt/graal/hive-3.1/*.jar : ce
# client ne sert QUE le catalogue de session de Spark, jamais le classpath principal. Le plus petit jeu qui marche,
# mesuré contre de vrais métastores 4.0.1 et 3.1.3 (lecture, partitions, copy, snapshot, add_files ; tables créées et
# relues en Parquet, ORC, texte et Avro) : huit jars de Hive 3.1.3 (hive-exec en classificateur `core`, sans
# dépendances ombrées), calcite-core exigé au chargement de la classe `Hive` (1.42.0 et pas la 1.16.0 de Hive 3.1.3 :
# CVE-2022-39135, critique) et, par LIENS, quinze jars que Spark porte déjà (journalisation, commons, thrift 0.12.0 au
# lieu du 0.9.3 de Hive, servlet, storage-api 2.8.1, et pour les SerDe : parquet-hadoop, orc-core, avro, joda-time,
# jackson). sha1
# identiques aux .sha1 de Maven Central, signatures PGP vérifiées (KEYS Apache Hive : Naveen Gangam
# 0042A0F1…ED75ECEE, clé expirée depuis, signature valide ; KEYS Apache Calcite : Stamatis Zampetakis
# 04749577…F1927570), sha256 figés ci-dessous.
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
# linux-libc-dev (8 CVE CRITICAL du noyau, dont 4 sans correctif amont) n'est là que pour
# la chaîne de compilation du socle (gcc, g++, build-essential, python3-dev, libc6-dev).
# Rien ne compile ici : pip n'installe que des roues (--only-binary). Purgée.
    apt-get purge -y --auto-remove build-essential gcc g++ gcc-11 g++-11 cpp cpp-11 \
      python3-dev libpython3-dev libpython3.10-dev libc6-dev linux-libc-dev libgcc-11-dev libstdc++-11-dev; \
    rm -rf /var/lib/apt/lists/*; \
    if dpkg-query -W linux-libc-dev >/dev/null 2>&1 || command -v gcc; then echo 'chaîne de compilation restée' >&2; exit 1; fi; \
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
# CVE-2026-114938 (CRITICAL, OpenJDK, compilateur JIT sur x86-64 AVX-512 VBMI) : JDK du 2026-11-17 au moins
# (11.0.33.1, 17.0.21.1, 21.0.13.1, 25.0.5.1). Garde : le build échoue si la JVM n'est pas à cette version.
# apache/spark:3.5.9-java17-python3 livre Temurin 17.0.19 : JDK remplacé, même chemin.
RUN rm -rf /opt/java/openjdk
COPY --from=jdk /opt/java/openjdk /opt/java/openjdk
RUN /opt/java/openjdk/bin/java -version 2>&1 | grep -q 'version "17\.0\.21\.1' || { echo "JDK attendu 17.0.21.1" >&2; /opt/java/openjdk/bin/java -version >&2; exit 1; }

# CVE-2026-114820 (CVSS 9.1, avis OpenJDK du 2026-10-24, JDK-8395690) : les clés de huit intermédiaires
# eMudhra sont compromises ; une JVM qui fait confiance aux racines emSign accepte un certificat forgé.
# trivy ne voit pas un JRE posé par archive : aucun rapport ne le signalait. Geste de
# https://openjdk.org/emudhra, même recette que backend/Dockerfile (#801) : retrait PAR MOTIF (alias ou
# sujet : les alias de Temurin sont tirés du sujet), puis garde — le build échoue si le magasin est
# illisible ou s'il y reste une entrée eMudhra/emSign/« AAA Certificate Services ».
# Mesuré le 2026-11-11 dans l'image épinglée (sha256:14bd49fb…) : Temurin 17.0.19+10 du socle apache/spark, 144 entrées dont 4 emSign → 140.
# À retirer quand le JRE embarquera JDK-8395690.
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
