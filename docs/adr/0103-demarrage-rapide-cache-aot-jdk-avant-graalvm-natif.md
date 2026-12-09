# ADR 0103 — Démarrage rapide de graal-api : cache AOT du JDK 25 et saut de Liquibase d'abord, GraalVM natif plus tard et sous conditions

**Date** : 2026-11-03 · **Statut** : **acceptée** (en service sur dev depuis le 2026-11-04, #559 ; posée dans
`values-prod.yaml` le même jour, #562, synchronisation de prod par Vincent) · demande de Vincent, 2026-11-03 : « le build de graal doit être optimisé
pour démarrer très rapidement. je veux commencer le chantier graalvm pour que ça boot le plus rapidement possible […]
analyse et sois critique, puis implémente ») · **Touche** : `backend/Dockerfile`, `GraalMigrations`, `ContractOperations`,
sonde de démarrage de `deploy/graal`

## Contexte

1. **Ce qui a été « entamé ».** Rien dans ce dépôt : les profils `spring-native` / `native-image` du monorepo legacy ont
   été retirés à l'import (S0, `backend/IMPORT.md` §2.2) et le CLI Java en image native est devenu `graalctl` en Rust. Le
   seul morceau réutilisable est `BeanDefinitionInventoryTest`, qui passe déjà par `refreshForAotProcessing`, la phase
   qu'utilise l'AOT de Spring.
2. **Point de départ mesuré** (2026-11-03, JDK 25.0.5 Temurin, image `eclipse-temurin:25-jre` du Dockerfile, base
   PostgreSQL 16 déjà migrée, sans Keycloak ni S3) :

   | Situation | « Started GraalApplication » | Prêt (`/actuator/health/readiness` 200) |
   |---|---|---|
   | Image actuelle, `docker run --cpus=2 --memory=2g --read-only`, options JVM du chart | 13,1 à 14,4 s | **14,6 à 15,7 s** |
   | Même jar, 4 CPU | 11,9 à 13,7 s | 13,0 à 15,0 s |

   Le pod a `limits.cpu: 2` : c'est la ligne qui compte.
3. **Où part le temps** (journal horodaté et JFR, 4 CPU, redémarrage à 11,9 s) : JVM 0,6 s ; contexte Spring jusqu'aux
   migrations **6,7 s** ; Liquibase qui ne joue **rien** **3,3 s** (4,9 s à 2 CPU) ; fin du contexte et Netty 1,2 s. Dans
   le contexte : chargement et vérification de ~30 000 classes depuis 445 jars, analyse YAML (`application.yml`, et
   `merged.yaml` — 46 000 lignes — lu **deux fois**, 680 ms puis 390 ms), résolution de types de beans. Rien n'attend le
   réseau : c'est du CPU sur le fil `main`.
4. **La sonde de démarrage** (`initialDelaySeconds: 15`, `periodSeconds: 10`) plafonnait le pod : prêt au plus tôt à
   15 s, puis par paliers de 10 s, quel que soit le démarrage réel.

## Options

