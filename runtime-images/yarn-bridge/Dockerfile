# SPDX-License-Identifier: Apache-2.0
# yarn-bridge — le pont YARN de graal (ADR 0054) : un ResourceManager et un historique MapReduce ÉMULÉS,
# servis par le serveur RPC de Hadoop 3.4.3 (protobuf, SASL TOKEN), pour qu'un client Hadoop stock soumette
# `hadoop jar …` à graal comme à un cluster YARN ; et le côté RUN (graal.systems.yarn.LocalReplay), qui
# exécute l'application soumise dans le pod de son run (mode local, D1). Une seule image : le Deployment du
# pont (namespace graal, aucun droit Kubernetes, aucun identifiant vers graal-api) et les runs.
#
# Contrat pod (§6.4) : tini en PID 1, curl, uid/gid 10001 ; écritures dans /tmp, HOME et /workspace.
#
# Hadoop est posé DIRECTEMENT dans l'image finale, par les mêmes deux RUN que runtime-images/hadoop
# (mot pour mot) : plus d'étape « fetch » recopiée par COPY --from (voir plus bas, OOM Kaniko).

# --- étape 1 : compilation du pont contre les jars de CETTE distribution (bytecode Java 11) ---
# Même archive, même empreinte que plus bas ; seuls les jars des quatre modules sont extraits (le
# reste ne sert pas à javac ; sous --wildcards, « * » traverse les « / » : lib/ comprise), l'archive
# est effacée dans le même RUN.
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

# --- étape 2 : image finale (même base, mêmes paquets et mêmes RUN Hadoop que runtime-images/hadoop) ---
# PySpark sur YARN (ADR 0054, phase 2) : le driver (ApplicationMaster) et les exécuteurs lancent `python3`. Python 3.11
# (supporté par Spark 3.5) recopié de l'image officielle épinglée (la même que runtime-images/sas), préfixe /usr/local.
FROM python:3.11-slim-bookworm@sha256:a36c24f9cbdf4fd0f52d67f0823eeac19c2028c637cecc392d97f980d4fec56b AS python


FROM eclipse-temurin:11.0.33.1_1-jre-noble@sha256:da2beedfcb6fddc2bddb6b34acdcda398ecd462171a7129e39dd6377a6668c61

RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-1 \
        curl=8.5.0-2ubuntu10.16 \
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


# COUCHES PETITES, À DESSEIN (2026-10-15) : un seul RUN « archive + jars » faisait une couche de
# ~1,1 Go (dont le SDK AWS, 720 Mo en UN fichier) et Kaniko mourait en OOM à 8Gi, plafond du
# LimitRange, sur l'instantané « full filesystem » qui la suit (PipelineRun runtime-hadoop-fhkpl ;
# rejoué hors cluster : Kaniko v1.23.2 sous --memory=8g, OOMKilled). Désormais : (1) l'archive, déjà
# allégée, corrigée (jars remplacés, serveurs retirés) dans la MÊME couche, l'archive .tgz et les
# fichiers temporaires effacés dans ce RUN ; (2) le SDK AWS seul dans la sienne. Plus d'étape
# « fetch » recopiée (COPY --from, ~1,1 Go manipulé deux fois) : la mémoire de Kaniko croît avec le
# volume écrit (rejoué sur hadoop : 7,8 Go de pic à deux étapes, OOM sous 6 Go ; une étape : OK).
#
# sha256 de l'archive calculé après vérification du .sha512 publié par Apache
# (e25be7e5…c7290e1) et de la signature GPG (clé 38237EE4 25050285 077DB57A D22CF846 DBB162A0,
# Steve Loughran, dans KEYS de Hadoop).
#
# CVE CRITICAL du scan bloquant (2026-10-15, PipelineRun runtime-hadoop-tbldm) : netty-handler
# 4.1.127 (CVE-2026-75595) et bcprov 1.82 (CVE-2025-14813, CVE-2026-8763) livrés par l'archive.
#   - le SDK AWS v2 passe de 2.35.4 (netty ombré 4.1.126) à 2.55.10 (netty 4.1.138), comme spark-py ;
#   - chaque jar netty 4.1.127 et bouncycastle 1.82 est remplacé par l'artefact du MÊME nom en 4.1.139 /
#     1.86, vérifié contre remplacements.sha256 AVANT usage ; le build ÉCHOUE s'il manque un remplaçant
#     ou s'il reste une ancienne version ;
#   - supprimés : la webapp « applications catalog » de YARN (.war, qui embarque netty et bcprov) et le
#     service de timeline v2 (serveur ATSv2 sur HBase, hbase-shaded-netty 4.1.5 = netty 4.1.97) :
#     des SERVEURS YARN, que ni le mode local ni le pont (yarn-bridge) ne lancent.
COPY remplacements.sha256 /tmp/remplacements.sha256
RUN set -eu; \
    # dlcdn (CDN d'Apache) d'abord, archive.apache.org ensuite : l'archive plafonne vers
    # 100 Ko/s (mesuré le 2026-09-28 : 515 Mo, plus d'une heure) et dlcdn ne garde que les
    # versions courantes. L'empreinte ci-dessous juge l'archive, d'où qu'elle vienne.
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
    grep -v '^#' /tmp/remplacements.sha256 | while read -r sha chemin; do \
      f="/tmp/repl/${chemin##*/}"; \
      curl -fsSL --retry 3 -o "$f" "$m2/$chemin"; \
      echo "$sha  $f" | sha256sum -c --quiet -; \
    done; \
    n=0; \
    for old in $(find /opt/hadoop -name 'netty-*-4.1.127.Final*.jar' -o -name 'bc*-jdk18on-1.82.jar'); do \
      b="$(basename "$old")"; \
      neuf="$(printf '%s' "$b" | sed -e 's/-4\.1\.127\.Final/-4.1.139.Final/' -e 's/-jdk18on-1\.82\.jar$/-jdk18on-1.86.jar/')"; \
      [ -f "/tmp/repl/$neuf" ] || { echo "aucun remplaçant vérifié pour $old" >&2; exit 1; }; \
      cp "/tmp/repl/$neuf" "$(dirname "$old")/$neuf"; rm "$old"; n=$((n + 1)); \
    done; \
    echo "jars remplacés : $n"; \
    [ "$n" -gt 0 ]; \
    restes="$(find /opt/hadoop \( -name '*4.1.127.Final*' -o -name '*-jdk18on-1.82.jar' -o -name 'bundle-*.jar' -o -name '*.war' \) | wc -l)"; \
    [ "$restes" -eq 0 ] || { echo "ancienne(s) version(s) restante(s) : $restes" >&2; exit 1; }; \
    rm -rf /tmp/repl /tmp/remplacements.sha256

