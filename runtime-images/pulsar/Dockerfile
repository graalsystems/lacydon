# SPDX-License-Identifier: Apache-2.0
# pulsar — stream Pulsar (standalone, StatefulSet d'une réplique, §4.4) et unité
# `pulsar` fonction (`pulsar-admin functions localrun`, §3.26) ; catalogue §3.27.
# Socle : image officielle Apache Pulsar 4.0.14 (branche LTS 4.0 ; Alpine 3.24, JRE 21),
# Apache-2.0. curl est déjà dans le socle (8.22.0-r0, figé par le digest).
#
# Écarts au socle :
# - tini (PID 1) ajouté, version apk épinglée ;
# - uid/gid 10001 (au lieu de pulsar/10000 + groupe root) : les répertoires inscriptibles
#   du socle (data, conf, download, packages-storage) sont repris à 10001 ;
# - journaux et fichier PID dans /tmp/pulsar/logs (PULSAR_LOG_DIR), journaux GC dans /tmp ;
#   /pulsar/logs devient un lien vers /tmp/pulsar/logs, parce que bin/function-localrunner
#   (utilisé par `functions localrun`) ignore PULSAR_LOG_DIR et écrit dans logs/ relatif ;
#   données du standalone sous $PULSAR_DATA_DIR (défaut /pulsar/data, où se monte le
#   volume persistant du StatefulSet) : avec ces deux montages, la racine peut être en
#   lecture seule (readOnlyRootFilesystem).
FROM eclipse-temurin:21.0.13.1_2-jdk-alpine@sha256:c07bb82e004a166b5d3d63b84ad70e2e822f228505e2e0c0b8dfdc2890d22f13 AS jdk
FROM apachepulsar/pulsar:4.0.14@sha256:d404b4db9b809cd4e8b65fc2120a97dbc024c222fc2d53041d900c7d5a5f1f2d

LABEL org.opencontainers.image.title="graal-runtime/pulsar" \
      org.opencontainers.image.licenses="Apache-2.0"

USER root

# OpenShift (UID arbitraire, GID 0) : chemins inscriptibles en 10001:0, g=u (registre F9.5, 2026-10-10).
# CVE-2026-111497 (CRITICAL, décodeur brotli) : le socle porte brotli-libs 1.2.0-r1 ; Alpine 3.24 publie 1.2.1-r0
# (relevé le 2026-11-08). Montée par apk upgrade, version VÉRIFIÉE (>= 1.2.1-r0) : l'image ne dépend plus de
# l'exception brotli de .trivyignore.yaml (échéance 2026-11-21).
RUN apk add --no-cache tini=0.19.0-r3 \
    && apk upgrade --no-cache brotli-libs \
    && [ "$(apk version -t "$(apk info -e -v brotli-libs | sed 's/^brotli-libs-//')" 1.2.1-r0)" != "<" ] \
    && ln -s /sbin/tini /usr/bin/tini \
    && addgroup -g 10001 graal \
    && adduser -D -u 10001 -G graal -h /home/graal -s /bin/bash graal \
    && rm -rf /pulsar/logs \
    && ln -s /tmp/pulsar/logs /pulsar/logs \
    && chown -R 10001:0 /pulsar/data /pulsar/conf /pulsar/download \
        /pulsar/packages-storage /home/graal \
    && chmod -R g=u /pulsar/data /pulsar/conf /pulsar/download \
        /pulsar/packages-storage /home/graal

# certifi 2026.7.22 du Python système (installé par pip, dépendance de pulsar-client) : GHSA-6q48-6c7w-9gw2,
# CRITICAL, corrigé en 2026.10.18 (scan du 2026-11-07). Remplacé par 2026.10.23, roue vérifiée par son
# sha256 (PyPI), sans dépendance, puis `pip check`. Retirer quand le socle embarque >= 2026.10.18.
ARG PIP_INDEX_URL=https://pypi.org/simple/
ARG PIP_DEFAULT_TIMEOUT=15
RUN printf '%s\n' 'certifi==2026.10.23 --hash=sha256:a9895e6e2758b371e0545e321a3a8fd1fcfd9829ada8824a936dfb16aaaf36cd --hash=sha256:e9b54de76e530bb6cf0ccd036787103acb58fd42ba930ea8bf948ddbaa2f61d1' > /tmp/certifi.lock \
    && python3 -m pip install --no-cache-dir --break-system-packages --root-user-action=ignore \
        --no-deps --require-hashes --only-binary=:all: -r /tmp/certifi.lock \
    && rm /tmp/certifi.lock \
    && python3 -m pip check \
    && test "$(python3 -c 'import certifi; print(certifi.__version__)')" = "2026.10.23"

COPY --chmod=0755 graal-pulsar-start.sh /usr/local/bin/graal-pulsar-start
# CVE-2026-114938 (CRITICAL, OpenJDK, compilateur JIT sur x86-64 AVX-512 VBMI) : JDK du 2026-11-17 au moins
# (11.0.33.1, 17.0.21.1, 21.0.13.1, 25.0.5.1). Garde : le build échoue si la JVM n'est pas à cette version.
# apachepulsar/pulsar:4.0.14 livre Corretto 21.0.12.1 dans /opt/jvm : remplacé par Temurin (musl), même chemin.
RUN rm -rf /opt/jvm
COPY --from=jdk /opt/java/openjdk /opt/jvm
RUN /opt/jvm/bin/java -version 2>&1 | grep -q 'version "21\.0\.13\.1' || { echo "JDK attendu 21.0.13.1" >&2; /opt/jvm/bin/java -version >&2; exit 1; }

# CVE-2026-114820 (CVSS 9.1, avis OpenJDK du 2026-10-24, JDK-8395690) : les clés de huit intermédiaires
# eMudhra sont compromises ; une JVM qui fait confiance aux racines emSign accepte un certificat forgé.
# trivy ne voit pas un JRE posé par archive : aucun rapport ne le signalait. Geste de
# https://openjdk.org/emudhra, même recette que backend/Dockerfile (#801) : retrait PAR MOTIF (alias ou
# sujet : les alias de Temurin sont tirés du sujet), puis garde — le build échoue si le magasin est
# illisible ou s'il y reste une entrée eMudhra/emSign/« AAA Certificate Services ».
# Mesuré le 2026-11-11 dans l'image épinglée (sha256:a9710a2d…) : Amazon Corretto 21.0.12.12.1 du socle
# (/opt/jvm), 160 entrées dont 7 emSign et « AAA Certificate Services » (comodoaaaca) → 152.
# À retirer quand le JRE embarquera JDK-8395690.
RUN ks=/opt/jvm/lib/security/cacerts; \
    kt() { /opt/jvm/bin/keytool -J-Duser.language=en -storepass changeit -keystore "$ks" "$@"; }; \
    kt -list >/dev/null \
    && kt -list -v \
       | awk '/^Alias name: /{a=substr($0,13)} /^Owner: /{if (tolower(a" "$0) ~ /emudhra|emsign|aaa certificate services/) print a}' \
       | while IFS= read -r a; do kt -delete -alias "$a" || exit 1; done \
    && ! kt -list -v | grep -iqE 'emudhra|emsign|AAA Certificate Services'

ENV HOME=/home/graal \
    PULSAR_LOG_DIR=/tmp/pulsar/logs \
    PULSAR_PID_DIR=/tmp/pulsar/logs \
    PULSAR_GC_LOG_DIR=/tmp \
    PULSAR_DATA_DIR=/pulsar/data
WORKDIR /pulsar
USER 10001:10001

EXPOSE 6650 8080
ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["/usr/local/bin/graal-pulsar-start"]