| | GraalVM natif (Spring AOT + `native-image`) | Spring AOT sur la JVM (`-Dspring.aot.enabled`) | **Cache AOT du JDK 25 (Leyden, JEP 483/514/515)** |
|---|---|---|---|
| Gain attendu | démarrage < 1 s, mémoire divisée | ~10-20 % | mesuré ici : −20 à −45 % selon les CPU |
| **Les 53 drapeaux `graal.*.enabled`, `graal.edge.enabled`, `graal.billing.mode`…** | **figés au build** | **figés au build** | **inchangés** (rien n'est figé) |
| Dépendances | à rendre compatibles une à une (voir §Essai) | aucune | aucune |
| Build | 15-30 min, 8-11 Go de RAM, image dédiée | +1 étape Maven | +30 s dans Kaniko, ~1 Gio |
| Débit établi | inférieur sans PGO (GraalVM CE : pas de PGO, GC Serial seul) | identique | identique, profils de méthodes réutilisés |
| Réversible | non (une seconde chaîne de build et de test) | oui | oui (le cache est un fichier ; mauvais = ignoré) |

### Essai GraalVM natif du 2026-11-03 (faits, pas avis)

- **Spring AOT passe** : `SpringApplicationAotProcessor` sur `GraalApplication` génère 772 sources (1 094 définitions de
  beans gravées, 2 156 entrées de réflexion), qui compilent.
- **Mais il fige la configuration.** Le code généré ne contient plus que les beans actifs AU BUILD :
  `EdgeAmqpConfiguration` (`graal.edge.enabled`, faux par défaut) en est absente. Une image native ne pourrait plus
  armer l'edge sur dev par le chart (`edge.enabled`), couper un module par son drapeau, ni passer `billing.mode` de
  `self-hosted` à `saas` : chaque combinaison serait un binaire. C'est contraire au contrat de coupure
  (`FeatureFlagsContractTest`, 501 `feature_disabled`) et à l'installation chez un client, qui règle ces drapeaux par
  `values`. `DisabledModulePorts` (un `BeanDefinitionRegistryPostProcessor` qui analyse les configurations coupées dans
  une fabrique jetable) est exactement le genre de mécanisme que l'AOT exécute une fois au build.
- **`native-image` (GraalVM CE 25.0.2, 4 CPU, `-Xmx11g`)** : 5 compilations, **4 murs levés, toujours bloqué à l'étape
  2/8 (analyse)** au bout d'une heure de travail :
  1. `snowflake-jdbc` 4.4.0 (ombré) active des `Feature` Google Gax sous leur nom NON ombré → exclusion de sa
     configuration ;
  2. puis 3. et 4. : `netty-nio-client` (SDK AWS) et `netty-codec-http` imposent `--initialize-at-build-time=io.netty`,
     et des objets Logback/SLF4J entrent dans le tas de l'image par `ResourceLeakDetector`, `Slf4JLoggerFactory`,
     `LogLevel`, `SystemPropertyUtil`… un mur par classe.
  Pas encore atteints, et connus pour poser problème : Hadoop (`hadoop-common`), le client d'administration Keycloak
  (RESTEasy + Jackson 2), `json-patch` (Jackson 2), Liquibase (changelogs XML, réflexion), PDFBox (AWT) et la signature
  PAdES, BouncyCastle comme fournisseur JCE, FreeMarker, les SDK Azure, les mixins Jackson 3 de centaines de DTO, les
  pilotes JDBC chargés par `ExternalDrivers`.

## Décision

1. **Maintenant, sur la JVM, sans rien figer :**
   - **cache AOT du JDK 25 dans l'image** (`backend/Dockerfile`) : jar extrait sans `--launcher`, démarrage d'entraînement
     `-Dspring.context.exit=onRefresh` dans l'étage final, sans base ni secret (`GRAAL_LIQUIBASE_ENABLED=false`, sel
     factice), `ENTRYPOINT ["java", "-XX:AOTCache=/app/graal-api.aot", "-jar", "/app/graal-api.jar"]`. Un cache qui ne
     correspond pas est signalé au journal (`[error][aot] … Unable to map shared spaces`) et ignoré ;
   - **Liquibase n'est plus lancé quand la base a déjà joué exactement ces changelogs** (`GraalMigrations`, empreinte
     SHA-256 des ressources `db/changelog/**`, de la liste des migrations, des contextes et de la version de Liquibase,
     inscrite dans `s_system.migration_fingerprint` après succès, sous le verrou consultatif). Jamais de saut avec des
     paramètres de changelog ni hors PostgreSQL ; `GRAAL_LIQUIBASE_SKIP_WHEN_UNCHANGED=false` rejoue tout ;
   - **`merged.yaml` lu une fois** par processus (`ContractOperations.load()` mémorisé) ;
   - **sonde de démarrage serrée** : 5 s puis toutes les 2 s, même budget total (305 s contre 315 s).
2. **GraalVM natif : pas maintenant.** Il redevient une option quand les trois conditions suivantes sont remplies, dans
   cet ordre :
   1. les drapeaux ne décident plus de l'existence des beans mais de leur comportement (beans toujours présents,
      `501 feature_disabled` décidé à l'appel), ou décision explicite de livrer des binaires par profil de drapeaux ;
   2. les dépendances hostiles sont isolées ou retirées (Hadoop, client Keycloak RESTEasy, Jackson 2, configurations
      `native-image` de `snowflake-jdbc` et du SDK AWS) ;
   3. une CI capable de construire en 15-30 min avec ~~~12 Go~~ **24 Go de tas, 28 Gi de limite** (amendé le
      2026-11-07 sur mesure : 21,7 à 25,1 Go de RSS à `-J-Xmx24g`, 18,3 Go à `-J-Xmx14g` au prix de +40 % de durée),
      et la suite de contexte rejouée sur le binaire natif (ses équivalents rejouables : `tools/native/flags-native.sh`,
      `tools/native/kubernetes-native.sh`, ADR 0107 « Natif »).

## Résultat mesuré (2026-11-03)

Image construite par ce Dockerfile, `docker run --cpus=2 --memory=2g --read-only --tmpfs /tmp`, `JAVA_TOOL_OPTIONS` du
chart, même base migrée, en alternance avec l'image d'avant :

| | « Started GraalApplication » | Prêt |
|---|---|---|
| Image d'avant (3 démarrages) | 13,1 / 13,9 / 14,4 s | 14,6 / 15,4 / 15,7 s |
| **Cache AOT + saut de Liquibase + contrat lu une fois** (3 démarrages) | 5,2 / 5,3 / 6,5 s | **6,8 / 6,8 / 8,0 s** |

