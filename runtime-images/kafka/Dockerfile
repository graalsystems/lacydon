# SPDX-License-Identifier: Apache-2.0
# kafka — stream Kafka 4 en KRaft combiné (broker + contrôleur), un nœud par pod
# (docs/design/orchestrateur-runs.md §4.4 ; catalogue §3.27).
# Socle : image officielle Apache Kafka 4.3.1 (Alpine 3.23, Temurin JRE 21), Apache-2.0.
#
# Écarts au socle :
# - tini (PID 1) et curl (init unseal, §6.4) ajoutés, versions apk épinglées ;
# - uid/gid 10001 (au lieu de appuser/1000) ;
# - /opt/kafka/config devient un lien vers /tmp/kafka/config : les scripts amont
#   (/etc/kafka/docker/run) y écrivent la configuration finale au démarrage, ce qui
#   rend l'image compatible readOnlyRootFilesystem (seul /tmp doit être inscriptible).
#   Les fichiers d'origine restent dans /opt/kafka/config.dist et sont recopiés par
#   graal-kafka-start ; LOG_DIR pointe aussi dans /tmp.
FROM eclipse-temurin:21.0.13.1_2-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70 AS jre
FROM apache/kafka:4.3.1@sha256:77e3df9054047a88b520d0cc46e16696d3b22022e1d580aeccd2632df6532837

USER root

# OpenShift (UID arbitraire, GID 0) : chemins inscriptibles en 10001:0, g=u (registre F9.5, 2026-10-10).
# CVE-2026-111497 (CRITICAL, décodeur brotli) : le socle porte brotli-libs 1.2.0 ; Alpine publie 1.2.1-r0
# (relevé le 2026-11-08). Même correctif que web/apps/console/docker/Dockerfile ; retirer quand le socle
# embarque >= 1.2.1-r0. L'exception de .trivyignore.yaml expire le 2026-11-21.
RUN apk add --no-cache \
        tini=0.19.0-r3 \
        curl=8.23.0-r0 \
    && ln -s /sbin/tini /usr/bin/tini \
    && addgroup -g 10001 graal \
    && adduser -D -u 10001 -G graal -h /home/graal -s /bin/bash graal \
    && mv /opt/kafka/config /opt/kafka/config.dist \
    && ln -s /tmp/kafka/config /opt/kafka/config \
    && mkdir -p /var/lib/kafka/data \
    && chown -R 10001:0 /var/lib/kafka /home/graal \
    && chmod -R g=u /var/lib/kafka /home/graal \
    && apk upgrade --no-cache brotli-libs \
    && [ "$(apk version -t "$(apk info -e -v brotli-libs | sed 's/^brotli-libs-//')" 1.2.1-r0)" != "<" ]

COPY --chmod=0755 graal-kafka-start.sh /usr/local/bin/graal-kafka-start
# CVE-2026-114938 (CRITICAL, OpenJDK, compilateur JIT sur x86-64 AVX-512 VBMI) : JDK du 2026-11-17 au moins
# (11.0.33.1, 17.0.21.1, 21.0.13.1, 25.0.5.1). Garde : le build échoue si la JVM n'est pas à cette version.
# apache/kafka:4.3.1 livre Temurin 21.0.11 (musl) : remplacé par le JRE Temurin musl corrigé.
RUN rm -rf /opt/java/openjdk
COPY --from=jre /opt/java/openjdk /opt/java/openjdk
RUN /opt/java/openjdk/bin/java -version 2>&1 | grep -q 'version "21\.0\.13\.1' || { echo "JDK attendu 21.0.13.1" >&2; /opt/java/openjdk/bin/java -version >&2; exit 1; }

# LOG_DIR : journaux GC et fichiers de kafka-run-class.sh (défaut amont /opt/kafka/logs).
# CVE-2026-114820 (CVSS 9.1, avis OpenJDK du 2026-10-24, JDK-8395690) : les clés de huit intermédiaires
# eMudhra sont compromises ; une JVM qui fait confiance aux racines emSign accepte un certificat forgé.
# trivy ne voit pas un JRE posé par archive : aucun rapport ne le signalait. Geste de
# https://openjdk.org/emudhra, même recette que backend/Dockerfile (#801) : retrait PAR MOTIF (alias ou
# sujet : les alias de Temurin sont tirés du sujet), puis garde — le build échoue si le magasin est
# illisible ou s'il y reste une entrée eMudhra/emSign/« AAA Certificate Services ».
# Mesuré le 2026-11-11 dans l'image épinglée (sha256:82ebea95…) : Temurin 21.0.11+10 du socle
# apache/kafka, 144 entrées dont 4 emSign → 140.
# À retirer quand le JRE embarquera JDK-8395690.
RUN ks=/opt/java/openjdk/lib/security/cacerts; \
    kt() { /opt/java/openjdk/bin/keytool -J-Duser.language=en -storepass changeit -keystore "$ks" "$@"; }; \
    kt -list >/dev/null \
    && kt -list -v \
       | awk '/^Alias name: /{a=substr($0,13)} /^Owner: /{if (tolower(a" "$0) ~ /emudhra|emsign|aaa certificate services/) print a}' \
       | while IFS= read -r a; do kt -delete -alias "$a" || exit 1; done \
    && ! kt -list -v | grep -iqE 'emudhra|emsign|AAA Certificate Services'

ENV HOME=/home/graal \
    LOG_DIR=/tmp/kafka/logs
WORKDIR /home/graal
USER 10001:10001

EXPOSE 9092 9093
ENTRYPOINT ["/usr/bin/tini", "-g", "--", "/__cacert_entrypoint.sh"]
CMD ["/usr/local/bin/graal-kafka-start"]
