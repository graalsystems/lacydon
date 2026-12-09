# ADR 0107 — Les drapeaux de modules se décident à l'exécution, pas au build : préalable à une image GraalVM native

**Date** : 2026-11-04, lots 2 à 6 le 2026-11-05 · **Statut** : **acceptée, lots 1 à 6 faits** — tous les drapeaux de
modules et toutes les conditions hors modules sauf trois sont décidés au démarrage ; les trois drapeaux du socle ne
sont plus des drapeaux (décision du 2026-11-05) ; **3 conditions restent figées PAR CHOIX**, motivées dans l'inventaire ; **binaire natif produit le 2026-11-06, qui sert les routes authentifiées le 2026-11-07** (condition 2 de l'ADR 0103, section « Natif ») · **Demande** : Vincent, 2026-11-04 : « lance le chantier natif : drapeaux décidés à l'exécution » ·
**Suite de** : [ADR 0103](0103-demarrage-rapide-cache-aot-jdk-avant-graalvm-natif.md), condition 1 du natif

## Contexte

1. **Les drapeaux de graal** (`graal.<service>.<module>.enabled`, 59 dans les `*Module`, plus une dizaine de
   conditions hors modules) sont des `@ConditionalOnProperty` : un drapeau à `false` RETIRE sa configuration du
   contexte, et le contrat répond 501 `feature_disabled` (règle 2 de `backend/CLAUDE.md`, `FeatureFlagsContractTest`).
2. **Sur la JVM, ces conditions sont évaluées au démarrage du pod** : le chart décide.
3. **L'AOT de Spring, préalable à GraalVM natif, évalue les conditions AU BUILD** et grave le graphe des beans.
   Mesuré le 2026-11-03 (ADR 0103) : `EdgeAmqpConfiguration` (`graal.edge.enabled`, faux par défaut) est absente
   du code généré. Une image native ne pourrait plus armer l'edge sur dev, ni couper un module chez un client.
4. **Inventaire au 2026-11-04** (`AotFrozenConditionsTest`, commentaires exclus) : **80** conditions sur propriété
   dans le code principal, dont 59 dans les `*Module`, 12 dans `app/disabled` (bouchons 501 conditionnés au
   drapeau coupé), et 9 ailleurs (edge, Keycloak, Liquibase, R2DBC, traces, métriques SLA…). Les
   `@ConditionalOnMissingBean` (59) et `@ConditionalOnClass` (1) ne dépendent pas de l'environnement et ne posent
   pas de problème.

## Décision

**Un drapeau ne décide plus de l'EXISTENCE des beans, mais de leur COMPORTEMENT au démarrage.** La configuration
est toujours dans le contexte, et le graphe gravé par l'AOT est le même quel que soit le drapeau. Au démarrage, une
porte neutralise ce qu'elle sert quand le drapeau est coupé, avec le même résultat observable qu'avant.

### Lot 1 (fait) : les 15 drapeaux REST

> **Mécanisme remplacé au lot 3** (voir « Lots 3 à 6 ») : la porte ne remplace plus les beans après leur création, elle
> retire leurs DÉFINITIONS avant toute instanciation. Les lots 1 et 2 restent décrits tels qu'ils ont été faits.

- `@RuntimeFlag` (`app/modules`) remplace `@ConditionalOnProperty` sur les 15 classes internes REST (`*.rest-api`,
  `firewall.common-rest-api`, `system.{admin,common,data}-rest-api`, `system.api-docs`). Même sémantique : absent =
  actif, toute valeur autre que `true` coupe ; cascades gardées (`system.rest-api` exige aussi
  `system.common-rest-api`).
- **`RuntimeFlagGate`** (`app/disabled`, `BeanPostProcessor`) attribue chaque `RouterFunction` à son drapeau, par la
  classe qui le déclare. Si ce drapeau est coupé, le routeur est remplacé par un routeur qui ne reconnaît rien :
  le repli du contrat répond 501 avec l'`operationId`, comme avant. La décision est prise une fois au démarrage.
  Aucun coût par requête.
- **Pourquoi les REST d'abord** : leurs configurations ne déclarent que des routeurs. Aucune ne déclare de filtre
  web ni de gestionnaire d'erreurs ; ceux de `system.api` appartiennent à `mlflow` et `workspace`, hors lot.
  Neutraliser les routes suffit à rendre le comportement d'avant.
- **Appartenance par paquet** (`RuntimeFlags.ownerOf`) : le drapeau de la configuration importée dont le paquet est
  le plus long. Ce n'est pas l'analyse exacte du graphe (`DisabledModulePorts#provided`), qui reconstruit les
  configurations au démarrage, ce qu'une image native ne sait pas faire. La règle est **vérifiée contre l'analyse
  exacte**, routeur par routeur, par `RuntimeFlagOwnershipTest`.

### Lot 2 (fait, 2026-11-05) : `notification.websocket`, `system.mlflow-proxy`, `system.workspace-proxy`

- Les trois classes internes passent en `@RuntimeFlag` (cascade `workspace-proxy` → `shared.kubernetes-core` gardée,
  lue au démarrage). `RuntimeFlagGate` neutralise désormais, en plus des routeurs :
  - un **`WebFilter`** : remplacé par un filtre qui passe la main (`PushHandshakeFilter`, `MlflowTenantHeaderFilter`,
    `WorkspaceProxyFilter`) ;
  - un **`HandlerMapping`** : remplacé par une table qui ne sert rien (la table du websocket `/push`) ;
  - un **port** (interface `graal.systems.*`, règle de `DisabledModulePorts`) : remplacé par un mandataire qui délègue à
    l'AUTRE adaptateur du port s'il en reste un (le primaire), sinon répond comme le bouchon de `DisabledModulePorts`
    (501). Résolu au premier appel, pas au démarrage. Un port exposé sous un type CONCRET arrête le démarrage en le
    nommant, plutôt que de servir la fonction drapeau coupé.
- **Ce que la table d'origine ne disait pas** : `mlflow-proxy` importe aussi `MlflowStoreConfig` (ADR 0042), qui
  fournit le registre de modèles (seul adaptateur → 501) et le port d'expériences de MLflow, `@Primary` quand
  `graal.mlflow.url` est posé (un autre adaptateur, PostgreSQL, existe → délégation). Neutraliser les filtres ne
  suffisait pas : sans le volet « ports », un registre de modèles aurait été servi drapeau coupé. Aucun consommateur
  n'injecte une LISTE de ces ports (`ExperimentManager`, `ModelManager` : un seul ; `ResourceRegistryBridge` :
  `getIfAvailable`, qui suit le primaire). Un consommateur en liste verrait le délégué deux fois : à vérifier au lot 3.
- **`DisabledRoutes`** : ses trois routes 501 hors contrat (`/push`, `/mlflow/**`, `/api/w/**`) étaient des beans
  `@ConditionalOnProperty(havingValue = "false")`, que l'AOT aurait figés comme le reste. Elles sont toujours définies,
  et leur réponse se décide au démarrage sur le même drapeau (`DisabledRoutes.whenOff`).
