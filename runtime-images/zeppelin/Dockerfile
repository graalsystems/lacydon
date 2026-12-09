# SPDX-License-Identifier: Apache-2.0
# zeppelin — espace Apache Zeppelin (docs/design/orchestrateur-runs.md §4.2 ; catalogue
# §3.27). Apache Zeppelin 0.12.1 (archive netinst officielle, sha512 vérifié), Apache-2.0,
# sur Temurin JRE 11 (Ubuntu 24.04) : Zeppelin 0.12 cible Java 11.
#
# Pourquoi pas l'image apache/zeppelin:0.12.1 : Ubuntu 20.04 (fin de support standard),
# 707 Mo d'archive « all » + conda Python 3.9 et R, uid 1000.
#
# Contrat (§4.2) : serveur sur 127.0.0.1:8080 (ZEPPELIN_ADDR) derrière `guard` (8443),
# interprètes en mode LOCAL (processus du même pod ; ZEPPELIN_RUN_MODE=local et lanceurs
# K8s/Yarn/Docker/Cluster retirés : aucun pod ne peut être créé). Interprètes gardés :
# md, sh, python (python3 d'Ubuntu, `python` via python-is-python3, propriété
# zeppelin.python par défaut), angular. Retirés : spark, spark-submit, flink, flink-cmd, r, jupyter,
# influxdb (dépendances absentes de l'image) ; notes d'exemple retirées.
# Écritures : configuration, journaux, PID, dépôt local, war décompressé dans
# /tmp/zeppelin ; notes dans /workspace/notebook : compatible readOnlyRootFilesystem.
#
# Écoute (2026-09-28) : Zeppelin 0.12.1 ouvre ses serveurs Thrift (serveur d'événements du
# serveur, un par processus d'interpréteur) par `new TServerSocket(port)`, sur TOUTES les
# interfaces, sans option pour l'empêcher ; l'interpréteur python ouvre sa passerelle py4j sur
# l'IP du conteneur. Trois réglages les ramènent sur la boucle locale :
#   - ZEPPELIN_LOCAL_IP=127.0.0.1 : l'adresse que serveur et interpréteurs s'annoncent ;
#   - zeppelin.python.gatewayserver_address=127.0.0.1 (interpreter-setting.json de python) ;
#   - bind-loopback.so en LD_PRELOAD : tout bind() TCP sur l'adresse quelconque devient
#     127.0.0.1 (source et raisons : bind-loopback.c). Compilé dans l'étape `shim`.
# Le smoke vérifie qu'aucune socket n'écoute ailleurs que sur la boucle locale.

