# SPDX-License-Identifier: Apache-2.0
# hadoop — runtime des types `hadoop` (commande), `mapreduce` et, sous réserve, `sqoop`
# (docs/design/orchestrateur-runs.md §3.18 à §3.20, catalogue §3.27). Mode LOCAL (v1) :
# mapreduce.framework.name=local (défaut de mapred-default.xml) ; fs.defaultFS reste file:/// (défaut,
# AUCUN run ne le pose). S3 se nomme en s3a://<bucket> : pour apachehadoop/apachemapreduce, graal-api
# (HadoopS3Access, 2026-10-19) copie etc/hadoop sous /tmp et y écrit un core-site.xml SANS identifiant
# (endpoint, région, style de chemin, fournisseur EnvironmentVariableCredentialsProvider) ; les clés du
# bucket arrivent en AWS_ACCESS_KEY_ID/AWS_SECRET_ACCESS_KEY par secretKeyRef du Secret du run (ADR 0025).
# Le script du run est backend/app/src/main/resources/templates/hadoop.jar.run.sh.ftl (+ hadoop.env.sh.ftl) :
#   apachehadoop / apachemapreduce : hadoop jar /workspace/<jar> [<classe>] [-D k=v…] <paramètres>
#
# Contenu : JRE 11 (Hadoop 3.4 ne prend en charge que Java 8 et 11 à l'exécution), Hadoop 3.4.3
# (client, HDFS client, MapReduce, YARN client pour le bridge L-G3), et S3A : hadoop-aws 3.4.3 +
# AWS SDK v2 `bundle` + analyticsaccelerator-s3 1.3.1, versions lues dans le POM
# hadoop-project-3.4.3 (propriétés aws-java-sdk-v2.version et amazon-s3-analyticsaccelerator-s3.version),
# pas devinées — sauf le bundle, monté de 2.35.4 à 2.55.10 le 2026-10-15 (netty ombré, voir plus bas).
# Depuis 3.4.2 l'archive binaire ne livre plus hadoop-aws ni le SDK AWS.
#
# SQOOP 1.4.7 N'EST PAS DANS L'IMAGE : incompatible avec Hadoop 3.4, mesuré le 2026-09-28 (import
# H2 -> fichier local en mode local, sur ce même Hadoop 3.4.3 / JDK 11). Sqoop 1.4.7 (seul binaire :
# bin__hadoop-2.6.0) analyse ses options par réflexion sur commons-cli 1.2
# (Option.addValueForProcessing, absent de commons-cli 1.9 livré par Hadoop 3.4 : « Missing
# argument for option: driver ») ; remettre commons-cli 1.2 en tête casse Hadoop lui-même
# (GenericOptionsParser -> NoSuchMethodError Option.builder, API commons-cli >= 1.3). Aucun
# classpath plat ne satisfait les deux sans patcher Sqoop (projet à l'Attic depuis 2021). On applique
# donc la recommandation du dossier du bridge (bridge-yarn.md §6, décision Q8) : `sqoop` = façade
# Spark JDBC sur l'image `spark`. Sans Sqoop, ni JDK (codegen de Sqoop par javac) ni pilotes JDBC ici.
#
# Contrat pod (§6.4) : tini en PID 1, curl, uid/gid 10001 ; écritures dans /tmp (hadoop.tmp.dir =
# /tmp/hadoop-${user.name}, répertoires locaux de MapReduce), HOME et /workspace seulement.

FROM eclipse-temurin:11.0.33.1_1-jre-noble@sha256:da2beedfcb6fddc2bddb6b34acdcda398ecd462171a7129e39dd6377a6668c61

# Paquets Ubuntu 24.04 épinglés (curl est déjà dans le socle, on fige sa version).
# OpenShift (UID arbitraire, GID 0) : chemins inscriptibles en 10001:0, g=u (registre F9.5, 2026-10-10).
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

# COUCHES PETITES, À DESSEIN (2026-10-15) : un seul RUN « archive + jars » faisait une couche de
# ~1,1 Go (dont le SDK AWS, 720 Mo en UN fichier) et Kaniko mourait en OOM à 8Gi, plafond du
# LimitRange, sur l'instantané « full filesystem » qui la suit (PipelineRun runtime-hadoop-fhkpl ;
# rejoué hors cluster : Kaniko v1.23.2 sous --memory=8g, OOMKilled). Désormais : (1) l'archive, déjà
# allégée, corrigée (jars remplacés, serveurs retirés) dans la MÊME couche, l'archive .tgz et les
# fichiers temporaires effacés dans ce RUN ; (2) le SDK AWS seul dans la sienne. Et UNE SEULE étape :
# l'ancienne étape « fetch » recopiée par COPY --from faisait manipuler deux fois ~1,1 Go à Kaniko,
# dont la mémoire croît avec le volume écrit (rejoué : 7,8 Go de pic à deux étapes, OOM sous 6 Go).
# Aucune couche ne réécrit ce qu'une précédente a posé (pas de doublon).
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
# root:root, lecture seule pour 10001 ; etc/hadoop se remplace par un montage (HADOOP_CONF_DIR).
RUN set -eu; \
    curl -fsSL -o /opt/hadoop/share/hadoop/common/lib/bundle-2.55.10.jar \
        https://repo1.maven.org/maven2/software/amazon/awssdk/bundle/2.55.10/bundle-2.55.10.jar; \
    echo "d744dfce445b2ed348b83d3429f8aaaa3b8513ee2bb15e83497de27f8703492b  /opt/hadoop/share/hadoop/common/lib/bundle-2.55.10.jar" \
        | sha256sum -c -; \
    chmod 0644 /opt/hadoop/share/hadoop/common/lib/bundle-2.55.10.jar

# CVE-2026-114938 (CRITICAL, OpenJDK, compilateur JIT sur x86-64 AVX-512 VBMI) : JDK du 2026-11-17 au moins
# (11.0.33.1, 17.0.21.1, 21.0.13.1, 25.0.5.1). Garde : le build échoue si la JVM n'est pas à cette version.
RUN /opt/java/openjdk/bin/java -version 2>&1 | grep -q 'version "11\.0\.33\.1' || { echo "JDK attendu 11.0.33.1" >&2; /opt/java/openjdk/bin/java -version >&2; exit 1; }

# CVE-2026-114820 (CVSS 9.1, avis OpenJDK du 2026-10-24, JDK-8395690) : les clés de huit intermédiaires
# eMudhra sont compromises ; une JVM qui fait confiance aux racines emSign accepte un certificat forgé.
# trivy ne voit pas un JRE posé par archive : aucun rapport ne le signalait. Geste de
# https://openjdk.org/emudhra, même recette que backend/Dockerfile (#801) : retrait PAR MOTIF (alias ou
# sujet : les alias de Temurin sont tirés du sujet), puis garde — le build échoue si le magasin est
# illisible ou s'il y reste une entrée eMudhra/emSign/« AAA Certificate Services ».
# Mesuré le 2026-11-11 dans l'image épinglée (sha256:be87164d…) : Temurin 11.0.32.1+1, 118 entrées dont 4
# emSign → 114.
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
CMD ["hadoop", "version"]