- **`WorkspaceProxyConfig`** reçoit `NamespaceUtils` par un `ObjectProvider` : sa configuration est désormais toujours
  là, y compris quand `shared.kubernetes-core` (condition encore figée) a retiré `NamespaceUtils` ; le filtre est alors
  neutralisé par la cascade et ne lit jamais ce champ.
- **Deux gardes nouvelles** :
  - `RuntimeFlagCoverageTest` (vrai contexte) range CHAQUE bean d'un drapeau à l'exécution : neutralisé par la porte,
    ou gardé et inerte — joint seulement par son drapeau ou un drapeau en cascade sur lui, ni `Lifecycle`, ni écouteur,
    ni tâche planifiée, ni gestionnaire d'erreurs, ni post-processeur, sauf liste motivée. **Il a relu le lot 1** et
    trouvé deux genres qu'il n'avait pas examinés : les `RestApiConfig` sont des `WebFluxConfigurer` (ils posent les
    mêmes codecs Jackson, le `JsonMapper` du contexte, et un résolveur d'arguments vide : sans effet propre ; le test
    refuse tout autre crochet), et `JobHandler#closeLogStreams` écoute l'arrêt du contexte (ferme des journaux en direct
    que seules ses routes ouvrent). Les deux sont admis avec leur motif, dans le test. `HandshakeWebSocketService` est
    un `Lifecycle` vide (la stratégie Reactor Netty n'en a pas), admis de même.
  - `RuntimeFlagOwnershipTest` compare désormais l'attribution par paquet à l'analyse exacte pour TOUS les beans (plus
    seulement les routeurs), avec l'environnement du contexte.
- **Le cliquet `AotFrozenConditionsTest` voyait mal** : il ne lisait ni `@ConditionalOnExpression`, ni les
  `@Conditional` maison, ni une annotation écrite en nom qualifié. Élargi, il a trouvé deux conditions figées de plus
  (`StripeConfiguration` `@Conditional(StripeConfigured)`, et le choix de l'adaptateur d'expériences de MLflow par
  `graal.mlflow.url`), inscrites à la main. Bilan : **65 → 60** (7 retirées, 2 inscrites).

### Lots 3 à 6 (fait, 2026-11-05) : tout le reste, et un changement de mécanisme

**Pourquoi changer.** Les 42 drapeaux restants (domaines, dépôts, stockages, adaptateurs, socle) passés à l'essai en
`@RuntimeFlag`, la garde du lot 2 a relevé **315 beans** que « remplacer après création » ne sait pas neutraliser :
246 ports exposés sous leur classe CONCRÈTE (les gestionnaires de domaine, balayés), 22 tâches de fond (`JobPlanner`,
`RunEventWatcher`, `MonthlyInvoiceIssuer`…), 47 beans joints hors de leur drapeau. D'où :

- **`RuntimeFlagGate` est un `BeanDefinitionRegistryPostProcessor`** : au démarrage, avant toute instanciation, il
  RETIRE les définitions dont la garde est fausse, puis pose un bouchon 501 sur chaque port d'un drapeau coupé que plus
  rien ne fournit (même règle que `DisabledModulePorts` pour une configuration absente). C'est exactement l'ancien
  comportement : la configuration n'existe pas, ses tâches ne démarrent pas, ses filtres et routes ne servent rien.
  Au build AOT (`spring.aot.processing`), il ne retire rien : le graphe gravé est complet.
- **Qui fournit quoi : `RuntimeFlagIndex`**, plus de règle par paquet (les configurations S3 de quatre drapeaux
  partagent un paquet ; `S3BlobStorageClient` est importé par trois). Drapeaux : l'analyse EXACTE de
  `DisabledModulePorts#provided`, avec les filtres d'exclusion du vrai contexte ; une définition fournie par plusieurs
  drapeaux part quand ils sont tous coupés, une définition aussi fournie sans drapeau ne part jamais. Conditions et
  bouchons : les métadonnées des définitions. Sur la JVM, l'index se calcule au démarrage (16 ms drapeaux par défaut ;
  714 ms si un drapeau est coupé, l'analyse des configurations ; dev et prod n'en coupent aucun). En mode AOT, il est
  calculé AU BUILD par `RuntimeFlagIndexAotProcessor` (`META-INF/spring/aot.factories`) et écrit dans
  `META-INF/graal/runtime-flag-index.tsv`, avec les indices pour l'image native (la ressource, un mandataire JDK par
  port bouchable : 298).
- **`@RuntimeCondition`** (hors modules) remplace `@ConditionalOnProperty` / `@ConditionalOnExpression` /
  `@Conditional` maison : `graal.edge.enabled` (`EdgeAmqpConfiguration`), `graal.liquibase.enabled`, Stripe
  (`nonBlank`, sentinelle `<no value>` d'Infisical comprise), `graal.metrics.runs.enabled` (`RunSlaMetrics`),
  `graal.mlflow.url` (l'adaptateur d'expériences de MLflow).
- **`@RuntimeFlagFallback`** remplace le `@ConditionalOnProperty(havingValue = "false")` des 8 bouchons écrits à la
  main (`DisabledModuleAdapters`) : ils sont retirés au démarrage quand leur drapeau est ACTIF.
- **Supprimé** : les deux `IdentityAutoLoaderConfiguration` (`keycloak.auto-load`, jamais posé ; « supprime puis recrée
  tous les realms au démarrage », `dev/keycloak/README.md`). Les rendre armables au démarrage aurait été pire que de
  les garder figées.

**Lot 6, le socle (décidé le 2026-11-05, « fais ce que tu recommandes »)** : `shared.common` (coupé, rien ne
démarrait), `shared.jdbc-core` (la connexion à la base ; coupé, Boot la remplaçait par la sienne) et
`shared.netty-common` (le journal d'accès Netty, aucune opération) ne sont plus des drapeaux. `PlatformCoreModule`
importe leurs configurations sans condition, comme `RbacSecurityConfiguration`. Les propriétés
`graal.shared.{common,jdbc-core,netty-common}.enabled` ne sont plus lues ; aucun chart ni fichier de valeurs ne les
posait. 59 → 56 drapeaux, `FeatureFlagsContractTest` 58/0.

**Ce qui reste figé, et pourquoi** (`aot/conditions-figees.txt`, 3 lignes ; chacune motivée dans le fichier) :

| Condition | Pourquoi elle ne peut pas être décidée au démarrage |
|---|---|
| ~~`PlatformCoreModule`, `graal.shared.jdbc-core` (×2)~~ | ~~`R2dbcConfiguration` est OBSERVÉE par les `@ConditionalOnMissingBean` de l'auto-configuration R2DBC de Boot~~ : figée tant qu'elle était un drapeau (mesuré : décidé au démarrage, « ne démarre pas ») ; **plus un drapeau** depuis le lot 6 |
| `R2dbcConfiguration.PostgresR2dbcConfiguration` (`spring.r2dbc.type`) | sa `DataSource` JDBC allume la santé JDBC de Boot (`@ConditionalOnBean`) ; retirée au démarrage, « dbHealthContributor : 'beans' must not be empty » (mesuré). Jamais posée : absente partout |
| `ProtectedLiquibaseConfiguration` (`spring.liquibase.ensure.enabled`) | son bean `liquibase` est détecté par l'initialisation de base de Boot, qui en fait AU BUILD un `dependsOn` des beans R2DBC : en mode AOT, « A component required a bean named 'liquibase' » (mesuré). Garde-fou jamais activé |
| `TracePropagationConfiguration` (`management.tracing.export.enabled`) | jumelle de l'auto-configuration du traçage de Boot, elle-même figée par l'AOT : se pose au build, comme toute propriété d'auto-configuration de Boot |

**La règle apprise, et sa garde.** Retirer une définition au démarrage équivaut à l'ancienne condition SAUF si une
autre condition l'a regardée : une `@ConditionalOnBean` / `@ConditionalOnMissingBean` (évaluée à l'analyse) ou un
`dependsOn` calculé. `RuntimeFlagDecisionsContextTest` lit le rapport d'évaluation des conditions de Boot (qui nomme les
beans trouvés, y compris pour les alternatives écartées) et les `dependsOn`, et refuse toute définition décidée au
démarrage qui y figure. Vérifié qu'il attrape le cas `shared.jdbc-core` (`connectionFactory`, `r2dbcDatabaseClient`).
Le cas `dependsOn("liquibase")` n'apparaît qu'au build AOT (la JVM recalcule après la porte) : seule l'exécution en
mode AOT réel l'a montré — d'où la preuve AOT de chaque lot.

