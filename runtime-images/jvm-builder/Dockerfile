# SPDX-License-Identifier: Apache-2.0
# jvm-builder — image de l'init `compile` du type lowcode en mode flink (docs/design/orchestrateur-runs.md
# §3.4, catalogue §3.27 : « JDK 17 + Maven + dépôt hors ligne (Beam, Flink Table API) »). Le générateur
# lowcode produit du Java et un pom.xml (lowcode/src/etl/dag/visitors/languages/flink/buffer.py) ;
# l'init lance `mvn -B package` dans /workspace et le jar produit passe au conteneur `main` (§3.9).
#
# HORS LIGNE : l'egress de graal-run est fermé. Tout ce que `mvn clean package` demande pour
#   - le pom de lowcode, avec toutes les dépendances que ses visiteurs peuvent ajouter
#     (seed/lowcode-flink), versions remplacées par le profil « graal » de settings.xml ;
#   - un pipeline Beam 2.76.0 en jar autonome, runners Direct et Flink 1.20 (seed/beam) ;
# est posé au BUILD (étape `seed`) depuis la liste exacte repo.sha256 (2057 .jar et .pom de Maven
# Central) : curl, puis sha256sum -c AVANT le premier `mvn` — plugins compris, rien de téléchargé
# n'est exécuté sans avoir été vérifié. Les deux projets de seed/ sont ensuite construits HORS
# LIGNE (-o) : ce qui manquerait à la liste fait échouer le build au lieu d'être téléchargé ; le
# dépôt final est recomparé à repo.sha256 (un fichier en plus, en moins ou modifié : échec).
# À l'exécution, Maven lit ce dépôt en lecture seule
# (`maven.repo.local.tail`, settings.xml) et n'écrit que dans HOME (~/.m2) et /workspace.
# Pour ajouter une dépendance : l'ajouter à un projet de seed/, reconstruire, régénérer repo.sha256.
#
# Taille : depuis le 2026-10-15 le gabarit lowcode ne tire plus hadoop-client, hadoop-aws (SDK AWS
# `bundle`, ~690 Mo) ni flink-test-utils — inutiles au code Flink généré (API Table seule, S3 par le
# greffon de l'image flink) : 2468 -> 2057 fichiers, image 1,67 Go -> 0,83 Go. repo.sha256 régénéré
# en résolvant EN LIGNE les deux projets de seed/ dans cette même image maven (profil « graal »).
# Contrat pod (§6.4) : tini en PID 1, curl, uid/gid 10001, rien d'écrit hors HOME, /tmp, /workspace.

# --- étape 1 : amorçage du dépôt hors ligne ---
FROM maven:3.9.16-eclipse-temurin-17-noble@sha256:f1ab639371711ac150c8e344bff7d39d8161c17a531b5dd653d3fa03af554807 AS seed
# Maven Central par le cache de la plateforme (Artifact Keeper) quand la CI le passe
# (kaniko-build MAVEN_MIRROR_URL) : mêmes fichiers, les sha256 ci-dessous font foi.
ARG MAVEN_MIRROR_URL=https://repo1.maven.org/maven2
COPY settings.xml repo.sha256 /build/
COPY seed /build/seed
RUN set -eu; \
    sed -e '/maven.repo.local.tail/d' /build/settings.xml > /build/seed-settings.xml; \
    awk -v base="${MAVEN_MIRROR_URL%/}" '{ p = substr($2, 3); printf "url = \"%s/%s\"\noutput = \"/opt/graal/maven-repo/%s\"\n", base, p, p }' \
        /build/repo.sha256 > /tmp/repo.curl; \
    curl -fsSL --retry 5 --retry-all-errors --create-dirs --parallel --parallel-max 16 -K /tmp/repo.curl; \
    (cd /opt/graal/maven-repo && sha256sum -c --quiet --strict /build/repo.sha256); \
    chmod -R a+rX,go-w /opt/graal/maven-repo
