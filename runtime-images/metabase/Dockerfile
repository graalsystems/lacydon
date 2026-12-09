# SPDX-License-Identifier: Apache-2.0
# metabase — espace Metabase OSS (docs/design/orchestrateur-runs.md §4.2 ; catalogue
# §3.27). Socle : image officielle Metabase v0.63.18.2 (Alpine 3.24, Temurin JRE 25),
# NON modifiée dans son code. curl est dans le socle (8.22.0-r0, figé par le digest) : le
# build VÉRIFIE cette version (base apk) et exécute curl, et échoue si le socle change.
#
# LICENCE : Metabase OSS est sous AGPL-3.0. L'image est distribuée à part, sans
# modification du logiciel (seulement uid, tini, variables) : à signaler dans
# runtime-images/README.md, non bloquant. L'authentification SSO/JWT de Metabase est
# réservée aux éditions payantes (licence commerciale) : l'espace garde un compte local.
#
# Contrat (§4.2) : `java -jar metabase.jar` sur 127.0.0.1:3000 (MB_JETTY_HOST) derrière
# `guard` (8443) ; base applicative H2 éphémère et greffons dans /tmp/metabase :
# compatible readOnlyRootFilesystem.
#
# Écarts au socle : tini (PID 1) ; uid/gid 10001 (le socle tourne en root et ne change
# d'utilisateur que si MUID/MGID sont posés) ; commande java directe au lieu de
# /app/run_metabase.sh ; télémétrie et vérification de mise à jour coupées.
FROM eclipse-temurin:25.0.5.1_2-jre-alpine@sha256:69c2a26e9894016e274c880fa542956d005b3755f84db765145185e87405bd89 AS jre
FROM metabase/metabase:v0.63.18.2@sha256:ca6d63cbedfd0a66a3c0239ac79a9df5f7ef3f2455027ab97e3bb26cbf281999

LABEL org.opencontainers.image.title="graal-runtime/metabase" \
      org.opencontainers.image.licenses="AGPL-3.0-only"

USER root

# OpenShift (UID arbitraire, GID 0) : chemins inscriptibles en 10001:0, g=u (registre F9.5, 2026-10-10).
# CVE-2026-111497 (CRITICAL, décodeur brotli) : le socle porte brotli-libs 1.2.0 ; Alpine publie 1.2.1-r0
# (relevé le 2026-11-08). Même correctif que web/apps/console/docker/Dockerfile ; retirer quand le socle
# embarque >= 1.2.1-r0. L'exception de .trivyignore.yaml expire le 2026-11-21.
RUN apk add --no-cache tini=0.19.0-r3 \
    && ln -s /sbin/tini /usr/bin/tini \
    && test "$(awk '/^P:/ { p = substr($0, 3) } /^V:/ && p == "curl" { print substr($0, 3) }' /lib/apk/db/installed)" = "8.22.0-r0" \
    && curl --version >/dev/null \
    && addgroup -g 10001 graal \
    && adduser -D -u 10001 -G graal -h /home/graal -s /bin/bash graal \
    && chown -R 10001:0 /home/graal \
    && chmod -R g=u /home/graal \
    && apk upgrade --no-cache brotli-libs \
    && [ "$(apk version -t "$(apk info -e -v brotli-libs | sed 's/^brotli-libs-//')" 1.2.1-r0)" != "<" ]
# CVE-2026-114938 (CRITICAL, OpenJDK, compilateur JIT sur x86-64 AVX-512 VBMI) : JDK du 2026-11-17 au moins
# (11.0.33.1, 17.0.21.1, 21.0.13.1, 25.0.5.1). Garde : le build échoue si la JVM n'est pas à cette version.
# metabase/metabase:v0.63.18.2 livre Temurin 25.0.4 (musl) : remplacé, même chemin.
RUN rm -rf /opt/java/openjdk
COPY --from=jre /opt/java/openjdk /opt/java/openjdk
RUN /opt/java/openjdk/bin/java -version 2>&1 | grep -q 'version "25\.0\.5\.1' || { echo "JDK attendu 25.0.5.1" >&2; /opt/java/openjdk/bin/java -version >&2; exit 1; }

# CVE-2026-114820 (CVSS 9.1, avis OpenJDK du 2026-10-24, JDK-8395690) : les clés de huit intermédiaires
# eMudhra sont compromises ; une JVM qui fait confiance aux racines emSign accepte un certificat forgé.
# trivy ne voit pas un JRE posé par archive : aucun rapport ne le signalait. Geste de
# https://openjdk.org/emudhra, même recette que backend/Dockerfile (#801) : retrait PAR MOTIF (alias ou
# sujet : les alias de Temurin sont tirés du sujet), puis garde — le build échoue si le magasin est
# illisible ou s'il y reste une entrée eMudhra/emSign/« AAA Certificate Services ».
# Mesuré le 2026-11-11 dans l'image épinglée (sha256:d9805da1…) : Temurin 25.0.4+7 et DEUX magasins
# Java, celui du JRE (118 entrées dont 4 emSign → 114) et /etc/ssl/certs/java/cacerts d'Alpine (123
# dont 4 → 119), lu si un -Djavax.net.ssl.trustStore y renvoie : les deux. Le magasin système
# (/usr/share/ca-certificates, CVE-2026-114406) n'est pas touché ici.
# À retirer quand le JRE embarquera JDK-8395690.
RUN for ks in /opt/java/openjdk/lib/security/cacerts /etc/ssl/certs/java/cacerts; do \
      kt() { /opt/java/openjdk/bin/keytool -J-Duser.language=en -storepass changeit -keystore "$ks" "$@"; }; \
      kt -list >/dev/null \
      && kt -list -v \
         | awk '/^Alias name: /{a=substr($0,13)} /^Owner: /{if (tolower(a" "$0) ~ /emudhra|emsign|aaa certificate services/) print a}' \
         | while IFS= read -r a; do kt -delete -alias "$a" || exit 1; done \
      && ! kt -list -v | grep -iqE 'emudhra|emsign|AAA Certificate Services' \
      || { echo "magasin $ks : retrait eMudhra en échec" >&2; exit 1; }; \
    done

ENV HOME=/home/graal \
    MB_JETTY_HOST=127.0.0.1 \
    MB_JETTY_PORT=3000 \
    MB_DB_TYPE=h2 \
    MB_DB_FILE=/tmp/metabase/metabase.db \
    MB_PLUGINS_DIR=/tmp/metabase/plugins \
    MB_CHECK_FOR_UPDATES=false \
    MB_ANON_TRACKING_ENABLED=false
WORKDIR /home/graal
USER 10001:10001

EXPOSE 3000
ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["java", "-XX:+IgnoreUnrecognizedVMOptions", "-Dfile.encoding=UTF-8", "-Djava.io.tmpdir=/tmp", "-jar", "/app/metabase.jar"]