**Natif.** La condition 1 de l'ADR 0103 (des drapeaux qui ne soient pas figés au build) est remplie. La condition 2
(des dépendances qui passent `native-image`) a été **mesurée** le 2026-11-05, Oracle GraalVM 25.0.4, sur la sortie AOT
ci-dessus, avec le dépôt de métadonnées d'accessibilité 1.1.18 (214 bibliothèques couvertes) : huit tours, un bloqueur
levé par tour, script rejouable `backend/tools/native/build-native.sh`.

| Tour | Bloqueur | Levée |
|---|---|---|
| 1 | `snowflake-jdbc` embarque une config native : fonctionnalité gRPC absente du classpath | config exclue (`--exclude-config`) |
| 2-3 | le SDK AWS (`netty-nio-client`) initialise tout `io.netty` au build ; un logger Logback finit dans le tas | config exclue ; métadonnées d'accessibilité |
| 4-5 | Netty (sa propre config) initialisé au build crée des loggers SLF4J | SLF4J et Logback au build |
| 6 | `JdkDelegatingPrivateKeyMethod` appelle `tcnative` à l'initialisation | à l'exécution |
| 7 | `BouncyCastleUtil` de Netty range un fournisseur BouncyCastle dans le tas | à l'exécution |
| 8 | `CleartextHttp2ServerUpgradeHandler` garde un `ByteBuf` direct en constante | à l'exécution — levée confirmée au tour 9 |

