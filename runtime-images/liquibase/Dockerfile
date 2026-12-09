# SPDX-License-Identifier: Apache-2.0
# liquibase — runtime du type `database-migration` (docs/design/orchestrateur-runs.md §3.15,
# catalogue §3.27) : JRE 21 + Liquibase 4.33.0 + pilotes JDBC libres (PostgreSQL, MariaDB). MariaDB Connector/J
# (LGPL-2.1) sert AUSSI MySQL (URL jdbc:mariadb://, backend JdbcUtils ; prouvé contre mysql:8.4 le 2026-11-12) : le
# Connector/J d'Oracle (GPLv2 + Universal FOSS Exception) n'entre pas dans cette image publique (README).
# Démarrage (fiche §3.15) : `liquibase --defaults-file=/opt/graal/run/liquibase.properties update`,
# mot de passe par LIQUIBASE_COMMAND_PASSWORD (unseal), jamais dans la ConfigMap.
#
# LICENCE : Liquibase 5.x est sous FSL-1.1-ALv2 (Functional Source License), donc exclu ; 4.33.0 est
# la dernière 4.x, sous Apache-2.0 (voir pom.xml). L'archive officielle n'est pas utilisée (elle
# embarque liquibase-commercial, propriétaire, et des pilotes non libres) : les jars sont résolus
# depuis Maven Central (étape `deps`) et chacun est vérifié contre lib.sha256 (liste exacte : un jar
# en plus ou en moins fait échouer le build). Pilotes propriétaires (Oracle, SQL Server, DB2) : non
# inclus ; ils s'ajoutent au run par --classpath si leur licence le permet.
#
# Contrat pod (§6.4) : tini en PID 1, curl, git, jq, uid/gid 10001. Liquibase n'écrit que dans /tmp
# (java.io.tmpdir) : compatible readOnlyRootFilesystem. Les statistiques d'usage anonymes que
# Liquibase envoie par défaut depuis 4.30 sont coupées (l'egress de graal-run est fermé de toute façon).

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
        -DincludeScope=runtime -DoutputDirectory=/opt/liquibase/lib; \
    (cd /tmp/m2 && sha256sum -c --quiet --strict /build/plugins.sha256); \
    cd /opt/liquibase/lib; \
    sha256sum *.jar | LC_ALL=C sort -k2 | diff -u /build/lib.sha256 -

# --- étape 2 : image finale ---
FROM eclipse-temurin:21.0.13.1_2-jre-noble@sha256:d8c4be3c3bfbb003cf84ce7ad32dd73533cee8f21bd8a0a1f9a38eaddcdfd443

# Paquets Ubuntu 24.04 épinglés (curl est déjà dans le socle, on fige sa version).
# git et jq (2026-10-06) : le script du run (backend database-migration.run.sh.ftl) clone le dépôt
# du changelog (`git clone`) et lit le jeton de l'identité (`jq`). L'image publiée au SHA 9ff29ca0
# n'avait ni l'un ni l'autre : aucun run database-migration ne pouvait aboutir (mesuré sur k3d).
# OpenShift (UID arbitraire, GID 0) : chemins inscriptibles en 10001:0, g=u (registre F9.5, 2026-10-10).
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-1 \
        curl=8.5.0-2ubuntu10.16 \
        git=1:2.43.0-1ubuntu7.5 \
        jq=1.7.1-3ubuntu0.24.04.3 \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd -g 10001 graal \
    && useradd -u 10001 -g graal -d /home/graal -m -s /bin/bash graal \
    && mkdir -p /workspace/files \
    && chown -R 10001:0 /workspace /home/graal \
    && chmod -R g=u /workspace /home/graal

COPY --from=deps /opt/liquibase/lib /opt/liquibase/lib
COPY --chmod=0755 liquibase /usr/local/bin/liquibase
# CVE-2026-114938 (CRITICAL, OpenJDK, compilateur JIT sur x86-64 AVX-512 VBMI) : JDK du 2026-11-17 au moins
# (11.0.33.1, 17.0.21.1, 21.0.13.1, 25.0.5.1). Garde : le build échoue si la JVM n'est pas à cette version.
RUN /opt/java/openjdk/bin/java -version 2>&1 | grep -q 'version "21\.0\.13\.1' || { echo "JDK attendu 21.0.13.1" >&2; /opt/java/openjdk/bin/java -version >&2; exit 1; }

# CVE-2026-114820 (CVSS 9.1, avis OpenJDK du 2026-10-24, JDK-8395690) : les clés de huit intermédiaires
# eMudhra sont compromises ; une JVM qui fait confiance aux racines emSign accepte un certificat forgé.
# trivy ne voit pas un JRE posé par archive : aucun rapport ne le signalait. Geste de
# https://openjdk.org/emudhra, même recette que backend/Dockerfile (#801) : retrait PAR MOTIF (alias ou
# sujet : les alias de Temurin sont tirés du sujet), puis garde — le build échoue si le magasin est
# illisible ou s'il y reste une entrée eMudhra/emSign/« AAA Certificate Services ».
# Mesuré le 2026-11-11 dans l'image épinglée (sha256:b0c11cc6…) : Temurin 21.0.12.1+1, 118 entrées dont 4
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
    LIQUIBASE_HOME=/opt/liquibase \
    LIQUIBASE_ANALYTICS_ENABLED=false
WORKDIR /home/graal
USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["liquibase", "--version"]