Soit **−53 %** jusqu'à la readiness (moyennes 15,3 s → 7,2 s). Rejoué le 2026-11-04 après redémarrage de la machine
de mesure (VM plus lente, rien d'autre en cours), image finale (`-Xmx512m` à l'entraînement) : image d'avant 28,2 /
28,5 s (un premier démarrage à froid à 57 s écarté), nouvelle image **12,8 / 13,0 / 13,7 s** — **−54 %**, même rapport. Décomposition à 2 CPU : cache seul (entraîné sans base)
16,1 → 12,9 s ; cache entraîné AVEC base (classes de Liquibase comprises) 11,3 s — l'écart disparaît quand Liquibase est
sauté, d'où l'entraînement sans base, qui ne demande rien à Kaniko.

Coût : image +125 Mo (le cache, une couche réécrite à chaque commit, comme celle du code), build +30 s.

Comportement : mêmes réponses que l'image d'avant sur health, info (git, build), le lookup public du realm, la
documentation (`/api/v1/docs`, webjar), un 501 `feature_disabled` (`/edge/keys`), des 401. L'ordre des champs JSON de
`GET /tenants/{id}?attribute=realm` varie d'un démarrage à l'autre **sur l'image d'avant aussi** (trois démarrages, trois
ordres) : défaut préexistant, sans lien avec ce chantier — **corrigé le 2026-11-04** : le lookup rendait un `Map.of`,
dont l'ordre est aléatoire par JVM et qui LÈVE sur une valeur nulle (un locataire sans `description`, colonne nullable,
rendait **500 sur sa page de connexion**). Ordre du schéma `Tenant`, absence non écrite ; même correction pour le lookup
par domaine et `getEndpoints`. Preuve : `PublicTenantLookupContextTest` (rouge avant : 500), `PublicLookupBodiesTest`.