**Le binaire existe (2026-11-06).** Tour 9, poste de 98 Go et 24 cœurs : `native-image` produit `graal-api` (503 Mo ; 530 Mo au tour 15, avec les métadonnées de l'agent) en
10 min, **22,9 Go de RSS au pic** (`-J-Xmx24g`). Il ne démarrait pas encore ; six tours de DÉMARRAGE ont suivi, un
bloqueur levé par tour :

| Tour | Bloqueur au démarrage du binaire | Levée |
|---|---|---|
| 10 | `connectionFactory` : « Could not find a destroy method named 'dispose' » — l'AOT pose l'indice de la méthode de destruction sur le type DÉCLARÉ (`ConnectionFactory`) | `R2dbcConfiguration#connectionFactory` rend `ConnectionPool` (retour covariant) |
| 11 | « merged.yaml absent du classpath » : `native-image` n'embarque que les ressources déclarées | `ClasspathResourceHints` (`RuntimeHintsRegistrar` de `aot.factories`, sans bean), garde `ClasspathResourceHintsTest` |
| 12 | aucune configuration lue (`keycloak.admin.realm` non résolu) : Boot n'écrit les indices de `application*.yml` que si la racine du classpath est un RÉPERTOIRE, et l'AOT tournait sur le jar | `build-native.sh` passe les classes de l'application en répertoire (`app/classes`), comme le plugin Maven |
| 13 | `MissingReflectionRegistrationError` de RESTEasy (client d'administration Keycloak), absent du dépôt de métadonnées | `trace-agent.sh` : deux démarrages AOT réels sous l'agent de GraalVM (drapeaux par défaut + doc, puis doc et facturation coupées) et les requêtes de la preuve ; sortie fusionnée passée à `native-image` |
| 14 | NPE du SDK Azure (`JdkHttpClientBuilder` lit `java.home`, nul dans un binaire natif) | `NativeJavaHome` pose `java.home` = dossier du binaire, au `main`, en natif seulement ; `NativeJavaHomeTest` |
| 15 | sur une base NEUVE : `NoSuchMethodException: liquibase…ConfiguredValueModifierFactory.<init>()` — l'agent avait tourné sur une base déjà migrée, le saut par empreinte évitait Liquibase | la base du script doit être neuve (le 1er passage de l'agent y joue les migrations) et ce passage force `skip-when-unchanged=false` |

**Éprouvé (tours 14 et 15, PostgreSQL 16.15 jetable, Keycloak absent)** : sur une base NEUVE, le binaire joue les
migrations (10 changelogs, 9 schémas `s_*`, 144 tables, 52 rôles seedés) et est prêt en 7,4 s ; readiness 200 ; anonyme en 401 ;
`/tenants/graal-admin?attribute=realm` 200 ; `--graal.system.api-docs.enabled=true` → `/api/v1/docs` 200, `=false` →
501 `feature_disabled` ; `--graal.billing.domain.enabled=false` → `Décidé au démarrage en 7 ms … 48 définitions
retirées, 11 ports en 501` (les mandataires JDK des bouchons se CRÉENT en natif). Démarrage jusqu'à la readiness, même
poste, `taskset -c 0,1`, base déjà migrée : **natif 1,19-1,30 s** (7 mesures, binaires des tours 14 et 15, 530 Mo) ; JVM `java -jar` sans cache AOT 15,2-18,9 s ; JVM en mode AOT
de Spring 10,3 s. RSS à la readiness : 337-340 Mo natif, 1,08 Go JVM (tas par défaut d'un poste de 98 Go : pas comparable
tel quel). Les 7,2 s de l'ADR 0103 sont ceux de l'IMAGE (cache AOT du JDK), sur un autre poste.

**Le binaire SERT (2026-11-07).** Rejoué contre la pile de dev du poste (Keycloak 26.7.4 sur 8089, S3 SeaweedFS, base
PostgreSQL NEUVE), `dev/smoke/smoke.sh http://localhost:8080 --sans-k3d` a trouvé ce que le banc sans Keycloak ne
pouvait pas voir. Tours de SERVICE, un manque par tour, chacun comparé au MÊME smoke contre le jar sur la JVM :

| Tour | Rouge du binaire | Cause | Levée |
|---|---|---|---|
| 16 | toute requête authentifiée en 500 « URI is not absolute » | le `@Bean` `multiTenantAuthenticationManagerResolver` déclarait l'interface : l'AOT n'injecte les `@Value` que pour le type DÉCLARÉ, `keycloak.auth-endpoint` restait nul — EN SILENCE | retour covariant ; garde `AotDeclaredBeanTypesContextTest` (vrai contexte : chaque `@Bean` dont l'instance porte `@Value`/`@Autowired`/`@PostConstruct` ou une méthode de destruction absents du type déclaré ; rouge sans les deux correctifs, 7 manques, aucun autre dans le contexte par défaut) |
| 16-17 | (outillage) passage 1 de l'agent > 300 s sur un poste chargé ; garde « base neuve » qui refusait une base neuve (Liquibase aligne « Previously run:               0 ») | — | délai 900 s, expression ` +` |
| 18 | sur base neuve : `MissingReflectionRegistrationError` `PreconditionContainer.setOnFail(String)` | Liquibase choisit le setter par son NOM dans `getMethods()`, ordre non garanti : l'agent avait vu `setOnFail(FailOption)` (le tour 15 était tombé sur la bonne) | `LiquibaseReflectionHints` : toutes les surcharges publiques de `liquibase.change`, `.precondition`, `.sql.visitor` |
| 19 | `GET /tenants` → `[{}]`, `/me` vide, `POST /tenants` 500 (« Cannot construct instance of graal.systems.core.Tenant … native image »), mandataire RESTEasy de `RealmResource` absent | chemins AUTHENTIFIÉS : jamais joués par l'agent d'une CI sans Keycloak | `BoundTypesReflectionHints` : constructeurs, méthodes et champs déclarés de `graal.systems` et `org.keycloak.representations` ; interfaces `org.keycloak.admin.client.resource` + mandataires `ResteasyClientProxy` |
| 20 | `POST /tenants` 400 (`StringListMapDeserializer` sans constructeur), utilisateur Keycloak introuvable, `GET /jobs` → `[]` au lieu d'une page | désérialiseurs de `org.keycloak.json` ; `PageImpl` sérialisé par mixin, sans réflexion Jackson l'écrit comme un tableau | `org.keycloak.json` et `org.springframework.data.domain` ajoutés à `BoundTypesReflectionHints` |
| 21 | `POST /tenants` 500 (« io.minio.BucketExistsArgs must have no argument constructor »), `GET /jobs` bloqué 30 s (`Streamable.isEmpty()` par réflexion), un PATCH qui rend 200 SANS écrire | `*Args.builder()` de MinIO, méthodes par défaut de Spring Data, opérations de json-patch (Jackson 2) | `io.minio`, `org.springframework.data.util`, `com.github.fge.jsonpatch` ajoutés ; et la TRACE du smoke de dev lui-même : `tools/native/trace-run.sh` (démarrage AOT sous l'agent pendant une commande), sortie VERSIONNÉE `tools/native/metadata/authenticated/` (3 768 types, 352 ressources ; noms seulement, aucune valeur), passée d'office à `native-image` |
| 22 | — | — | **parité avec la JVM** : même smoke, mêmes 12 ok et mêmes 3 rouges d'environnement (Postgres compose sur 5432, Mailpit, moteur low-code absents du banc) ; A5 crée un locataire ET son realm, A9 les supprime, A11 relit le PATCH |

Deux constats d'exploitation : le binaire exige un port de gestion DISTINCT du port de l'API (contexte enfant gravé à
l'AOT ; même port → « Port 8080 was already in use ») — le chart a déjà `api.managementPort` 8081 ; et `java.home` sans
commande connue pointe sur un dossier VIDE créé pour l'occasion, jamais le dossier courant (revue du 2026-11-07).

**Smoke de CI (`backend/tools/native/smoke-native.sh`, branche `feat/natif-ci`), binaire du tour 19, base neuve :
15/15** — 10 changelogs joués par le binaire (144 tables), 0 port en 501, anonyme 401, realm 200, doc 200 puis 501
`feature_disabled`, facturation coupée → 11 ports en 501, prometheus 200 sur le port de gestion et 401 sur celui de
l'API, arrêt sur SIGTERM (143). Prêt en 9 s sur base neuve (migrations comprises), 1 s ensuite ; rejoué vert sur le
binaire du tour 22. Binaire du tour 22 : 559 Mo, `native-image` 8 min 12 s et 21,7 Go de RSS ; prêt en **1,12-1,27 s à
2 CPU** (5 mesures, `taskset -c 0,1`, base migrée), RSS 365-390 Mo.

**Drapeaux et client Kubernetes (2026-11-07, tours 23 à 25).** Deux preuves rejouables, chacune comparée au MÊME
script contre le jar sur la JVM : `tools/native/flags-native.sh` rejoue `flags/drapeaux.tsv` de
`FeatureFlagsContractTest` sur le binaire (un démarrage par drapeau coupé, jeton platform-admin du Keycloak de dev) ;
`tools/native/kubernetes-native.sh` enregistre une infrastructure kubeconfig vers k3d `graal-rt`, en vérifie les droits
(SelfSubjectAccessReview), lit sa capacité, crée projet et job, lance un run et supprime le tout.

| Tour | Rouge du binaire | Cause | Levée |
|---|---|---|---|
| 23 | `graal.iam.domain` ou `graal.iam.jdbc-iam-storage` coupé : le binaire ne démarre pas (`RoleManagerInputPort`) | le bouchon 501 d'un port `@Transactional` est ENVELOPPÉ par un mandataire JDK de Spring AOP ([port, SpringProxy, Advised, DecoratingProxy]) : il naît au démarrage, l'AOT ne le voit pas | `RuntimeFlagIndexAotProcessor#registerStubHints` déclare aussi ce mandataire (test rouge sans) |
| 24 | `graal.iam.domain` coupé : `GET /groups` ne répond jamais | `InvocationHandler.invokeDefault` (méthode `default` de `RbacService` sur le bouchon) réfléchit en natif sur `proxyClassLookup` de la classe de mandataire GÉNÉRÉE, que rien ne peut nommer | `MethodHandle` (`privateLookupIn` + `unreflectSpecial`) sur l'interface qui déclare la méthode ; interfaces mères déclarées |
| 24 | toute infrastructure par kubeconfig : 400 `KUBECONFIG_UNREACHABLE` | « Cannot construct instance of `io.fabric8.kubernetes.api.model.Config` … native image » | `BoundTypesReflectionHints` : paquet `io.fabric8.kubernetes.api.model` LUI-MÊME + groupes apps, batch, networking, rbac, authorization, metrics (sans builders ni les ~6 000 classes des autres groupes) ; trace PARTIELLE de l'agent `tools/native/metadata/kubernetes/` (sous l'agent, la première SelfSubjectAccessReview expire) |
| 25 | `POST /infrastructures/{id}/check` sans réponse ; `POST /jobs/{id}/runs` 500 | Jackson instancie le tableau `InfrastructureCheck$Check[]` ; FreeMarker appelle `DataSize.toMegabytes()` dans `job.yaml.ftl` | type tableau de chaque classe de `graal.systems`, `org.springframework.util.unit`, et `INVOKE_PUBLIC_METHODS` (FreeMarker lit par `getMethods()`) |
| 26-27 | run `complete`, mais résultats déclarés (`GRAAL_RUN_RESULTS`) nuls — la JVM rend `{"natif":1}` | `RunSlaMetrics` reçoit `@Lazy MeterRegistry` : le mandataire paresseux (CGLIB) appelle sa cible PAR RÉFLEXION, `config()` puis `timer(Meter.Id, …)` de visibilité paquet | `BoundTypesReflectionHints#lazyInjectionTypes` : le type de chaque point d'injection `@Lazy` de graal, calculé au build ; pour une classe, méthodes déclarées de la classe et de ses mères |

Résultats, binaire du tour 27 (575 Mo, `native-image` 7 min 42 s, 25,1 Go de RSS ; prêt en **1,05-1,11 s à 2 CPU**,
8 mesures sur les tours 25 et 27, RSS 370-396 Mo) :
- **drapeaux : 42 ok, 5 rouges, 9 sautés** (binaire du tour 24, le 25 n'y change rien) — les 5 rouges À L'IDENTIQUE sur
  la JVM : ils visent les lignes que `FullContext` crée en base (`c7-infra`, `c7-projet-admin`, `c7-locataire-a`) ;
  sautées : les 5 lignes « A » (jeton d'une utilisatrice que seul le harnais fabrique) et les 4 lignes « port » ;
- **Kubernetes : parité avec la JVM** sur un cluster k3d JETABLE `graal-natif` (seuils d'éviction à 1 % comme
  `orchestration.sh` : le disque Docker du poste est à 94 %, le nœud de `graal-rt` porte `disk-pressure`) — K1-K7, K9-K11
  verts : infrastructure, 38/46 droits, capacité, projet, job, run `bash` `complete` en 6 s avec ses résultats relus
  (`{"natif":1}`), run `docker` `complete` (second gabarit), suppressions, rien de reste dans `graal-run`. K8 (journal
  archivé) rouge À L'IDENTIQUE sur la JVM : 400 `TENANT_CONFIGURATION_ERROR`, le locataire `graal-admin` de la base
  jetable n'a pas de stockage objet ;
- smoke de CI 15/15 ; smoke de dev authentifié **13 ok** / 2 rouges d'environnement (Postgres compose, Mailpit) : le
  moteur low-code lancé sur l'hôte (`uv run python -m etl.run`), **A8 vert** (DAG → code pandas par le binaire).

Mesure de mémoire, tour 23 : à `NATIVE_XMX=14g` le binaire sort en 11 min 33 s (25 % de GC), 18,3 Go de RSS au pic.

**CI sur `build` (condition 3 de l'ADR 0103, 2026-11-08).** Premier run vert : `graal-native-manual-jjvmx`, 35 min,
binaire de 550 Mo, `native-image` 22 min 52 à 8 CPU et 22,0 Go de RSS, smoke 15/15. Quatre obstacles levés en route, aucun
visible sur le poste :

| Run | Rouge | Cause | Levée |
|---|---|---|---|
| `2bkbl` | `TaskRunImagePullFailed` sur `graal/graalvm-native-image:25` | projet Harbor `graal` privé, Secrets de la CI tous `Opaque` : le kubelet n'en présente aucun | `ci.pullSecret` → un Secret `dockerconfigjson` de la CI (`dockerconfigjson`, robot de lecture), cité par le `podTemplate` (#686) |
| — | le Secret de tirage n'apparaît pas | l'opérateur Infisical de `build` était arrêté depuis le 2026-11-06 (« leader election lost », conteneur non prêt) : AUCUNE `InfisicalSecret` n'y était réconciliée, pour aucun locataire | pod de l'opérateur supprimé, recréé par son Deployment ; rien à changer dans git |
| `nxj95` | « agent defaut : pas prêt en 900 s », run muet | sous l'agent, à 8 CPU, sur base neuve : 257 s pour démarrer — mais surtout la ligne suivante | délai 2400 s ; `trace-agent.sh` imprime la fin du journal de l'agent (#688) |
| `xt8mv` | sonde de readiness refusée jusqu'au délai | le contexte de GESTION n'existe que si `management.server.port` est distinct AU MOMENT DE L'AOT ; l'étape `package` ne le posait pas (le poste l'avait par `env.sh`) : un seul Netty, sur 18090 | `build-native.sh` lance l'AOT avec `SERVER_PORT=8080 GRAAL_MANAGEMENT_PORT=8081` (#688) ; rejoué sur le poste sans la variable : deux Netty, gestion 200 |

Le CronJob `graal-native` a pris le relais la nuit suivante : `graal-native-msr4c` (2026-11-08, 02:43) vert, `native-image`
22 min 31, 20,8 Go de RSS au pic, `SMOKE NATIF VERT`.

**Banc complet du binaire (2026-11-08, tours 28-29).** Une pile À SOI, isolée de celle du poste (qui appartient à un autre
worktree, avec ses realms) :
- compose : `dev/compose.yaml` sous `COMPOSE_PROJECT_NAME=graal-natif`, avec Postgres, Keycloak, SeaweedFS et Mailpit
  sur des ports à part. `COMPOSE_ENV_FILES` et `GRAAL_DEV_ENV` désignent un fichier hors du dépôt, et
  `dev/keycloak/bootstrap.sh --direct-grants` l'amorce ;
- un cluster k3d jetable `graal-natif` (seuils d'éviction à 1 %) ;
- le binaire sur l'hôte WSL. Les pods le joignent par `host.docker.internal`, de même que Keycloak et S3. Ce nom est
  posé dans le NodeHosts de CoreDNS sur l'IP de `host-gateway` (192.168.65.254 sous Docker Desktop), et l'hôte WSL le
  résout de son côté vers les ports publiés.

Binaire de la branche `fix/drapeaux-analyse-rapide` : 576 Mo, `native-image` 9 min 14 puis 8 min 51, 23,1-24,2 Go de
RSS, prêt en 1,1 s. Chaque preuve rejouée sur la JVM (même jar, même pile) avant de conclure :

| Preuve | Binaire | Référence |
|---|---|---|
| drapeaux (`flags-native.sh`, 56 lignes) | **51 ok, 5 rouges, 0 sautée**. Les 5 lignes « A » se jouent désormais avec un jeton d'UTILISATEUR `platform-admin`. Les 4 lignes « port » se lisent dans la décision du démarrage : bouchons générés, et bouchons écrits à la main nommés depuis ce tour (`RuntimeFlagGate#fallbacks`). Toutes vertes | JVM, même jar : les MÊMES 5 rouges (lignes `c7-*` que seul `FullContext` crée) |
| Kubernetes (`kubernetes-native.sh`) | K1-K11 verts, **K8 compris**, une fois le stockage du locataire posé (`POST /tenants/graal-admin/storage`). Journal archivé par `RunLogArchiver`, puis RELU après suppression du Job : 200, 25 lignes | K8 rouge à l'identique le 2026-11-07, faute de stockage |
| types de run, sur k3d (`tools/native/types-natif.py` ; python : `dev/seed/acte4.py`) | **tous `complete`**, en 10 à 35 s : `dbt` (seed, run, test ; résultats relus), `spark` en mode local (`GRAAL_RUN_RESULTS` relu), `flink` en mode local (sonde aux valeurs hostiles restées inertes), `python` à bibliothèque S3 avec identifiants par le coffre (acte 4, 8 Parquet écrits). Flink sans `number_task_managers` : avec 3 TaskManagers (mode standalone, lot L04), le run demande 5 vCPU et l'API le refuse en 400 `QUOTA_EXCEEDED` (plafond 4), comme attendu | — |
| seed (`dev/seed/seed.py`) | `energie-demo` 14 ok, `graal-admin` (mode essai) 15 ok. Il a d'abord fallu corriger le seed lui-même, indépendamment du binaire : #699, données ODRÉ 2025-2026 avec `eolien` en texte | — |
| smoke de dev | **17 ok, 0 rouge** : A1 à A11 et S1. A8 avec le moteur low-code lancé sur l'hôte, A10 sur le projet du mode essai | — |
| galerie et actions low-code, 6 opérations (`tools/native/galerie-natif.sh`) | liste, versions, métadonnée, rendu 201 ; actions `verify` 200 et `code` 200 (archive zip du moteur réel) | JVM : mêmes codes, mêmes tailles de corps |

**Banc élargi (2026-11-08, soir, tours 30 à 34 ; binaire final : 576 Mo, `native-image` 8 min 31 à 18 min 53 selon la charge, 23-25,6 Go de RSS).** Même pile à soi, et :
- un second cluster jetable `graal-build` (registre authentifié, index PyPI) ;
- le binaire DÉPLOYÉ DANS le cluster pour ce que graal-api joint par le DNS des Services (noyaux, endpoints, entrepôts
  gérés, MLflow) : image de banc `debian:trixie` + binaire, uid 10001, rootfs figé, Service `graal-api-svc` ;
- le banc edge `dev/devices/edge-bench/e2e.sh`, dans une copie qui lance l'image native au lieu du jar.

Cinq manques du natif, chacun absent du chemin de l'agent de traçage, et chacun levé et prouvé :

| Tour | Rouge du binaire | Cause | Levée |
|---|---|---|---|
| 30 | `POST /jobs` planifié (cron, backfill) → 500 | `@JsonSerialize(using = ZoneIdSerializer.class)` d'un mixin : Jackson instancie la classe NOMMÉE par réflexion | `BoundTypesReflectionHints#jacksonHandlerTypes` : constructeurs de chaque classe nommée par `@JsonSerialize`/`@JsonDeserialize` d'un type de graal (classe, champs, méthodes) |
| 30 | `UnsupportedFeatureError: Support for Arena.ofShared is not active` (fil vert.x) | Netty 4.2 (`CleanerJava25`) libère ses tampons directs par une Arena PARTAGÉE | `-H:+SharedArenaSupport` (`build-native.sh`) |
| 31-32 | écriture SAS vers Iceberg : `Cannot initialize FileIO … S3FileIO`, puis `Cannot construct instance of CreateNamespaceRequest` | la façade REST Iceberg instancie FileIO, clients AWS et rapporteurs PAR LEUR NOM ; son mapper lie requêtes et réponses par leurs CHAMPS | paquets `org.apache.iceberg.{aws,io,metrics}` (constructeurs, méthodes) et `org.apache.iceberg.rest` (liaison Jackson) ; ressource `iceberg-build.properties` |
| 33 | `ClassNotFoundException: com.github.benmanes.caffeine.cache.SI` (cache de schémas d'Iceberg) ; puis `Missing GenericPartitionFieldSummary(StructType)` à la relecture des manifestes | Caffeine 3.2 charge ses classes générées par leur nom (le dépôt de métadonnées s'arrête à 3.1.8) ; `InternalReader` d'Iceberg instancie ses `StructLike` par `DynConstructors` | paquet `com.github.benmanes.caffeine.cache` (constructeurs, champs) ; constructeurs de chaque `StructLike` concret de `org.apache.iceberg` |
| 34 | edge : clé de signature « unreadable PEM », mode agent coupé, `POST /enrollments` → 400 | le fournisseur BouncyCastle enregistre ses algorithmes par NOM (`…$Mappings`, SPI) ; rien pour bcprov 1.86 dans le dépôt de métadonnées | paquets `org.bouncycastle.jcajce.provider.{asymmetric,digest,drbg,util}` (constructeurs) |

Ce que le binaire a ensuite passé, avec la référence JVM quand un rouge le demandait :

| Domaine | Résultat sur le binaire |
|---|---|
| types de run | **dask, ray** (mode local), **flink-standalone, beam, beam-flink, spring-batch, spring-cloud-data-flow, akka-data-pipeline, pulsar, apachehadoop, apachemapreduce, hive, docker** : `complete` (`dev/smoke/types-jvm-flux/runs.py`) ; **sqoop-eval, sqoop-import, lowcode-java, lowcode-flink** `complete` une fois le script de preuve corrigé, ses trois dérives identiques sur la JVM (#718) ; **démo Hadoop** (sqoop vers `s3a`, MapReduce `regions`) ; **sas** (6 programmes : simple, S3, Iceberg par la façade REST, LIBNAME PostgreSQL, erreur et hors périmètre attendus) et **yarn** (pont, client Hadoop 3.4.3, wordcount) ; **constructions d'image** (image construite, poussée, puis un job SUR elle) |
| orchestration | les 10 scénarios d'`orchestration/scenarios.py` : `complets`, `externes`, `spark`, `workflow`, `cron` (coupure de l'API, rattrapage), `backfill`, `triggers`, `alertes`, `restart` (workflow coupé repris), `replicas` (deux binaires sur la même base) |
| dans le cluster | **MLflow** (run, proxy, registre de modèles), **notebook** et **session interactive** (espace de travail, noyau joint par son Service), **serving** (endpoint, prédiction, garde 401, arrêt 503), **entrepôt PostgreSQL géré** (infrastructure privée et fiable, `running` en 26 s, requête par l'API en TLS épinglé) |
| non-régression | sur le binaire final : smoke de dev **17/0**, seeds 15 et 14 ok, `kubernetes-native.sh` 0 rouge |
| edge | **`e2e.sh` entier vert** sur le binaire du tour 34 (P, 0 à 8) : file AMQP du chart, site isolé derrière squid, enrôlement par l'agent, clés signées vérifiées, run python livré puis `complete`, annulation, coupure de 60 s (run gardé en file puis livré, run échu `RUN_EXPIRED`), service continu, isolement entre devices, commande falsifiée rejetée, port interne caché, refus nommés |

Rouges qui ne sont pas du natif, identiques sur la JVM, chacun signalé :
- lowcode-beam : l'image `beam-python` n'a pas `pandas`, et veut installer `s3fs` au lancement (NetworkPolicy). Levé :
  pandas par #701 (image cbdf5342, déjà sur dev et prod), défaut d'`application.yml` et script de preuve alignés sur
  cbdf5342, `s3fs` retiré du `requirements.txt` généré pour Beam (2026-11-09) ;
- la commande d'un job `bash` indentée par le gabarit cassait tout heredoc (#718) ;
- le catalogue Iceberg de la façade n'est jamais créé par graal-api (`jdbc.init-catalog-tables=false`) : en cluster, par
  l'init-container de Trino ; sur un banc, à créer comme `types-plateforme-k3s.sh`.

Bancs : des réglages que la pile de dev pose d'ordinaire manquaient (`GRAAL_ICEBERG_RUN_TOKEN_KEY`,
`GRAAL_PLATFORM_WORKSPACE_PROXY_COOKIE_SECRET`, images épinglées par digest), et des scripts de preuve étaient en retard
sur le code (session sans propriétaire, journaux d'endpoint en objet, `executed` = 3). La résolution des noms de
conteneurs depuis WSL passe par `HOSTALIASES` de la glibc (alias → `host.docker.internal`).

**Non vérifié** :
- tout chemin ni joué par l'agent, ni tracé par `trace-run.sh`, ni couvert par un paquet déclaré : à rejouer après tout
  ajout de route authentifiée. Les cinq manques ci-dessus en sont la preuve : aucun n'aurait été vu sans le banc.

Image native livrable : aucune, le binaire reste un diagnostic.

**Suite du 2026-11-09 (binaire 8, `main` 76e96a7f + correctif beam ; `native-image` 15 min 55, 616 Mo).** Rebâti après
37 commits, dont les routes Kerberos de KG2b et KG2c, et rejoué sur une pile à soi et un cluster jetable neufs :
- **`dlt`** (`tools/native/dlt-natif.sh`) : **12/12**. Le dépôt de preuve est PUBLIC et sans publication de notre part :
  `dlt-hub/dlt` au tag de la version de l'image dlt (1.29.1), fichier `fruitshop_pipeline.py`, un pipeline hors ligne vers
  DuckDB livré avec dlt (`python_path: docs`, sinon le `dlt` des SOURCES du dépôt masque celui de l'image). Connexion
  `http` vers `https://github.com` ÉPINGLÉE (`address`) : sans Cilium, une connexion par FQDN répond 501
  `run-egress/fqdn`. Clone de l'init-container `git-clone`, run `complete` en 18 s, `GRAAL_RUN_RESULTS` exact (4 tables,
  122 lignes, table enfant `inventory_categories` comprise), `dlt.rows_loaded` = 122, rapport de 12 étapes, journal ;
- non-régression : `kubernetes-native.sh` 0 rouge, smoke de dev **15/0** (`--sans-k3d`, seed non joué sur ce banc).

**Suite du 2026-11-09, soir (binaire 10, `main` 5a506f1c + métadonnées MinIO ; 617 Mo).** Rejoué après KG3 (#763) et
Beam Python (#766), sur une pile à soi et un cluster jetable neufs : `kubernetes-native.sh` 11 verts, `dlt-natif.sh` 12,
`kerberos-natif.sh` **12** (nouveau : KDC géré `running`, cycle de vie d'une confiance « in »), smoke de dev **15/0**,
seed 14 verts (`--check` compris), low-code `beam` et Beam Python sur FlinkRunner `complete` (17 mots, TaskManager
`flink-beam`, 0 redémarrage). Prêt en 1,04 s.
Un vrai manque trouvé par le banc, invisible du traceur : les réponses XML du client MinIO n'avaient de métadonnées que
pour `ErrorResponse` et `ElementLabel`. `XmlParserException` (`TextLabel.<init>`) à la suppression d'un locataire, avalée
en avertissement : « les buckets restent à nettoyer à la main ». Les 128 classes `io.minio.messages.*` et les six autres
libellés de Simple XML sont déclarés dans `metadata/authenticated` : 0 exception au passage suivant.

Deux erreurs du script de preuve en route, pas du binaire : `repository` exige `"type": "git"` (`GitLibrary` est
polymorphe : 400 `MALFORMED_BODY` sinon), et les routes `…/measures` et `…/report` se lisent en `application/json`.

## Preuves (lot 1, 2026-11-04)

- `FeatureFlagsContractTest` : **61/0**. Les 15 drapeaux REST donnent exactement l'observation d'avant (501 et
  `operationId`), cette fois par la porte : 32 lignes « routeur … neutralisé » au journal.
- `RuntimeFlagOwnershipTest` : l'attribution par paquet est **identique** à l'analyse exacte pour tous les routeurs
  des drapeaux REST.
- `AotFrozenConditionsTest` : nouveau cliquet, **80 → 65** conditions figées.
- `GraalApplicationContextTest` 15/0, `OpenApiContractCoverageTest` 2/0, `ModularityTest` 3/0,
  `HexagonalArchitectureTest` 2/0. `BeanDefinitionInventoryTest` : une définition de plus (`RuntimeFlagGate`).
- **En mode AOT réel** : `SpringApplicationAotProcessor` au build avec les drapeaux par défaut (805 sources, qui
  compilent), puis `java -Dspring.aot.enabled=true` (« Starting AOT-processed GraalApplication ») :
  - `/api/v1/docs` → **200** avec le drapeau par défaut ;
  - `/api/v1/docs` → **501** avec `--graal.system.api-docs.enabled=false` posé au démarrage seulement.

  Avant ce lot, la configuration aurait été gravée au build et le drapeau sans effet.
- `verify` complet (base neuve, réglages du sidecar de la CI) : surefire 2 983 tests. Deux rouges sur ce passage :
  `DisabledModulePortsTest#theFlagsAreReadFromTheModules`, qui comptait 53 drapeaux CONDITIONNELS — attendu, il compte
  désormais les deux régimes et refuse un drapeau dans les deux, vert — et `HiveMetastoreProbeTest`, Docker absent à
  cet instant, vert rejoué seul. Gardes 433/0, failsafe 94/0.

## Preuves (lot 2, 2026-11-05)

- `RuntimeFlagGateTest` 6/0 (filtre qui passe la main, table vide, port seul → 501 avec le nom de la fonction, port
  avec un autre adaptateur → délégation, port sous type concret → arrêt nommé, autre bean gardé).
- `MlflowProxyCutAtStartupContextTest` 3/0 (vrai contexte, `graal.mlflow.url` posé, drapeau coupé au démarrage) : une
  expérience créée et relue par l'API passe par PostgreSQL et **aucune requête** n'atteint le serveur MLflow ;
  `GET /api/v1/models` → 501 `system.mlflow-proxy` ; `/mlflow/**` → 501.
- `RuntimeFlagCoverageTest` 2/0 (18 drapeaux, 0 bean hors case) ; `RuntimeFlagOwnershipTest` 2/0.
- `AotFrozenConditionsTest` : 60. `DisabledModulePortsTest` 7/0 (au moins 18 drapeaux à l'exécution).
- `GraalApplicationContextTest` 15/0, `OutOfContractRoutesContextTest` 2/0, `MlflowProxyContextTest` 4/0,
  `ModelRegistryContextTest` 3/0, `MlflowExperimentsContextTest` 4/0, `BeanDefinitionInventoryTest` vert.
- `gardes` **445/0** (dont `FeatureFlagsContractTest` **61/0** : `websocket`, `mlflow-proxy`, `workspace-proxy` et la
  cascade `shared.kubernetes-core` donnent l'observation d'avant, 501), failsafe **94/0**. Surefire hors gardes :
  `BeanDefinitionInventoryTest` régénéré (+3 : les routes de `DisabledRoutes`, toujours définies) ; restent rouges sur
  ce poste, sans lien avec le lot : trois tests Testcontainers dont l'image ne se tire pas (Keycloak, db2, mysql), et
  `DbtLineageTest` (#582), dont le contrôle préalable cherche Jinja2 en mode normal alors que le gabarit lance Python
  en mode isolé — Jinja2 n'est installé ici que dans le site de l'utilisateur.
- **En mode AOT réel** (`SpringApplicationAotProcessor` avec les drapeaux par défaut, 810 sources compilées, dont
  `WebSocketConfig`, `MlflowStoreConfig` et `WorkspaceProxyConfig`), drapeaux posés au démarrage seulement :
  - défaut : `GET /push?token=x` → **400** (le filtre de poignée de main refuse un jeton dans l'URL) ;
  - `--graal.notification.websocket.enabled=false` → **401** (filtre et table neutralisés, la chaîne de sécurité
    répond) ; journal : « filtre web pushHandshakeFilter neutralisé », « table de routage handlerMapping neutralisé » ;
  - `--graal.system.mlflow-proxy.enabled=false --graal.system.workspace-proxy.enabled=false` : routeur, filtre et port
    (`mlflowModelRegistryAdapter`) de MLflow, filtre du relais des espaces neutralisés.
  - **Constat** : l'adaptateur d'expériences de MLflow est ABSENT du code généré — sa condition
    `@ConditionalOnExpression(graal.mlflow.url)` a été évaluée au build, URL vide. C'est l'une des deux conditions
    figées que le cliquet élargi a inscrites ; elle relève du lot 3.

## Preuves (lots 3 à 6, 2026-11-05)

- `FeatureFlagsContractTest` **61/0** : les mêmes observations qu'avant, drapeau par drapeau, ET la configuration d'un
  drapeau coupé absente du contexte. `RuntimeFlagDecisionsContextTest` 2/0 (et rouge, comme attendu, quand
  `shared.jdbc-core` est passé à l'essai en `@RuntimeFlag`). `RuntimeFlagGateTest` 7/0, `DisabledModulePortsTest` 7/0,
  `AotFrozenConditionsTest` (4), `MlflowProxyCutAtStartupContextTest` 3/0, `EdgeContextTest` 7/0.
- `verify` complet (base neuve) : **gardes 445/0, failsafe 94/0** ; surefire 3 056 tests, rouges seulement
  `BeanDefinitionInventoryTest` (régénéré : `+StripeProperties`, le porteur de propriétés que
  `@EnableConfigurationProperties` de `StripeConfiguration` enregistre, inerte quand Stripe n'est pas configuré) et cinq
  tests Testcontainers dont l'image ne se tire pas depuis la session (db2, mysql, mariadb, sqlserver, Keycloak).
- **Mode AOT réel** (`SpringApplicationAotProcessor`, 815 sources compilées, index de 628 définitions, 298 indices de
  proxy), drapeaux posés au démarrage seulement : défaut → index lu, 25 définitions retirées (bouchons, edge, Stripe…),
  `/api/v1/docs` 200 ; `--graal.billing.domain.enabled=false` → 45 retirées, 11 ports en 501 ;
  `--graal.edge.enabled=true` → l'AMQP de l'edge est armée (22 lignes AMQP au journal, faute de broker).
- **JVM** (`java -jar`) : la porte coûte 16 ms avec les drapeaux par défaut, 714 ms avec `billing.domain` coupé
  (démarrage 11,9 s → 13,9 s sur ce poste) ; aucun drapeau de module n'est coupé dans `deploy/graal/values*.yaml`.

## Conséquences

- **Un seul graphe pour tous les déploiements** : le binaire AOT (et demain natif) contient toutes les configurations ;
  le chart décide au démarrage, comme sur la JVM. `EdgeAmqpConfiguration`, absente du code généré le 2026-11-03, y est.
- **Règle pour la suite** : un drapeau de module se pose en `@RuntimeFlag`, une condition hors module en
  `@RuntimeCondition`, un bouchon écrit à la main en `@RuntimeFlagFallback`. Toute autre condition sur propriété fait
  échouer `AotFrozenConditionsTest` ; la figer demande une ligne motivée dans l'inventaire. Une définition décidée au
  démarrage ne doit être regardée par AUCUNE condition sur bean ni `dependsOn` (`RuntimeFlagDecisionsContextTest`).
- Le contrat de coupure est inchangé : `FeatureFlagsContractTest` 61/0, mêmes observations qu'avant, et il contrôle de
  nouveau que la configuration d'un drapeau coupé est ABSENTE du contexte (les lots 1-2 l'en dispensaient).
- `RuntimeFlagCoverageTest` et `RuntimeFlagOwnershipTest` (lots 1-2) sont retirés avec le mécanisme qu'ils gardaient.
- Coût : 16 ms au démarrage JVM avec les drapeaux par défaut ; 0,7 s si un drapeau est coupé ; rien en mode AOT
  (l'index est lu). **Remesuré le 2026-11-08 (dette 4a, fermée)** :
  - la porte annonce 0,5-0,9 s quand un drapeau est coupé, mais le démarrage COMPLET n'en est pas allongé :
    17,6-19,0 s drapeau coupé, contre 17,8-18,7 s avec les drapeaux par défaut (`spring.context.exit=onRefresh`,
    4 CPU, 3 passages chacun). L'analyse charge des classes que le contexte charge de toute façon ;
  - une analyse réduite aux drapeaux coupés (un seul passage pour les drapeaux actifs) a été essayée. Elle rendait les
    mêmes décisions sur les 4 drapeaux mesurés, mais sans gain mesurable : elle a été retirée ;
  - aucun déploiement ne coupe de drapeau.

## Ce qui ferait changer d'avis

- Un besoin de couper une fonction **à chaud**, sans redémarrage : la porte lirait alors le drapeau à chaque
  requête. C'est possible sans changer de principe, au prix d'une lecture par requête.
- La décision de livrer un binaire natif **par profil de drapeaux** plutôt qu'un seul : la porte deviendrait inutile.
  Cette voie est moins chère en code et plus chère en exploitation (une image par client).
- Un besoin de couper le socle (`shared.*` retirés au lot 6) : ce ne serait plus un drapeau de module mais un autre
  produit ; et `R2dbcConfiguration` restera observée par l'auto-configuration R2DBC de Boot.
