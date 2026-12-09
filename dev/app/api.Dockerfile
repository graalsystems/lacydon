# graal-api pour la pile compose « tout-en-un » (profil `app` de dev/compose.yaml).
#
#   docker compose -f dev/compose.yaml --profile app build api
#
# Contexte : backend/. Seul Docker est requis sur le poste — ni JDK 25, ni Maven.
#
# ── Pourquoi un second Dockerfile ──────────────────────────────────────────────────────────────
# `backend/Dockerfile` est l'image de PRODUCTION et elle est MINCE par contrat de CI : elle copie
# `app/target/graal-api.jar`, déjà produit par `mvnw verify` dans le pipeline Tekton, et ne compile
# rien. Pour un poste qui n'a que Docker, il faut une étape qui compile : c'est ce fichier, et
# c'est sa SEULE différence. L'étage d'exécution reprend celui de `backend/Dockerfile` — même base
# épinglée au même digest, même uid 10001 — pour que la pile compose fasse tourner ce qui part en
# production, au compilateur près. Une montée de base se fait DANS LES DEUX fichiers.
# Écart ASSUMÉ depuis #550 (ADR 0103, 2026-11-04) : l'image de production lance `java -jar` avec un
# cache AOT entraîné au build (démarrage 16 → 13 s sur 2 CPU) ; celle-ci garde le JarLauncher, sans
# cache. Même code, mêmes dépendances, quelques secondes de plus au démarrage — rien qu'un poste voie.
#
# La construction est COMPLÈTE (`clean package`, sans `-pl`) : un `-pl app -am` produit un jar
# incomplet (backend/CLAUDE.md, « -pl … -am produit un jar INCOMPLET »). Les tests ne tournent pas
# ici : leur preuve est `./mvnw -T1C verify`, pas un build d'image.
#
# Bases épinglées par digest (relevés le 2026-11-03) :
#   eclipse-temurin:25-jdk  →  OpenJDK 25.0.5+8 LTS  (`crane digest eclipse-temurin:25-jdk`)
#   eclipse-temurin:25-jre  →  le digest de backend/Dockerfile, à garder identique

FROM eclipse-temurin:25-jdk@sha256:83f4a7fc27df94dcc7b8de04d14cbbba8da14406f921e966969c3b09000aa507 AS build
# Réseau d'entreprise qui intercepte TLS : son autorité arrive en SECRET de build (`build_ca`,
# GRAAL_BUILD_CA_FILE dans dev/.env), facultatif. Elle n'entre que dans cet étage de COMPILATION
# (magasins du système et du JDK) ; l'image finale part d'une autre base et ne la porte jamais.
# Absente (le cas courant), ce RUN ne fait rien.
# ⚠️ BuildKit ne met PAS le contenu d'un secret dans la clé de cache : sans cette empreinte, la couche
# construite SANS autorité (premier essai, en échec plus loin) resservait telle quelle une fois
# l'autorité donnée — Maven retombait sur « PKIX path building failed » (mesuré le 2026-11-04).
# L'empreinte n'est pas secrète ; dev/up.sh la calcule (sha256 du fichier).
ARG GRAAL_BUILD_CA_SHA=
RUN --mount=type=secret,id=build_ca,required=false \
    if [ -s /run/secrets/build_ca ]; then \
      cd /usr/local/share/ca-certificates \
      && csplit -s -z -f graal-build-ca- -b '%02d.crt' /run/secrets/build_ca '/-----BEGIN CERTIFICATE-----/' '{*}' \
      && for c in graal-build-ca-*.crt; do \
           if grep -q 'BEGIN CERTIFICATE' "$c"; then \
             keytool -importcert -noprompt -cacerts -storepass changeit -alias "${c%.crt}" -file "$c" >/dev/null; \
           else rm -f "$c"; fi; \
         done \
      && update-ca-certificates >/dev/null; \
    fi
WORKDIR /src
COPY . .
# `-Dgraal.git.native=false` : l'image n'a pas de binaire git et le contexte n'a pas de .git
# (git-commit-id tolère l'absence, `failOnNoGitDirectory=false`, mais pas un `git` introuvable).
# Le cache ~/.m2 survit d'un build à l'autre : seul le premier télécharge les dépendances.
RUN --mount=type=cache,target=/root/.m2 \
    ./mvnw -T1C -q -DskipTests -Dgraal.git.native=false clean package \
 && java -Djarmode=tools -jar app/target/graal-api.jar extract --layers --launcher --destination /extract

FROM eclipse-temurin:25.0.5.1_2-jre@sha256:9d77fb5aea608a432ba5d27f56955e785b8f7f2f646672f702d1c662d4de556c

RUN groupadd --gid 10001 graal \
 && useradd --uid 10001 --gid 10001 --no-create-home --shell /usr/sbin/nologin graal

WORKDIR /app

COPY --from=build --chown=10001:10001 /extract/dependencies/ ./
COPY --from=build --chown=10001:10001 /extract/spring-boot-loader/ ./
COPY --from=build --chown=10001:10001 /extract/snapshot-dependencies/ ./
COPY --from=build --chown=10001:10001 /extract/application/ ./

USER 10001:10001

ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75"
ENV GRAAL_MANAGEMENT_PORT=8081

EXPOSE 8080 8081

ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