# Le SDK AWS v2, SEUL dans sa couche (720 Mo, un fichier).
RUN set -eu; \
    curl -fsSL -o /opt/hadoop/share/hadoop/common/lib/bundle-2.55.10.jar \
        https://repo1.maven.org/maven2/software/amazon/awssdk/bundle/2.55.10/bundle-2.55.10.jar; \
    echo "d744dfce445b2ed348b83d3429f8aaaa3b8513ee2bb15e83497de27f8703492b  /opt/hadoop/share/hadoop/common/lib/bundle-2.55.10.jar" \
        | sha256sum -c -; \
    chmod 0644 /opt/hadoop/share/hadoop/common/lib/bundle-2.55.10.jar

COPY --from=build /out/yarn-bridge.jar /opt/graal/yarn-bridge/lib/yarn-bridge.jar
COPY bin/yarn-bridge /usr/local/bin/yarn-bridge
# CVE-2026-114938 (CRITICAL, OpenJDK, compilateur JIT sur x86-64 AVX-512 VBMI) : JDK du 2026-11-17 au moins
# (11.0.33.1, 17.0.21.1, 21.0.13.1, 25.0.5.1). Garde : le build échoue si la JVM n'est pas à cette version.
RUN /opt/java/openjdk/bin/java -version 2>&1 | grep -q 'version "11\.0\.33\.1' || { echo "JDK attendu 11.0.33.1" >&2; /opt/java/openjdk/bin/java -version >&2; exit 1; }

# CVE-2026-114820 (CVSS 9.1, avis OpenJDK du 2026-10-24, JDK-8395690) : les clés de huit intermédiaires
# eMudhra sont compromises ; une JVM qui fait confiance aux racines emSign accepte un certificat forgé.
# trivy ne voit pas un JRE posé par archive : aucun rapport ne le signalait. Geste de
# https://openjdk.org/emudhra, même recette que backend/Dockerfile (#801) : retrait PAR MOTIF (alias ou
# sujet : les alias de Temurin sont tirés du sujet), puis garde — le build échoue si le magasin est
# illisible ou s'il y reste une entrée eMudhra/emSign/« AAA Certificate Services ».
# Mesuré le 2026-11-11 dans les images épinglées (sha256:3942e688… et 42baf06b…) : Temurin 11.0.32.1+1,
# 118 entrées dont 4 emSign → 114.
# À retirer quand le JRE embarquera JDK-8395690.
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
