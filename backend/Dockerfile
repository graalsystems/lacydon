# SPDX-License-Identifier: Apache-2.0
# graal-api — image de l'API.
#
# Cible : <registre de la plateforme>/graal/graal-api:<tag>
# Rien n'est poussé depuis ce dépôt : c'est la CI (Tekton + Kaniko) qui construit et pousse.
#
# ── Forme mince, et pourquoi ──────────────────────────────────────────────────────────────────
# Quand Kaniko démarre, `backend/` porte DÉJÀ les `*/target/*.jar` produits par `mvnw verify`
# (contrat du pipeline CI). On copie donc le jar, on ne rejoue pas `mvn package` : un multi-étages
# qui recompile doublerait le temps de build pour un résultat identique. Le corollaire, à ne pas
# oublier : un `.dockerignore` ne doit PAS exclure `*/target/`.
#
# Une étape d'extraction subsiste quand même — elle ne compile rien, elle éclate le jar Boot en
# couches (dépendances / snapshots / application). Les 577 dépendances ne bougent presque jamais,
# le code applicatif à chaque commit : sans ce découpage, chaque build repousserait ~290 Mo.
#
# ── Démarrage rapide : cache AOT du JDK 25 (ADR 0103, 2026-11-03) ─────────────────────────────
# L'image porte un cache AOT (JEP 483/514/515, « Leyden ») : les ~30 000 classes que charge
# graal-api, déjà lues, vérifiées et liées, et les profils des méthodes chaudes. Il est produit PAR
# UN DÉMARRAGE D'ENTRAÎNEMENT dans l'étage final (voir plus bas) et lu par l'ENTRYPOINT.
# Mesuré le 2026-11-03 sur la même base, JDK 25.0.5, 2 CPU (la limite du chart) : prêt en 16,1 s
# sans cache, 12,9 s avec ; 13,0 s → 8,2 s sur 4 CPU. Le saut de Liquibase sans changeset
# (GraalMigrations, même chantier) retire encore 3 à 5 s.
#
# Deux conséquences de forme, voulues :
#   1. le jar est extrait SANS `--launcher` : `graal-api.jar` + `lib/*.jar`, lancé par `java -jar`.
#      Le cache n'archive que les classes des chargeurs du JDK lues depuis des JARS : celles que
#      charge le `JarLauncher` de Boot depuis BOOT-INF/ n'y entreraient pas (Spring Boot, « Efficient
#      deployments ») ;
#   2. l'entraînement tourne dans l'étage FINAL, sur les fichiers exacts de l'image : la JVM vérifie
#      le chemin, la taille et l'HORODATAGE de chaque jar du classpath. Un jar copié ailleurs, ou
#      touché après coup, invalide le cache (mesuré : « timestamp has changed » puis « shared class
#      paths mismatch »).
#
# Si le cache ne correspond pas (JVM différente, jar modifié, option de module incompatible), la JVM
# le DIT au journal (`[error][aot] … Unable to map shared spaces`) et démarre sans lui, à l'ancienne
# vitesse : jamais d'échec de démarrage à cause du cache. C'est la ligne à chercher dans le journal
# du pod si le démarrage redevient lent.
#
# ── Base épinglée par digest ──────────────────────────────────────────────────────────────────
# Le tag `25-jre` bouge à chaque patch. Le digest ci-dessous fige exactement ce qui a été vérifié :
#   eclipse-temurin:25-jre  →  OpenJDK 25.0.4+7 LTS, linux/amd64  (relevé le 2026-09-25)
#   eclipse-temurin:25-jre  →  OpenJDK 25.0.5+8 LTS (index sha256:ecdc0adb…, image du 2026-10-29),
#     relevé le 2026-10-30 : /usr/bin/pebble construit avec go1.27.3 (≥ 1.27.2, correctif de
#     GO-2026-6604 / CVE-2026-56857 sur la branche 1.27) — l'exception de .trivyignore.yaml est retirée.
# Pour le remonter : `crane digest eclipse-temurin:25-jre` (DOCKER_CONFIG vers un `{}` : anonyme),
# et la version Go de pebble par `crane export … | tar -x usr/bin/pebble` puis `strings | grep go1.`.