# --- étape 1 : bibliothèque bind-loopback.so (même socle, même glibc) ---
FROM eclipse-temurin:11.0.33.1_1-jre-noble@sha256:da2beedfcb6fddc2bddb6b34acdcda398ecd462171a7129e39dd6377a6668c61 AS shim
ARG DEBIAN_FRONTEND=noninteractive
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        gcc-13=13.3.0-6ubuntu2~24.04.1 \
        libc6-dev=2.39-0ubuntu8.13 \
    && rm -rf /var/lib/apt/lists/*
COPY bind-loopback.c /src/bind-loopback.c
RUN gcc-13 -O2 -Wall -Wextra -Werror -fPIC -shared -o /src/bind-loopback.so /src/bind-loopback.c -ldl

# --- étape 2 : image finale ---
FROM eclipse-temurin:11.0.33.1_1-jre-noble@sha256:da2beedfcb6fddc2bddb6b34acdcda398ecd462171a7129e39dd6377a6668c61

LABEL org.opencontainers.image.title="graal-runtime/zeppelin" \
      org.opencontainers.image.licenses="Apache-2.0"

ARG DEBIAN_FRONTEND=noninteractive
ARG ZEPPELIN_VERSION=0.12.1
# https://archive.apache.org/dist/zeppelin/zeppelin-0.12.1/zeppelin-0.12.1-bin-netinst.tgz.sha512
ARG ZEPPELIN_SHA512=08469f0839e2949ff9ea0c04ca94d4ef6906345e6f057368f17ac58f3768434cc4b35cae727f83ae777936095e4bc87947035c55a3d365eea22778d0474c4d33

# OpenShift (UID arbitraire, GID 0) : chemins inscriptibles en 10001:0, g=u (registre F9.5, 2026-10-10).
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-1 \
        curl=8.5.0-2ubuntu10.16 \
        python3=3.12.3-0ubuntu2.1 \
        python-is-python3=3.11.4-1 \
    && rm -rf /var/lib/apt/lists/* \
    && p="zeppelin/zeppelin-${ZEPPELIN_VERSION}/zeppelin-${ZEPPELIN_VERSION}-bin-netinst.tgz" \
    && { curl -fsSL -o /tmp/zeppelin.tgz "https://dlcdn.apache.org/$p" \
         || curl -fsSL -o /tmp/zeppelin.tgz "https://archive.apache.org/dist/$p"; } \
    && echo "${ZEPPELIN_SHA512}  /tmp/zeppelin.tgz" | sha512sum -c - \
    && mkdir -p /opt/zeppelin \
    && tar -xzf /tmp/zeppelin.tgz -C /opt/zeppelin --strip-components=1 \
    && rm /tmp/zeppelin.tgz \
    && cd /opt/zeppelin \
    && rm -rf interpreter/spark interpreter/spark-submit interpreter/flink interpreter/flink-cmd \
        interpreter/r interpreter/jupyter interpreter/influxdb \
        plugins/Launcher/K8sStandardInterpreterLauncher plugins/Launcher/YarnInterpreterLauncher \
        plugins/Launcher/DockerInterpreterLauncher plugins/Launcher/ClusterInterpreterLauncher \
        plugins/Launcher/SparkInterpreterLauncher plugins/Launcher/FlinkInterpreterLauncher \
        k8s notebook/* \
    && python3 -c 'import json; p = "/opt/zeppelin/interpreter/python/interpreter-setting.json"; d = json.load(open(p)); d[0]["properties"]["zeppelin.python.gatewayserver_address"] = {"envName": None, "propertyName": "zeppelin.python.gatewayserver_address", "defaultValue": "127.0.0.1", "description": "graal : passerelle py4j sur la boucle locale", "type": "string"}; json.dump(d, open(p, "w"), indent=2)' \
    && groupadd -g 10001 graal \
    && useradd -u 10001 -g graal -d /home/graal -m -s /bin/bash graal \
    && chown -R 10001:0 /home/graal \
    && chmod -R g=u /home/graal

COPY --from=shim /src/bind-loopback.so /usr/local/lib/graal/bind-loopback.so

# CVE CRITICAL (Trivy, 2026-10-15 ; 0.12.1 est la dernière Zeppelin publiée) : chaque jar listé
# dans remplacements.sha256 remplace dans lib/ le jar du MÊME artefact (mina-core, bouncycastle,
# jersey), vérifié par sha256 AVANT usage ; le build ÉCHOUE si l'ancien est absent ou en double.
# Reste, en exception datée (.trivyignore.yaml) : jinjava 2.4.0 fondu dans l'interpréteur sh
# (zeppelin-shell-0.12.1.jar).
# Jackson 1 RETIRÉ de lib/ (2026-11-11, CVE-2019-10202 de jackson-mapper-asl 1.9.13, sans correctif) :
# sur les 244 jars de lib/ et ceux des interpréteurs gardés, seul frontend-plugin-core-1.6 en
# référence les classes (org/codehaus/jackson), et dans la seule classe NPMInstaller : l'installation
# de node/npm pour construire un paquet Helium, qui télécharge depuis Internet (egress fermé dans
# graal-run : la fonction ne peut pas aboutir). Le build échoue si un autre jar de lib/ en dépend
# encore ou si les deux jars sont absents (archive changée).
COPY remplacements.sha256 /tmp/remplacements.sha256
RUN set -eu; \
    cd /opt/zeppelin/lib; \
    grep -v '^#' /tmp/remplacements.sha256 | while read -r sha chemin; do \
      f="${chemin##*/}"; v="$(basename "$(dirname "$chemin")")"; art="${f%-"$v".jar}"; \
      curl -fsSL --retry 3 -o "/tmp/$f" "https://repo1.maven.org/maven2/$chemin"; \
      echo "$sha  /tmp/$f" | sha256sum -c --quiet -; \
      set -- $(ls "$art"-[0-9]*.jar); \
      [ "$#" -eq 1 ] || { echo "$art : $# jar(s) dans lib/, 1 attendu" >&2; exit 1; }; \
      rm "$1"; mv "/tmp/$f" "$f"; chmod 0644 "$f"; echo "$1 -> $f"; \
    done; \
    rm /tmp/remplacements.sha256; \
    test -z "$(ls | grep -E '^(mina-core-2\.0\.7|bc[a-z]+-jdk18on-1\.80|jersey-.*-3\.1\.9)')"; \
    rm jackson-mapper-asl-1.9.13.jar jackson-core-asl-1.9.13.jar; \
    python3 -c 'import sys, zipfile, glob; r = [j for j in sorted(glob.glob("*.jar")) if j != "frontend-plugin-core-1.6.jar" and any(b"org/codehaus/jackson" in z.read(n) for z in [zipfile.ZipFile(j)] for n in z.namelist() if n.endswith(".class"))]; print("Jackson 1 encore référencé par :", r, file=sys.stderr) if r else None; sys.exit(1 if r else 0)'; \
    test -z "$(ls | grep -E '^jackson-(mapper|core)-asl-')"
