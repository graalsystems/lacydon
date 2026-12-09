# SPDX-License-Identifier: Apache-2.0
# flink-beam — taskmanagers Flink des pipelines Beam PYTHON (docs/design/orchestrateur-runs.md §3.22,
# catalogue §3.27) : = `flink` + Python + apache-beam + `boot`. Le taskmanager lance les harnais SDK
# Python en mode PROCESS (--environment_config='{"command":"/opt/apache/beam/boot"}').
#
# Socle : python:3.11-slim-bookworm au MÊME condensat que beam-python (le pilote) et
# runtime-images/python. Le pipeline Python est sérialisé par le pilote et relu par le harnais du
# taskmanager : même Python mineur, même apache-beam (requirements.lock identique à beam-python).
# L'image `flink` (Ubuntu 22.04) n'a pas de Python 3.11 stable dans ses dépôts : on part donc du
# Python officiel et on y copie Flink 1.20.5 (depuis l'image officielle, au même condensat que
# runtime-images/flink) et le JRE Temurin 17 (binaire portable). Ajouts Flink identiques à `flink`
# (greffon S3, Iceberg, client Hadoop ombré), pour qu'un jobmanager `flink` et des taskmanagers
# `flink-beam` aient le même classpath.
#
# `boot` : binaire Go du SDK Python, copié de l'image officielle apache/beam_python3.11_sdk:2.76.0
# (épinglée). RUN_PYTHON_SDK_IN_DEFAULT_ENVIRONMENT=1 : sinon boot crée un venv dans
# /opt/apache/beam-venv, non inscriptible (uid 10001, readOnlyRootFilesystem). PIP_USER=1 : les
# dépendances qu'un pipeline met en scène (--requirements_file, --extra_package) s'installent dans
# HOME, seul endroit inscriptible.
# Contrat pod (§6.4) : tini en PID 1, curl, uid/gid 10001 ; écritures dans HOME, /tmp, /workspace.
FROM eclipse-temurin:17.0.21.1_2-jre-noble@sha256:115348f555cbf3025f5e4815e942538d642038a74976b6236cd6130f3b039004 AS jre
# CVE-2026-114820 (CVSS 9.1, avis OpenJDK du 2026-10-24, JDK-8395690) : les clés de huit intermédiaires
# eMudhra sont compromises ; une JVM qui fait confiance aux racines emSign accepte un certificat forgé.
# trivy ne voit pas un JRE posé par archive : aucun rapport ne le signalait. Geste de
# https://openjdk.org/emudhra, même recette que backend/Dockerfile (#801) : retrait PAR MOTIF (alias ou
# sujet : les alias de Temurin sont tirés du sujet), puis garde — le build échoue si le magasin est
# illisible ou s'il y reste une entrée eMudhra/emSign/« AAA Certificate Services ».
# Fait dans l'étape du JRE, recopié tel quel plus bas (le JRE du socle flink n'est pas recopié). Mesuré
# le 2026-11-11 dans l'image épinglée (sha256:bbac4da9…) : Temurin 17.0.20.1+1, 118 entrées dont 4 emSign
# → 114.
# À retirer quand le JRE embarquera JDK-8395690.
RUN ks=/opt/java/openjdk/lib/security/cacerts; \
    kt() { /opt/java/openjdk/bin/keytool -J-Duser.language=en -storepass changeit -keystore "$ks" "$@"; }; \
    kt -list >/dev/null \
    && kt -list -v \
       | awk '/^Alias name: /{a=substr($0,13)} /^Owner: /{if (tolower(a" "$0) ~ /emudhra|emsign|aaa certificate services/) print a}' \
       | while IFS= read -r a; do kt -delete -alias "$a" || exit 1; done \
    && ! kt -list -v | grep -iqE 'emudhra|emsign|AAA Certificate Services'

FROM flink:1.20.5-scala_2.12-java17@sha256:b5f45470f4fb459b074e9da0ffe6ccf1f6b653d99b315a7b74563ceb5c2df2b8 AS flink
FROM apache/beam_python3.11_sdk:2.76.0@sha256:e1964c6453c6412ee6228272fc09414a9d782fb8ccb7c475db06239f40e667e0 AS beam

FROM python:3.11-slim-bookworm@sha256:a36c24f9cbdf4fd0f52d67f0823eeac19c2028c637cecc392d97f980d4fec56b

# Paquets Debian 12 épinglés.
# OpenShift (UID arbitraire, GID 0) : chemins inscriptibles en 10001:0, g=u (registre F9.5, 2026-10-10).
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-1+b3 \
        curl=7.88.1-10+deb12u15 \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd -g 10001 graal \
    && useradd -u 10001 -g graal -d /home/graal -m -s /bin/bash graal \
    && mkdir -p /workspace/files \
    && chown -R 10001:0 /workspace /home/graal \
    && chmod -R g=u /workspace /home/graal