FROM eclipse-temurin:25.0.5.1_2-jre@sha256:9d77fb5aea608a432ba5d27f56955e785b8f7f2f646672f702d1c662d4de556c AS layers
WORKDIR /src
COPY app/target/graal-api.jar graal-api.jar
# Sans `--launcher` : chaque couche porte `graal-api.jar` (le code, et le Class-Path vers lib/) ou
# `lib/*.jar` (voir l'en-tête : le cache AOT exige des jars sur le classpath du JDK).
RUN java -Djarmode=tools -jar graal-api.jar extract --layers --destination /extract

FROM eclipse-temurin:25.0.5.1_2-jre@sha256:9d77fb5aea608a432ba5d27f56955e785b8f7f2f646672f702d1c662d4de556c

# PSA restricted : uid/gid numériques (runAsNonRoot refuse un nom d'utilisateur), pas de home
# inutile, pas de shell de connexion.
RUN groupadd --gid 10001 graal \
 && useradd --uid 10001 --gid 10001 --no-create-home --shell /usr/sbin/nologin graal

# CVE-2026-114820 (CVSS 9.1, avis OpenJDK du 2026-10-24, JDK-8395690) : les clés privées de huit
# autorités intermédiaires eMudhra sont compromises ; toute JVM qui fait confiance à leurs racines
# accepte un certificat forgé (interception TLS de Keycloak, S3, SMTP, des connexions des clients).
# Temurin 25.0.5+8 est dans la plage touchée et n'a pas de version corrigée en GA au 2026-11-11.
# Geste de https://openjdk.org/emudhra : retirer ces racines du magasin du JDK. Les alias de Temurin
# ne sont pas ceux de l'avis (« emsignrootcag1 [jdk] ») mais tirés du sujet
# (« cn_emsign_root_ca__g1,o_emudhra_technologies_limited,… ») : on retire par MOTIF, et le build
# échoue s'il en reste une. À retirer quand la base passera à une version qui porte JDK-8395690.
RUN keytool -list -cacerts -storepass changeit 2>/dev/null \
      | awk -F', ' '/trustedCertEntry/ {print $1}' \
      | grep -iE 'emsign|emudhra|comodoaaa|aaa_?certificate_?services' \
      | while IFS= read -r alias; do keytool -delete -cacerts -storepass changeit -alias "$alias"; done \
 && ! keytool -list -v -cacerts -storepass changeit 2>/dev/null | grep -iqE 'emudhra|emsign|AAA Certificate Services'

WORKDIR /app

# Couches du plus stable au plus volatil : une seule est réécrite à chaque commit (plus le cache
# AOT, qui suit forcément le code). `spring-boot-loader` est vide sans `--launcher` : plus de
# JarLauncher, la JVM lance le `Main-Class` de graal-api.jar elle-même.
COPY --from=layers --chown=10001:10001 /extract/dependencies/ ./
COPY --from=layers --chown=10001:10001 /extract/snapshot-dependencies/ ./
COPY --from=layers --chown=10001:10001 /extract/application/ ./

