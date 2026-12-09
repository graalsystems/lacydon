# SPDX-License-Identifier: Apache-2.0
# beam-python — pilote des pipelines Beam en Python (docs/design/orchestrateur-runs.md §3.22,
# catalogue §3.27) : Python 3.11 + apache-beam[aws] 2.76.0 + JRE 17 + serveur de jobs Flink.
#   direct : python3 -m <module> --runner=DirectRunner --direct_num_workers=$GRAAL_CPUS \
#            --direct_running_mode=multi_processing
#   flink  : --runner=FlinkRunner --flink_master=jobmanager.r-<clé>…:8081 \
#            --flink_job_server_jar=$BEAM_FLINK_JOB_SERVER_JAR --environment_type=PROCESS \
#            --environment_config='{"command":"/opt/apache/beam/boot"}'
# Le serveur de jobs est PRÉCHARGÉ : sans --flink_job_server_jar, le SDK le télécharge au démarrage
# (JavaJarJobServer.path_to_jar), ce que l'egress fermé de graal-run interdit. Le SDK le lance dans
# ce pod, sur localhost, ports dynamiques : d'où le JRE. Les taskmanagers utilisent l'image
# `flink-beam`, qui DOIT garder le même Python (3.11) et le même verrou pip (requirements.lock).
#
# Socle : le même python:3.11-slim-bookworm, au même condensat, que runtime-images/python et
# flink-beam. JRE Temurin 17 copié depuis son image officielle (épinglée) : binaire portable
# (glibc >= 2.17), pas de paquet Debian dont la version épinglée disparaîtrait du miroir.
# Python : pip install --require-hashes (chaque roue vérifiée par sha256), roues seulement.
# Contrat pod (§6.4) : tini en PID 1, curl, uid/gid 10001 ; écritures dans HOME, /tmp, /workspace.
FROM eclipse-temurin:17.0.21.1_2-jre-noble@sha256:115348f555cbf3025f5e4815e942538d642038a74976b6236cd6130f3b039004 AS jre

# CVE-2026-114820 (CVSS 9.1, avis OpenJDK du 2026-10-24, JDK-8395690) : les clés de huit intermédiaires
# eMudhra sont compromises ; une JVM qui fait confiance aux racines emSign accepte un certificat forgé.
# trivy ne voit pas un JRE posé par archive : aucun rapport ne le signalait. Geste de
# https://openjdk.org/emudhra, même recette que backend/Dockerfile (#801) : retrait PAR MOTIF (alias ou
# sujet : les alias de Temurin sont tirés du sujet), puis garde — le build échoue si le magasin est
# illisible ou s'il y reste une entrée eMudhra/emSign/« AAA Certificate Services ».
# Fait dans l'étape du JRE, recopié tel quel plus bas. Mesuré le 2026-11-11 dans les images épinglées
# (sha256:472c1768… et bfb5b0e5…) : Temurin 17.0.20.1+1, 118 entrées dont 4 emSign → 114.
# À retirer quand le JRE embarquera JDK-8395690.
RUN ks=/opt/java/openjdk/lib/security/cacerts; \
    kt() { /opt/java/openjdk/bin/keytool -J-Duser.language=en -storepass changeit -keystore "$ks" "$@"; }; \
    kt -list >/dev/null \
    && kt -list -v \
       | awk '/^Alias name: /{a=substr($0,13)} /^Owner: /{if (tolower(a" "$0) ~ /emudhra|emsign|aaa certificate services/) print a}' \
       | while IFS= read -r a; do kt -delete -alias "$a" || exit 1; done \
    && ! kt -list -v | grep -iqE 'emudhra|emsign|AAA Certificate Services'

FROM python:3.11-slim-bookworm@sha256:a36c24f9cbdf4fd0f52d67f0823eeac19c2028c637cecc392d97f980d4fec56b

# Paquets Debian 12 épinglés.
# OpenShift (UID arbitraire, GID 0) : chemins inscriptibles en 10001:0, g=u (registre F9.5, 2026-10-10).
# libbrotli1 1.0.9-2+deb12u1 (sécurité Debian) : CVE-2026-111497, CRITICAL (débordement du décodeur) ;
# épinglé le 2026-11-07, l'exception de .trivyignore.yaml expire le 2026-11-21.
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-1+b3 \
        curl=7.88.1-10+deb12u15 \
        libbrotli1=1.0.9-2+deb12u1 \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd -g 10001 graal \
    && useradd -u 10001 -g graal -d /home/graal -m -s /bin/bash graal \
    && mkdir -p /workspace/files \
    && chown -R 10001:0 /workspace /home/graal \
    && chmod -R g=u /workspace /home/graal

COPY --from=jre /opt/java/openjdk /opt/java/openjdk
RUN /opt/java/openjdk/bin/java -version 2>&1 | grep -q 'version "17\.0\.21\.1' || { echo "JDK attendu 17.0.21.1" >&2; /opt/java/openjdk/bin/java -version >&2; exit 1; }
ENV JAVA_HOME=/opt/java/openjdk \
    PATH=/opt/java/openjdk/bin:/usr/local/bin:/usr/local/sbin:/usr/sbin:/usr/bin:/sbin:/bin

COPY requirements.lock /tmp/requirements.lock
# Index PyPI : la CI (`kaniko-build` du catalogue) passe le cache de la plateforme (Artifact
# Keeper sur build) ; ailleurs, PyPI. Les fichiers servis sont ceux de PyPI : --require-hashes tient.
ARG PIP_INDEX_URL=https://pypi.org/simple/
# Délai des clients : la CI passe 300 s — un amont
# muet fait servir l'index périmé du cache en ~30 s. Défauts = ceux de pip et uv.
ARG PIP_DEFAULT_TIMEOUT=15
ARG UV_HTTP_TIMEOUT=30
# --no-deps : le verrou est la fermeture complète (uv, hashes) ; pip ne doit rien résoudre. Même
# raison que flink-beam (2026-10-22) : pillow 13.0.0, seule version qui corrige CVE-2026-112403
# (CRITICAL), est refusé par la déclaration `pillow<13` d'apache-beam 2.76.0, que pip appliquerait.
# Beam n'importe PIL que dans apache_beam.ml et ses exemples. `pip check` s'en plaindrait : pas lancé.
RUN pip install --no-cache-dir --no-deps --require-hashes --only-binary=:all: -r /tmp/requirements.lock \
    && rm /tmp/requirements.lock

# Serveur de jobs Flink 1.20 de Beam 2.76.0 (Maven Central, sha1 publié vérifié puis sha256 figé).
RUN mkdir -p /opt/beam/jars \
    && curl -fsSL -o /opt/beam/jars/beam-runners-flink-1.20-job-server-2.76.0.jar \
        https://repo1.maven.org/maven2/org/apache/beam/beam-runners-flink-1.20-job-server/2.76.0/beam-runners-flink-1.20-job-server-2.76.0.jar \
    && echo "bbb8b0345b6e6d179d25d04a70507c59336cd3ae8c56ab75e2609286410a17d1  /opt/beam/jars/beam-runners-flink-1.20-job-server-2.76.0.jar" \
        | sha256sum -c -

ENV HOME=/home/graal \
    BEAM_FLINK_JOB_SERVER_JAR=/opt/beam/jars/beam-runners-flink-1.20-job-server-2.76.0.jar
WORKDIR /home/graal
USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["python3", "-c", "import apache_beam; print(apache_beam.__version__)"]
