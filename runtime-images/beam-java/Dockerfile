# SPDX-License-Identifier: Apache-2.0
# beam-java — pilote des pipelines Beam en Java (docs/design/orchestrateur-runs.md §3.22, catalogue
# §3.27) : JRE 17 + Beam 2.76.0 (SDK, DirectRunner, FlinkRunner 1.20, E/S S3 par le SDK AWS v2).
#   direct : java -cp /workspace/files/<jar> "$GRAAL_MAIN_CLASS" --runner=DirectRunner \
#            --targetParallelism=$GRAAL_CPUS
#   flink  : java -cp <jar> Main --runner=FlinkRunner --flinkMaster=jobmanager.r-<clé>…:8081 …
# Un jar autonome (« fat ») de l'utilisateur n'a besoin que du JRE. Pour un jar mince, Beam et ses
# runners sont dans /opt/beam/lib : -cp "/workspace/files/<jar>:$BEAM_CLASSPATH" (jar de
# l'utilisateur EN PREMIER).
#
# Les jars de /opt/beam/lib sont résolus depuis Maven Central au build (étape `deps`, pom.xml) et
# vérifiés un à un contre lib.sha256 (liste exacte). JRE 17 : celui de la fiche ; Flink 1.20 et Beam
# 2.76 le prennent en charge.
# Contrat pod (§6.4) : tini en PID 1, curl, uid/gid 10001 ; écritures dans HOME, /tmp, /workspace
# (le DirectRunner et le mini-cluster Flink n'écrivent que dans java.io.tmpdir).

# --- étape 1 : résolution Maven, vérification sha256 jar par jar ---
# Aucun code téléchargé n'est exécuté avant d'avoir été vérifié :
#   1. maven-dependency-plugin 3.8.1 et toute sa fermeture (plugins.sha256 : 219 .jar/.pom,
#      liste exacte) sont téléchargés par curl dans le dépôt local et vérifiés par
#      sha256sum -c AVANT le premier `mvn` ;
#   2. Maven appelle le plugin par ses coordonnées complètes (pas de résolution de préfixe) et
#      son dépôt de plugins est injoignable (pom.xml) : un fichier de plugin absent de la liste
#      fait échouer le build au lieu d'être téléchargé ;
#   3. les jars de l'image, jamais exécutés ici, sont comparés à lib.sha256 (liste exacte),
#      et la fermeture du plugin est revérifiée après coup.
# Régénérer plugins.sha256 (changement de version du plugin) : voir runtime-images/README.md.
FROM maven:3.9.16-eclipse-temurin-17-noble@sha256:f1ab639371711ac150c8e344bff7d39d8161c17a531b5dd653d3fa03af554807 AS deps
# Maven Central par le cache de la plateforme (Artifact Keeper) quand la CI le passe
# (kaniko-build MAVEN_MIRROR_URL) : mêmes fichiers, les sha256 ci-dessous font foi.
ARG MAVEN_MIRROR_URL=https://repo1.maven.org/maven2
# `external:*` et non `central` : le pluginRepository du pom s'appelle aussi `central` et pointe
# exprès sur file:///nonexistent (un plugin hors plugins.sha256 doit échouer, pas se télécharger).
# `external:*` exclut les dépôts file:// — le garde tient, seules les dépendances passent au cache.
COPY pom.xml lib.sha256 plugins.sha256 /build/
WORKDIR /build
RUN set -eu; \
    awk -v base="${MAVEN_MIRROR_URL%/}" '{ printf "url = \"%s/%s\"\noutput = \"/tmp/m2/%s\"\n", base, $2, $2 }' \
        /build/plugins.sha256 > /tmp/plugins.curl; \
    printf '<settings><mirrors><mirror><id>platform-cache</id><mirrorOf>external:*</mirrorOf><url>%s</url></mirror></mirrors></settings>\n' \
        "$MAVEN_MIRROR_URL" > /tmp/mirror-settings.xml; \
    curl -fsSL --create-dirs --parallel --parallel-max 8 -K /tmp/plugins.curl; \
    (cd /tmp/m2 && sha256sum -c --quiet --strict /build/plugins.sha256); \
    mvn -B -q --strict-checksums -s /tmp/mirror-settings.xml -Dmaven.repo.local=/tmp/m2 \
        org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies \
        -DincludeScope=runtime -DoutputDirectory=/opt/beam/lib; \
    (cd /tmp/m2 && sha256sum -c --quiet --strict /build/plugins.sha256); \
    cd /opt/beam/lib; \
    sha256sum *.jar | LC_ALL=C sort -k2 | diff -u /build/lib.sha256 -

# --- étape 2 : image finale ---
FROM eclipse-temurin:17.0.21.1_2-jre-noble@sha256:115348f555cbf3025f5e4815e942538d642038a74976b6236cd6130f3b039004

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

COPY --from=deps /opt/beam/lib /opt/beam/lib
# CVE-2026-114938 (CRITICAL, OpenJDK, compilateur JIT sur x86-64 AVX-512 VBMI) : JDK du 2026-11-17 au moins
# (11.0.33.1, 17.0.21.1, 21.0.13.1, 25.0.5.1). Garde : le build échoue si la JVM n'est pas à cette version.
RUN /opt/java/openjdk/bin/java -version 2>&1 | grep -q 'version "17\.0\.21\.1' || { echo "JDK attendu 17.0.21.1" >&2; /opt/java/openjdk/bin/java -version >&2; exit 1; }

# CVE-2026-114820 (CVSS 9.1, avis OpenJDK du 2026-10-24, JDK-8395690) : les clés de huit intermédiaires
# eMudhra sont compromises ; une JVM qui fait confiance aux racines emSign accepte un certificat forgé.
# trivy ne voit pas un JRE posé par archive : aucun rapport ne le signalait. Geste de
# https://openjdk.org/emudhra, même recette que backend/Dockerfile (#801) : retrait PAR MOTIF (alias ou
# sujet : les alias de Temurin sont tirés du sujet), puis garde — le build échoue si le magasin est
# illisible ou s'il y reste une entrée eMudhra/emSign/« AAA Certificate Services ».
# Mesuré le 2026-11-11 dans l'image épinglée (sha256:ebefb41a…) : Temurin 17.0.20.1+1, 118 entrées dont 4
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
    BEAM_CLASSPATH=/opt/beam/lib/*
WORKDIR /home/graal
USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["java", "-version"]