# ── L'entraînement du cache AOT ───────────────────────────────────────────────────────────────
# Un démarrage de graal-api arrêté juste après la création des beans (`spring.context.exit=onRefresh` :
# aucun Lifecycle démarré, donc ni serveur Netty, ni ordonnanceur, ni consommateur), et la JVM écrit
# le cache à sa sortie (-XX:AOTCacheOutput). ~30 s, aucun réseau. Tas fixé à 512 Mio (384 suffisent,
# mesuré le 2026-11-03) : sans -Xmx, la JVM prendrait 25 % de la limite du pod Kaniko, inconnue ici.
# Un tas différent de celui du pod ne gêne pas le cache (mesuré : entraîné à 3,8 Gio, servi à 1,4) :
#   - SANS BASE : `GRAAL_LIQUIBASE_ENABLED=false`, et l'URL R2DBC n'est jamais ouverte avant le
#     démarrage des Lifecycle. Les classes de Liquibase ne sont donc pas dans le cache — c'est sans
#     importance quand GraalMigrations saute Liquibase (base déjà à jour), le cas courant ;
#   - SANS SECRET : le sel ci-dessous est une valeur d'entraînement exigée par le contrôle de
#     démarrage du coffre (TenantSecretStore), jamais une clé ; aucune donnée n'est scellée ;
#   - les drapeaux restent ceux par défaut. Le cache ne FIGE RIEN : une classe absente du cache se
#     charge à l'ancienne, un drapeau changé par le chart vaut toujours (c'est la différence avec
#     l'AOT de Spring et avec GraalVM natif — ADR 0103).
# Le fichier appartient à root, en lecture pour tous : le pod (uid 10001, rootfs en lecture seule)
# ne fait que le projeter en mémoire.
#   - SANS TRAÇAGE : BuildKit en pilote docker-container (celui de GitHub Actions) injecte dans chaque RUN
#     OTEL_TRACES_EXPORTER=otlp et OTEL_EXPORTER_OTLP_TRACES_ENDPOINT=unix:///dev/otel-grpc.sock (son propre
#     traçage) ; Spring les lit et refuse l'adresse unix:// au démarrage (2026-12-09). `env -u` les retire
#     pour ce seul java ; kaniko n'en pose aucune.
# En échec, la fin du journal SANS les milliers d'avertissements « [aot] Skipping » qui masquaient la cause.
RUN env -u OTEL_TRACES_EXPORTER -u OTEL_EXPORTER_OTLP_TRACES_ENDPOINT -u OTEL_EXPORTER_OTLP_TRACES_PROTOCOL \
    GRAAL_LIQUIBASE_ENABLED=false \
    GRAAL_SECRETS_SALT_KEY=entrainement-du-cache-aot-pas-un-secret \
    java -Xmx512m -XX:AOTCacheOutput=/app/graal-api.aot -Dspring.context.exit=onRefresh -jar /app/graal-api.jar \
      > /tmp/aot-training.log 2>&1 \
 || { grep -v '\[aot\] Skipping' /tmp/aot-training.log | tail -n 80; exit 1; } \
 && test -s /app/graal-api.aot \
 && rm -f /tmp/aot-training.log

USER 10001:10001

# ── Rootfs en lecture seule, et qui décide des drapeaux JVM ───────────────────────────────────
# L'image tourne en rootfs figé : le chart pose `readOnlyRootFilesystem: true` et monte un
# emptyDir sur /tmp (deploy/graal/templates/api-deployment.yaml). Vérifié ici même par
# `docker run --read-only --tmpfs /tmp` : démarrage, /actuator/health 200, Liquibase joué.
#
# ⚠️ CE QUI SUIT NE SURVIT PAS AU DÉPLOIEMENT. Le ConfigMap du chart pose lui aussi
# JAVA_TOOL_OPTIONS, et un `env:` de conteneur REMPLACE l'`ENV` de l'image — il ne s'y ajoute
# pas. Cette ligne portait -XX:-UsePerfData, -Djava.io.tmpdir et -Djava.security.egd en
# expliquant qu'ils étaient nécessaires ; aucun des trois n'arrivait jamais dans le pod, et
# personne ne l'avait vu. On n'y garde donc que le minimum pour un `docker run` nu, et c'est le
# chart qui fait foi en cluster. (Les trois étaient de toute façon superflus : /tmp est
# inscriptible donc hsperfdata a sa place, java.io.tmpdir vaut déjà /tmp, et `egd` ne sert plus
# depuis JDK 8 sous Linux.)
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75"

# L'actuator (health, info, prometheus) sur son PROPRE port (2026-10-19), jamais sur celui de l'API :
# /actuator/prometheus était permitAll sur 8080, et une installation sans console route `/` vers l'API.
# Le chart pose la même valeur (`api.managementPort` → GRAAL_MANAGEMENT_PORT). Sans cette variable
# (boucle locale, `mvnw spring-boot:run`), application.yml garde un seul port.
ENV GRAAL_MANAGEMENT_PORT=8081

EXPOSE 8080 8081

# Pas de HEALTHCHECK Docker : c'est Kubernetes qui sonde, via les probes du chart sur
# /actuator/health/liveness et /actuator/health/readiness, port de gestion 8081.

# `-XX:AOTCache` est dans l'ENTRYPOINT, PAS dans JAVA_TOOL_OPTIONS : le chart réécrit cette
# variable (voir plus haut), le cache serait perdu en cluster. Chemins ABSOLUS, identiques à ceux de
# l'entraînement : la JVM compare le classpath.
ENTRYPOINT ["java", "-XX:AOTCache=/app/graal-api.aot", "-jar", "/app/graal-api.jar"]