# CVE-2026-114938 (CRITICAL, OpenJDK, compilateur JIT sur x86-64 AVX-512 VBMI) : JDK du 2026-11-17 au moins
# (11.0.33.1, 17.0.21.1, 21.0.13.1, 25.0.5.1). Garde : le build échoue si la JVM n'est pas à cette version.
RUN /opt/java/openjdk/bin/java -version 2>&1 | grep -q 'version "11\.0\.33\.1' || { echo "JDK attendu 11.0.33.1" >&2; /opt/java/openjdk/bin/java -version >&2; exit 1; }

# CVE-2026-114820 (CVSS 9.1, avis OpenJDK du 2026-10-24, JDK-8395690) : les clés de huit intermédiaires
# eMudhra sont compromises ; une JVM qui fait confiance aux racines emSign accepte un certificat forgé.
# trivy ne voit pas un JRE posé par archive : aucun rapport ne le signalait. Geste de
# https://openjdk.org/emudhra, même recette que backend/Dockerfile (#801) : retrait PAR MOTIF (alias ou
# sujet : les alias de Temurin sont tirés du sujet), puis garde — le build échoue si le magasin est
# illisible ou s'il y reste une entrée eMudhra/emSign/« AAA Certificate Services ».
# Mesuré le 2026-11-11 dans l'image épinglée (sha256:092e5e6d…) : Temurin 11.0.32.1+1, 118 entrées dont 4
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
    LD_PRELOAD=/usr/local/lib/graal/bind-loopback.so \
    ZEPPELIN_LOCAL_IP=127.0.0.1 \
    ZEPPELIN_HOME=/opt/zeppelin \
    ZEPPELIN_ADDR=127.0.0.1 \
    ZEPPELIN_PORT=8080 \
    ZEPPELIN_RUN_MODE=local \
    ZEPPELIN_LOG_DIR=/tmp/zeppelin/logs \
    ZEPPELIN_PID_DIR=/tmp/zeppelin/run \
    ZEPPELIN_CONFIG_FS_DIR=/tmp/zeppelin/conf \
    ZEPPELIN_INTERPRETER_LOCALREPO=/tmp/zeppelin/local-repo \
    ZEPPELIN_WAR_TEMPDIR=/tmp/zeppelin/webapps \
    ZEPPELIN_SEARCH_INDEX_PATH=/tmp/zeppelin/index \
    ZEPPELIN_NOTEBOOK_DIR=/workspace/notebook
WORKDIR /opt/zeppelin
USER 10001:10001

EXPOSE 8080
ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["/opt/zeppelin/bin/zeppelin.sh"]