# chmod : `curl --create-dirs` crée ses répertoires en 0750 (root) ; sans lui, l'uid 10001 ne lit
# pas le dépôt et `mvn` part chercher maven-clean-plugin sur le réseau (mesuré le 2026-09-28).
#
# DEUX `RUN`, pas un : en un seul, Kaniko (CI) mourait en OOM (8Gi, plafond du LimitRange) sur
# l'instantané « full filesystem » qui suit téléchargement ET compilation (PipelineRun
# runtime-jvm-builder-d6bv8, 2026-10-15, trois essais). Rejoué hors cluster avec Kaniko v1.23.2
# sous --memory=8g et --cache=true : un seul RUN -> OOMKilled ; deux RUN -> image poussée. Le chmod
# reste dans le RUN du téléchargement (le refaire après la compilation recopierait tout le dépôt
# dans une nouvelle couche) ; la compilation hors ligne n'ajoute aucun .jar/.pom (diff ci-dessous)
# et le second RUN vérifie que tout le dépôt reste lisible.
RUN set -eu; \
    for p in lowcode-flink beam; do \
        cd /build/seed/$p; \
        mvn -B -q -o -s /build/seed-settings.xml -Dmaven.repo.local=/opt/graal/maven-repo \
            clean package; \
    done; \
    rm -rf /build/seed/lowcode-flink/target /build/seed/beam/target; \
    cd /opt/graal/maven-repo; \
    find . -type f \( -name '*.lastUpdated' -o -name 'resolver-status.properties' \) -delete; \
    find . -type f \( -name '*.jar' -o -name '*.pom' \) -print0 | LC_ALL=C sort -z | xargs -0 sha256sum \
        | diff -u /build/repo.sha256 -; \
    test -z "$(find /opt/graal/maven-repo ! -perm -a+r -print -quit)"

# --- étape 2 : image finale ---
FROM maven:3.9.16-eclipse-temurin-17-noble@sha256:f1ab639371711ac150c8e344bff7d39d8161c17a531b5dd653d3fa03af554807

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

COPY --from=seed /opt/graal/maven-repo /opt/graal/maven-repo
COPY settings.xml /usr/share/maven/conf/settings.xml

# MAVEN_CONFIG : l'image maven le met à /root/.m2 pour son entrypoint (remplacé ici par tini) ;
# le script mvn le recopie dans sa ligne de commande : on le fait pointer sur le HOME du run.
# CVE-2026-114820 (CVSS 9.1, avis OpenJDK du 2026-10-24, JDK-8395690) : les clés de huit intermédiaires
# eMudhra sont compromises ; une JVM qui fait confiance aux racines emSign accepte un certificat forgé.
# trivy ne voit pas un JRE posé par archive : aucun rapport ne le signalait. Geste de
# https://openjdk.org/emudhra, même recette que backend/Dockerfile (#801) : retrait PAR MOTIF (alias ou
# sujet : les alias de Temurin sont tirés du sujet), puis garde — le build échoue si le magasin est
# illisible ou s'il y reste une entrée eMudhra/emSign/« AAA Certificate Services ».
# Jamais publiée ; socle maven:3.9.16-eclipse-temurin-17-noble (sha256:f1ab6393…) : JDK Temurin
# 17.0.20.1+1, 118 entrées dont 4 emSign → 114.
# À retirer quand le JRE embarquera JDK-8395690.
RUN ks=/opt/java/openjdk/lib/security/cacerts; \
    kt() { /opt/java/openjdk/bin/keytool -J-Duser.language=en -storepass changeit -keystore "$ks" "$@"; }; \
    kt -list >/dev/null \
    && kt -list -v \
       | awk '/^Alias name: /{a=substr($0,13)} /^Owner: /{if (tolower(a" "$0) ~ /emudhra|emsign|aaa certificate services/) print a}' \
       | while IFS= read -r a; do kt -delete -alias "$a" || exit 1; done \
    && ! kt -list -v | grep -iqE 'emudhra|emsign|AAA Certificate Services'

ENV HOME=/home/graal \
    MAVEN_CONFIG=/home/graal/.m2
WORKDIR /workspace
USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["mvn", "-v"]
