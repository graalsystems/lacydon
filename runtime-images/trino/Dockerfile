# SPDX-License-Identifier: Apache-2.0
# trino — le Trino de la PLATEFORME (ADR 0020), dérivé de la copie octet pour octet de
# trinodb/trino:483, avec netty 4.2.18.Final à la place des
# 4.2.16.Final embarqués par 15 greffons (dont iceberg) : CVE-2026-75595 (netty-handler, corrigé
# en 4.2.17), dont l'exception de .trivyignore.yaml expirait le 2026-10-17 sans Trino 484 publié.
#
# Ce n'est pas une image de workload : les conventions de runtime-images/README.md qui visent les
# pods de graal-run ne s'appliquent pas toutes (voir la section « trino » du README). On garde
# l'identité, l'entrypoint et la disposition de l'image amont : seuls les jars netty changent.
#
# Remplacement : chaque jar `<préfixe>_<artefact>-4.2.16.Final[-<classificateur>].jar` de
# /usr/lib/trino (préfixe `io.netty`, ou TRONQUÉ par l'amont sur les noms longs : `i...y`, `io...y` —
# l'epoll linux-x86_64, celui de nos nœuds, est de ceux-là ; le préfixe est conservé) est remplacé par l'artefact 4.2.18.Final du MÊME nom et du MÊME classificateur,
# téléchargé de Maven Central et vérifié contre netty.sha256 AVANT tout usage. Le build ÉCHOUE si un
# jar 4.2.16 n'a pas d'entrée dans la liste, si une empreinte diffère, ou s'il reste un 4.2.16.
#
# BASE : l'image amont, épinglée par le digest de son manifeste linux/amd64 (celui de la copie que la CI
# de l'exploitant fait dans son registre). Par l'index multi-architecture :
#   --build-arg BASE=trinodb/trino@sha256:db58cc93e593a2706553745f276bb119c9810e69918be56ecde088ba7ccb0534
# (l'index amont, qui résout en amd64 vers ce même manifeste).
ARG BASE=trinodb/trino:483@sha256:fca43d1fdfdcd45f36b791f7117a47f8ce69c58232e5398bfdb8539cd28e778b
FROM eclipse-temurin:25.0.5.1_2-jdk@sha256:eb239215d8ac266fa3bee3a79b24274dcfb53ce7e762d24d2147685435b1aaec AS jdk
FROM ${BASE}

USER 1000:1000
COPY --chown=1000:1000 netty.sha256 /tmp/netty.sha256
RUN set -eu; \
    cd /tmp; mkdir netty; \
    grep -v '^#' netty.sha256 | while read -r sha art cls; do \
      f="${art}-4.2.18.Final$( [ "$cls" = - ] || printf -- '-%s' "$cls").jar"; \
      curl -fsSL --retry 3 -o "netty/$f" "https://repo1.maven.org/maven2/io/netty/${art}/4.2.18.Final/${f}"; \
      echo "${sha}  netty/${f}" | sha256sum -c --quiet -; \
    done; \
    n=0; \
    for old in $(find /usr/lib/trino -name '*_netty-*-4.2.16.Final*.jar'); do \
      b="$(basename "$old")"; prefixe="${b%%_netty-*}_"; reste="${b#"$prefixe"}"; \
      neuf="$(printf '%s' "$reste" | sed 's/-4\.2\.16\.Final/-4.2.18.Final/')"; \
      [ -f "netty/$neuf" ] || { echo "aucun remplaçant vérifié pour $b" >&2; exit 1; }; \
      cp "netty/$neuf" "$(dirname "$old")/${prefixe}${neuf}"; rm "$old"; n=$((n + 1)); \
    done; \
    echo "jars netty remplacés : $n"; \
    [ "$n" -gt 0 ]; \
    restes="$(find /usr/lib/trino -name '*netty*4.2.16*' | wc -l)"; \
    [ "$restes" -eq 0 ] || { echo "netty 4.2.16 restant(s) : $restes" >&2; exit 1; }; \
    rm -rf /tmp/netty /tmp/netty.sha256

# CVE-2026-114820 (CVSS 9.1, avis OpenJDK du 2026-10-24, JDK-8395690) : les clés de huit intermédiaires
# eMudhra sont compromises ; une JVM qui fait confiance aux racines emSign accepte un certificat forgé.
# trivy ne voit pas un JRE posé par archive : aucun rapport ne le signalait. Geste de
# https://openjdk.org/emudhra, même recette que backend/Dockerfile (#801) : retrait PAR MOTIF (alias ou
# sujet : les alias de Temurin sont tirés du sujet), puis garde — le build échoue si le magasin est
# illisible ou s'il y reste une entrée eMudhra/emSign/« AAA Certificate Services ».
# Mesuré le 2026-11-11 dans l'image épinglée (sha256:a9e76033…) : JDK Temurin 25.0.3+9 de l'amont
# ($JAVA_HOME = /usr/lib/jvm/jdk-25.0.3+9, 144 entrées dont 4 emSign → 140) et le magasin Java du
# système UBI (/etc/pki/ca-trust/extracted/java/cacerts, 146 dont 4 → 142), lu si un
# -Djavax.net.ssl.trustStore y renvoie : les deux. root le temps du RUN, puis l'identité de l'amont.
# À retirer quand le JRE embarquera JDK-8395690.
USER root
# CVE-2026-114938 (CRITICAL, OpenJDK, compilateur JIT sur x86-64 AVX-512 VBMI) : JDK du 2026-11-17 au moins
# (11.0.33.1, 17.0.21.1, 21.0.13.1, 25.0.5.1). Garde : le build échoue si la JVM n'est pas à cette version.
# trino 483 livre Temurin 25.0.3+9 : remplacé par 25.0.5.1+2 (nouveau JAVA_HOME, l'ancien supprimé).
COPY --from=jdk /opt/java/openjdk /usr/lib/jvm/jdk-25.0.5.1+2
RUN rm -rf /usr/lib/jvm/jdk-25.0.3+9
ENV JAVA_HOME=/usr/lib/jvm/jdk-25.0.5.1+2 \
    PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/usr/lib/jvm/jdk-25.0.5.1+2/bin
RUN /usr/lib/jvm/jdk-25.0.5.1+2/bin/java -version 2>&1 | grep -q 'version "25\.0\.5\.1' || { echo "JDK attendu 25.0.5.1" >&2; /usr/lib/jvm/jdk-25.0.5.1+2/bin/java -version >&2; exit 1; }

RUN for ks in "$JAVA_HOME/lib/security/cacerts" /etc/pki/ca-trust/extracted/java/cacerts; do \
      kt() { "$JAVA_HOME/bin/keytool" -J-Duser.language=en -storepass changeit -keystore "$ks" "$@"; }; \
      kt -list >/dev/null \
      && kt -list -v \
         | awk '/^Alias name: /{a=substr($0,13)} /^Owner: /{if (tolower(a" "$0) ~ /emudhra|emsign|aaa certificate services/) print a}' \
         | while IFS= read -r a; do kt -delete -alias "$a" || exit 1; done \
      && ! kt -list -v | grep -iqE 'emudhra|emsign|AAA Certificate Services' \
      || { echo "magasin $ks : retrait eMudhra en échec" >&2; exit 1; }; \
    done

USER 1000:1000
