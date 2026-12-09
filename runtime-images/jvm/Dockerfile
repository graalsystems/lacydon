# SPDX-License-Identifier: Apache-2.0
# jvm — JRE 21 générique (docs/design/orchestrateur-runs.md §3.23 à §3.25, catalogue §3.27) :
#   - spring-batch            : java -XX:MaxRAMPercentage=70 -jar /workspace/files/<jar> ...
#   - spring-cloud-data-flow  : tâche = comme spring-batch ; flux = un Deployment par application,
#                               sans serveur SCDF (D-O6)
#   - akka-data-pipeline      : via Apache Pekko (Apache-2.0 ; Akka est sous BSL, écarté),
#                               java -cp /workspace/files/<jar> "$GRAAL_MAIN_CLASS"
# L'image ne porte AUCUNE bibliothèque applicative : Spring, Pekko, etc. viennent dans le jar
# « fat » de l'utilisateur, déposé par l'init `fetch` dans /workspace/files.
#
# Contrat pod (§2.6, §6.4) : command = /usr/bin/tini -g -- /bin/sh /opt/graal/run/entrypoint.sh <rôle> ;
# tini en PID 1 (relais de SIGTERM au groupe, code de sortie de l'enfant), curl pour l'init unseal
# et le script s3-credentials. uid/gid 10001 numériques (runAsNonRoot vérifiable par le kubelet).
# Rien n'écrit hors de HOME, /tmp et /workspace : compatible readOnlyRootFilesystem (la JVM met
# hsperfdata dans /tmp).
FROM eclipse-temurin:21.0.13.1_2-jre-noble@sha256:d8c4be3c3bfbb003cf84ce7ad32dd73533cee8f21bd8a0a1f9a38eaddcdfd443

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
# CVE-2026-114938 (CRITICAL, OpenJDK, compilateur JIT sur x86-64 AVX-512 VBMI) : JDK du 2026-11-17 au moins
# (11.0.33.1, 17.0.21.1, 21.0.13.1, 25.0.5.1). Garde : le build échoue si la JVM n'est pas à cette version.
RUN /opt/java/openjdk/bin/java -version 2>&1 | grep -q 'version "21\.0\.13\.1' || { echo "JDK attendu 21.0.13.1" >&2; /opt/java/openjdk/bin/java -version >&2; exit 1; }

# CVE-2026-114820 (CVSS 9.1, avis OpenJDK du 2026-10-24, JDK-8395690) : les clés de huit intermédiaires
# eMudhra sont compromises ; une JVM qui fait confiance aux racines emSign accepte un certificat forgé.
# trivy ne voit pas un JRE posé par archive : aucun rapport ne le signalait. Geste de
# https://openjdk.org/emudhra, même recette que backend/Dockerfile (#801) : retrait PAR MOTIF (alias ou
# sujet : les alias de Temurin sont tirés du sujet), puis garde — le build échoue si le magasin est
# illisible ou s'il y reste une entrée eMudhra/emSign/« AAA Certificate Services ».
# Mesuré le 2026-11-11 dans l'image épinglée (sha256:60da6a63…) : Temurin 21.0.12.1+1, 118 entrées dont 4
# emSign → 114.
# À retirer quand le JRE embarquera JDK-8395690.
RUN ks=/opt/java/openjdk/lib/security/cacerts; \
    kt() { /opt/java/openjdk/bin/keytool -J-Duser.language=en -storepass changeit -keystore "$ks" "$@"; }; \
    kt -list >/dev/null \
    && kt -list -v \
       | awk '/^Alias name: /{a=substr($0,13)} /^Owner: /{if (tolower(a" "$0) ~ /emudhra|emsign|aaa certificate services/) print a}' \
       | while IFS= read -r a; do kt -delete -alias "$a" || exit 1; done \
    && ! kt -list -v | grep -iqE 'emudhra|emsign|AAA Certificate Services'

ENV HOME=/home/graal
WORKDIR /home/graal
USER 10001:10001

# L'ENTRYPOINT du socle (/__cacert_entrypoint.sh) importe des CA dans le keystore du JRE, ce qui
# exige root : remplacé par tini. En pod, `command` le remplace de toute façon (§6.4).
ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["java", "-version"]