COPY --from=jre /opt/java/openjdk /opt/java/openjdk
RUN /opt/java/openjdk/bin/java -version 2>&1 | grep -q 'version "17\.0\.21\.1' || { echo "JDK attendu 17.0.21.1" >&2; /opt/java/openjdk/bin/java -version >&2; exit 1; }
COPY --from=flink /opt/flink /opt/flink
COPY --from=beam /opt/apache/beam/boot /opt/apache/beam/boot

ENV JAVA_HOME=/opt/java/openjdk \
    FLINK_HOME=/opt/flink \
    PATH=/opt/flink/bin:/opt/java/openjdk/bin:/usr/local/bin:/usr/local/sbin:/usr/sbin:/usr/bin:/sbin:/bin

# Mêmes ajouts que runtime-images/flink/Dockerfile (garder les deux listes identiques).
# OpenShift (UID arbitraire, GID 0) : chemins inscriptibles en 10001:0, g=u (registre F9.5, 2026-10-10).
RUN set -eu; \
    mkdir -p /opt/flink/plugins/s3-fs-hadoop /opt/flink/usrlib; \
    cp /opt/flink/opt/flink-s3-fs-hadoop-1.20.5.jar /opt/flink/plugins/s3-fs-hadoop/; \
    m2=https://repo1.maven.org/maven2; \
    fetch() { curl -fsSL -o "/opt/flink/lib/$(basename "$1")" "$m2/$1"; \
              echo "$2  /opt/flink/lib/$(basename "$1")" | sha256sum -c -; }; \
    fetch org/apache/iceberg/iceberg-flink-runtime-1.20/1.12.0/iceberg-flink-runtime-1.20-1.12.0.jar \
          ee41221e55af021b61e485c2a22585bc8ada096c1cb81c470c832324fb0429f2; \
    fetch org/apache/iceberg/iceberg-aws-bundle/1.12.0/iceberg-aws-bundle-1.12.0.jar \
          dd7e49ffa4ac9b215bed846581991259e3aec9bb2fa08d6cec029c46cd66d957; \
    fetch org/apache/hadoop/hadoop-client-api/3.4.3/hadoop-client-api-3.4.3.jar \
          6443332781f26a7199009d9517cd1eb013fbf54ca1c9759a2a9e487542b1d52a; \
    fetch org/apache/hadoop/hadoop-client-runtime/3.4.3/hadoop-client-runtime-3.4.3.jar \
          bd20267b0555766ae84697dd888f074ca326d8e2ec3c0008928a6ac2966c67de; \
    fetch commons-logging/commons-logging/1.3.5/commons-logging-1.3.5.jar \
          6d7a744e4027649fbb50895df9497d109f98c766a637062fe8d2eabbb3140ba4; \
    chown -R 10001:0 /opt/flink/conf /opt/flink/log /opt/flink/usrlib; \
    chmod -R g=u /opt/flink/conf /opt/flink/log /opt/flink/usrlib

COPY requirements.lock /tmp/requirements.lock
# Index PyPI : la CI (`kaniko-build` du catalogue) passe le cache de la plateforme (Artifact
# Keeper sur build) ; ailleurs, PyPI. Les fichiers servis sont ceux de PyPI : --require-hashes tient.
ARG PIP_INDEX_URL=https://pypi.org/simple/
# Délai des clients : la CI passe 300 s — un amont
# muet fait servir l'index périmé du cache en ~30 s. Défauts = ceux de pip et uv.
ARG PIP_DEFAULT_TIMEOUT=15
ARG UV_HTTP_TIMEOUT=30
# --no-deps : le verrou est la fermeture complète (uv, hashes) ; pip ne doit rien résoudre. Nécessaire
# depuis le 2026-10-22 : pillow 13.0.0 (seule version qui corrige CVE-2026-112403, CRITICAL) est refusé
# par la déclaration `pillow<13` d'apache-beam 2.76.0 (2.77.0 aussi), que pip appliquerait. Beam
# n'importe PIL que dans apache_beam.ml (inférence, embeddings) et ses exemples, hors du chemin
# d'un pipeline Flink (mesuré le 2026-10-22). `pip check` s'en plaint donc : il n'est pas lancé ici.
RUN pip install --no-cache-dir --no-deps --require-hashes --only-binary=:all: -r /tmp/requirements.lock \
    && rm /tmp/requirements.lock

ENV HOME=/home/graal \
    FLINK_LOG_DIR=/tmp/flink-log \
    RUN_PYTHON_SDK_IN_DEFAULT_ENVIRONMENT=1 \
    PIP_USER=1
# Répertoire courant INSCRIPTIBLE : le harnais PROCESS (`boot`) hérite du répertoire courant du
# taskmanager et y écrit pipeline_options.json ; sous /opt/flink (racine en lecture seule) il
# mourait (« unable to create pipeline_options.json: read-only file system », mesuré le
# 2026-09-28). Les scripts de Flink ne dépendent pas du répertoire courant (FLINK_HOME).
WORKDIR /tmp
USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["flink", "--version"]