Tests (2026-11-03/04, JDK 25.0.5, PostgreSQL 16 local `max_connections=500 fsync=off` comme le sidecar de la CI) :
`GraalMigrationsFingerprintTest` (2, base réelle : saut prouvé par une ligne de `DATABASECHANGELOG` effacée qui n'est
PAS réinscrite ; rejeu si saut refusé, paramètres posés ou empreinte effacée), `ContractOperationsLoadTest` (1) ;
**gardes** sur base neuve 410 tests, 0 échec — empreinte inscrite une fois puis saut dans 13 contextes ; **failsafe** 93/0 ;
surefire par défaut 2 746 tests dont 25 rouges, tous rejoués verts sauf 4 classes qui tirent une image que le proxy de la
machine de mesure refuse (MinIO, Oracle/MSSQL, OpenLDAP par `apk`) : `RangeDownloadContextTest`, `S3BlobStorageClientRangeTest`,
`RunStorageCredentialsMinioTest`, `ExternalEnginesContainersTest`, `KeycloakFederationLiveTest` — non vérifiés sur la
machine de mesure (l'image `minio/minio` a quitté Docker Hub, corrigé sur `main` par `f0cbf126`), **verts en CI** : pipeline
`graal-api-b5772` (68278970, qui embarque ce chantier), `maven-verify` 3264/0, image signée, 0 CRITICAL.
`deploy/check-charts.sh graal` vert.


> **Suite, 2026-11-05** : la condition 1 du natif (des drapeaux qui ne soient pas figés au build) est remplie par
> l'[ADR 0107](0107-drapeaux-decides-a-l-execution-prealable-au-natif.md) — `EdgeAmqpConfiguration` est désormais dans
> le code généré, et `--graal.edge.enabled=true` au démarrage d'un binaire AOT l'arme. Les conditions 2 (dépendances)
> et 3 (CI) restent dues ; la condition 2 a été mesurée le même jour (huit tours de `native-image`, cinq bloqueurs
> levés, le sixième non conclu faute de mémoire) : voir l'ADR 0107 et `backend/tools/native/build-native.sh`.
>
> **Suite, 2026-11-07** : condition 2 **remplie** sur poste — le binaire est produit (559 Mo) et SERT : même smoke de
> dev authentifié que la JVM, mêmes résultats ; prêt en 1,12-1,27 s à 2 CPU (ADR 0107 « Natif », tours 9 à 22).
> Condition 3 **écrite, pas exécutée** : diagnostic nocturne `graal-native-pipeline` (branche `feat/natif-ci`) et
> plafonds de la CI ; son smoke vérifie 15 attendus sans Keycloak, ce n'est pas la
> suite de contexte. Le « ~12 Go » de la condition 3 est contredit par la mesure : **21,7 à 24,6 Go de RSS** à
> `-J-Xmx24g` — chiffre à amender ou à remesurer avec moins de tas (décision de Vincent). **Remesuré le même jour à
> `NATIVE_XMX=14g`** (tour 23, même poste, 24 cœurs) : le binaire sort, en **11 min 33 s** au lieu de 8 min (25 % du
> temps en GC) et **18,3 Go** de RSS au pic au lieu de 21,7 — « ~12 Go » reste faux même à 14 Go de tas ; condition 3
> AMENDÉE en conséquence (24 Go de tas, 28 Gi de limite, décision de Vincent du 2026-11-07) ; la CI garde
> 24 Go (limite 28Gi). Le binaire n'est pas livré.
>
> **Condition 3 REMPLIE le 2026-11-08** sur la CI : `graal-native-manual-jjvmx` (SHA `fd290ce1`), vert en
> 35 min — `package` 2 min 19, `native` 31 min 28 (agent de traçage sur base neuve puis `native-image` en 22 min 52 à
> 8 CPU, **22,0 Go** de RSS au pic, sous la limite de 28Gi), `smoke` 15/15 (prêt en 11 s sur base neuve, 10 changelogs
> joués par le binaire, 11 ports en 501 drapeau coupé). Binaire de 550 Mo. Quatre gestes pour y arriver : ADR 0107
> « Natif », « CI sur `build` ».

## Conséquences

- **Le cache doit être produit dans l'étage final.** La JVM vérifie chemin, taille et horodatage de chaque jar :
  un jar copié ou touché après l'entraînement invalide le cache (mesuré : « timestamp has changed »).
- **Une option JVM qui touche aux modules invalide une partie du cache** (mesuré avec JFR : « Mismatched values for
  property jdk.module.addmods », 13,5 s au lieu de 11,3 s). `-XX:+ExitOnOutOfMemoryError`, `-XX:MaxRAMPercentage`,
  `-Duser.timezone` sont sans effet. Avant d'ajouter une option à `JAVA_TOOL_OPTIONS` du chart, regarder le journal.
- **Un GC différent de celui de l'entraînement** (Serial au lieu de G1) : le cache sert, sans avertissement (mesuré).
- **Une base retouchée à la main derrière Liquibase** n'est plus réparée par un simple redémarrage : poser
  `GRAAL_LIQUIBASE_SKIP_WHEN_UNCHANGED=false` le temps d'un démarrage, ou `delete from s_system.migration_fingerprint`.
- **Construit par Kaniko et en service** (2026-11-04) : l'étape d'entraînement passe dans la CI (`graal-api-b5772`, image
  `sha256:42d42a66…e63e`), l'image tourne sur dev (#559) et est posée pour prod (#562). **Non vérifié d'ici** (la session de
  mesure n'atteint ni le cluster ni Tekton) : le journal du pod — aucune ligne `[error][aot]`, `Started GraalApplication in`
  sous 10 s, « empreinte … inscrite » puis « déjà jouée ».

## Ce qui ferait changer d'avis

- **Pour aller au natif plus tôt** : un besoin de démarrage sous la seconde (mise à l'échelle à zéro, un pod par
  locataire), ou de mémoire divisée par trois ; et la décision de figer les drapeaux par binaire. Les trois conditions
  du §Décision restent le chemin.
- **Pour retirer le cache AOT** : un démarrage sur dev qui ne gagne rien (journal `[error][aot]` permanent), un coût
  de registre jugé trop lourd (+125 Mo par image), ou une montée de JDK qui le casse sans repli.
- **Pour retirer le saut de Liquibase** : une base retouchée hors Liquibase qui n'est plus réparée au redémarrage
  sans que le geste documenté suffise, ou une divergence entre l'empreinte et ce que Liquibase aurait joué.

## Pistes suivantes (non faites)

- Entraînement plus riche (quelques requêtes avant la sortie) : couvrirait les classes du chemin de requête ; demande
  un démarrage complet, donc une base, dans le build.
- `merged.yaml` : sa lecture en PARALLÈLE du contexte (fil lancé dès `main`) a été essayée le 2026-11-04 et **retirée**,
  sans gain mesurable (2 CPU, trois démarrages par image en alternance : 11,0 à 12,4 s contre 10,7 à 12,1 s — le second
  CPU sert déjà au JIT). Un index produit au build reste possible, mais au prix d'une régénération à chaque évolution du
  contrat ; à ne tenter qu'avec un profil qui montre ce poste au-dessus du bruit.
- Initialisation en arrière-plan des beans lents (`@Bean(bootstrap = BACKGROUND)`, Spring 6.2+) après profilage par bean.
- JDK 26+ : code compilé dans le cache AOT (Leyden), à remesurer à la montée de version.
