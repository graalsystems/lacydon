# SPDX-License-Identifier: Apache-2.0
# flink — runtime des jobs Flink (docs/design/orchestrateur-runs.md §3.9, catalogue §3.27), et
# jobmanager des runs Beam sur Flink (§3.22). Flink 1.20 (LTS), reconstruit depuis l'image
# officielle avec :
#   - USER 10001 numérique (l'amont tourne en root puis descend en `flink` 9999 par gosu : sous
#     PSA restricted, ni root ni gosu) ;
#   - tini en PID 1 (§6.4) ; curl est déjà dans le socle (init unseal, script s3-credentials) ;
#   - greffon S3 `flink-s3-fs-hadoop` activé AU BUILD (ENABLE_BUILT_IN_PLUGINS de l'entrypoint
#     amont le fait à chaque démarrage, en écrivant dans l'image : incompatible readOnlyRootFilesystem) ;
#   - Iceberg : `iceberg-flink-runtime-1.20` **1.11.0** — le CODE d'Iceberg (client REST, S3FileIO,
#     signature déportée) à la MÊME version que Spark (spark-py) et Trino 483 (aligné le 2026-10-19, lot 0
#     du catalogue ; 1.12.0 du 2026-10-15 au 2026-10-19) — et `iceberg-aws-bundle` **1.12.0**, qui ne
#     porte AUCUNE classe d'Iceberg (le SDK AWS v2 2.54.17 et ses dépendances relogées sous
#     org/apache/iceberg/aws/shaded) : la 1.11.0 ombre netty 4.2.13 (CVE-2026-75595, CRITICAL, scan
#     bloquant), la 1.12.0 netty 4.2.18. Même montage que spark-py (Iceberg 1.11.0 + SDK AWS 2.55.10).
#     Le bundle 1.12.0 ne porte plus que le client HTTP `apache5`, que le code d'Iceberg 1.11.0 ne
#     connaît pas (ClassNotFoundException ApacheHttpClient$Builder au premier accès S3, mesuré sur k3d le
#     2026-10-19) : `apache-client` 2.54.17 (la version du SDK du bundle) et ses dépendances
#     httpclient 4.5.14, httpcore 4.4.16, commons-codec 1.17.1 sont ajoutés.
#     Et le client Hadoop ombré (`hadoop-client-api`/`-runtime` + commons-logging) :
#     le catalogue Iceberg de Flink exige org.apache.hadoop.conf.Configuration sur le classpath.
#     Tous les jars viennent de Maven Central, sha256 vérifiés.
#
# Démarrage (fiche §3.9) : local = `flink run -t local -c "$GRAAL_MAIN_CLASS" /workspace/files/<jar>` ;
# distribué = `standalone-job.sh start-foreground …` / `taskmanager.sh start-foreground …` avec
# FLINK_CONF_DIR=/opt/graal/conf/flink (ConfigMap) et les valeurs propres au membre en -D. L'entrypoint
# amont (/docker-entrypoint.sh, qui réécrit conf/config.yaml à chaque démarrage) n'est plus l'ENTRYPOINT.
# Écritures : FLINK_LOG_DIR et io.tmp.dirs dans /tmp ; rien d'autre hors HOME et /workspace.
FROM flink:1.20.5-scala_2.12-java17@sha256:b5f45470f4fb459b074e9da0ffe6ccf1f6b653d99b315a7b74563ceb5c2df2b8

USER root

# Paquet Ubuntu 22.04 (socle eclipse-temurin:17-jre-jammy) épinglé.
RUN apt-get update \
    && apt-get install -y --no-install-recommends tini=0.19.0-1 \
    && rm -rf /var/lib/apt/lists/*

# L'installation reste à `flink` (9999, uid de l'amont) : l'uid 10001 du run ne peut modifier ni
# lib/ ni plugins/ (pas de `chown -R` global, qui recopierait tout /opt/flink dans une couche).
# conf/, log/ et usrlib/ passent à 10001 pour un usage hors pod sans readOnlyRootFilesystem.
# OpenShift (UID arbitraire, GID 0) : chemins inscriptibles en 10001:0, g=u (registre F9.5, 2026-10-10).
RUN set -eu; \
    mkdir -p /opt/flink/plugins/s3-fs-hadoop; \
    cp /opt/flink/opt/flink-s3-fs-hadoop-1.20.5.jar /opt/flink/plugins/s3-fs-hadoop/; \
    m2=https://repo1.maven.org/maven2; \
    fetch() { curl -fsSL -o "/opt/flink/lib/$(basename "$1")" "$m2/$1"; \
              echo "$2  /opt/flink/lib/$(basename "$1")" | sha256sum -c -; }; \
    fetch org/apache/iceberg/iceberg-flink-runtime-1.20/1.11.0/iceberg-flink-runtime-1.20-1.11.0.jar \
          33f7c29e2d53ef2c6e2942c1c324d817a03e32cc080f8a8b3056a3d0846e3691; \
    fetch org/apache/iceberg/iceberg-aws-bundle/1.12.0/iceberg-aws-bundle-1.12.0.jar \
          dd7e49ffa4ac9b215bed846581991259e3aec9bb2fa08d6cec029c46cd66d957; \
    fetch software/amazon/awssdk/apache-client/2.54.17/apache-client-2.54.17.jar \
          0b00ae3d55c3d1213ca47b5651dc4c2a0080fc9b6192dde3d53c3da6c1811bcb; \
    fetch org/apache/httpcomponents/httpclient/4.5.14/httpclient-4.5.14.jar \
          c8bc7e1c51a6d4ce72f40d2ebbabf1c4b68bfe76e732104b04381b493478e9d6; \
    fetch org/apache/httpcomponents/httpcore/4.4.16/httpcore-4.4.16.jar \
          6c9b3dd142a09dc468e23ad39aad6f75a0f2b85125104469f026e52a474e464f; \
    fetch commons-codec/commons-codec/1.17.1/commons-codec-1.17.1.jar \
          f9f6cb103f2ddc3c99a9d80ada2ae7bf0685111fd6bffccb72033d1da4e6ff23; \
    fetch org/apache/hadoop/hadoop-client-api/3.4.3/hadoop-client-api-3.4.3.jar \
          6443332781f26a7199009d9517cd1eb013fbf54ca1c9759a2a9e487542b1d52a; \
    fetch org/apache/hadoop/hadoop-client-runtime/3.4.3/hadoop-client-runtime-3.4.3.jar \
          bd20267b0555766ae84697dd888f074ca326d8e2ec3c0008928a6ac2966c67de; \
    fetch commons-logging/commons-logging/1.3.5/commons-logging-1.3.5.jar \
          6d7a744e4027649fbb50895df9497d109f98c766a637062fe8d2eabbb3140ba4; \
    groupadd -g 10001 graal; \
    useradd -u 10001 -g graal -d /home/graal -m -s /bin/bash graal; \
    mkdir -p /workspace/files /opt/flink/usrlib; \
    chown -R 10001:0 /opt/flink/conf /opt/flink/log /opt/flink/usrlib /workspace /home/graal; \
    chmod -R g=u /opt/flink/conf /opt/flink/log /opt/flink/usrlib /workspace /home/graal
# CVE-2026-114938 (CRITICAL, OpenJDK, compilateur JIT sur x86-64 AVX-512 VBMI) : JDK du 2026-11-17 au moins
# (11.0.33.1, 17.0.21.1, 21.0.13.1, 25.0.5.1). Garde : le build échoue si la JVM n'est pas à cette version.
RUN /opt/java/openjdk/bin/java -version 2>&1 | grep -q 'version "17\.0\.21\.1' || { echo "JDK attendu 17.0.21.1" >&2; /opt/java/openjdk/bin/java -version >&2; exit 1; }

# CVE-2026-114820 (CVSS 9.1, avis OpenJDK du 2026-10-24, JDK-8395690) : les clés de huit intermédiaires
# eMudhra sont compromises ; une JVM qui fait confiance aux racines emSign accepte un certificat forgé.
# trivy ne voit pas un JRE posé par archive : aucun rapport ne le signalait. Geste de
# https://openjdk.org/emudhra, même recette que backend/Dockerfile (#801) : retrait PAR MOTIF (alias ou
# sujet : les alias de Temurin sont tirés du sujet), puis garde — le build échoue si le magasin est
# illisible ou s'il y reste une entrée eMudhra/emSign/« AAA Certificate Services ».
# Mesuré le 2026-11-11 dans l'image épinglée (sha256:1ce8018f…) : Temurin 17.0.20.1+1 du socle flink, 118
# entrées dont 4 emSign → 114.
# À retirer quand le JRE embarquera JDK-8395690.
RUN ks=/opt/java/openjdk/lib/security/cacerts; \
    kt() { /opt/java/openjdk/bin/keytool -J-Duser.language=en -storepass changeit -keystore "$ks" "$@"; }; \
    kt -list >/dev/null \
    && kt -list -v \
       | awk '/^Alias name: /{a=substr($0,13)} /^Owner: /{if (tolower(a" "$0) ~ /emudhra|emsign|aaa certificate services/) print a}' \
       | while IFS= read -r a; do kt -delete -alias "$a" || exit 1; done \
    && ! kt -list -v | grep -iqE 'emudhra|emsign|AAA Certificate Services'

ENV HOME=/home/graal \
    FLINK_LOG_DIR=/tmp/flink-log
WORKDIR /opt/flink
USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["flink", "--version"]
