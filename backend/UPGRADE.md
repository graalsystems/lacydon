# backend/UPGRADE.md — montée S1 : Spring Boot 4.1.1 et Java 25

Suite de [`IMPORT.md`](IMPORT.md) (S0, import du legacy). Décision : [`../docs/adr/0008-boot-4-java-25.md`](../docs/adr/0008-boot-4-java-25.md).

> **Note du chantier C6 (2026-09-27).** Le starter Feign de Spring Cloud, les 9 modules `clients/*`
> et les `remote-*` ont été supprimés : les appels HTTP du monolithe vers lui-même sont remplacés par
> des ponts en mémoire (`graal.systems.app.bridge`). Ce document garde l'état du S1 ; l'artefact et
> son paquet n'y sont plus écrits en toutes lettres, pour que la garde du C6
> (`git grep` des jetons Feign sous `backend/` = 0) ne compte que du code vivant.

Le plan de relance gardait Boot 2.6.2 / Java 17 en disant « Boot 3 est bloqué par les forks R2DBC
et le mode preview ». Le mode preview était déjà parti au S0. Les forks R2DBC ont été instruits en
premier : **deux sur trois étaient du code mort ou corrigé en amont**, le troisième n'a jamais été
un correctif de bug. Le verrou n'existait pas. Détail fork par fork dans l'ADR.

## 1. Avant / après

| Élément | S0 | S1 | Note |
|---|---|---|---|
| Java | 17 (`source`/`target`) | **25** (`maven.compiler.release`) | `--illegal-access=permit` retiré de surefire et failsafe : l'option a été **supprimée** du JDK 22, la JVM 25 refuse de démarrer avec |
| Spring Boot | 2.6.2 | **4.1.1** | Spring Framework 7.0.9, Spring Data 2026.0.1 |
| Spring Cloud | 2021.0.0 | **2025.1.3** | le starter Feign de Spring Cloud 5.0.3 est publié contre Boot **4.0.8**, pas 4.1.x — combinaison non couverte par le train Spring Cloud (starter supprimé au C6) |
| Jackson | 2.11.4 | **3.1.5** (via le BOM Boot) | `tools.jackson.*`. `com.fasterxml.jackson.annotation` ne bouge pas |
| Keycloak admin client | 18.0.2 | **26.0.12** | cohérent avec le Keycloak 26.7.4 de `dev/compose.yaml` |
| fabric8 kubernetes-client | 6.8.0 | **8.0.0** | double majeure |
| Liquibase | 4.6.2 | **5.0.4** | majeure ; `drop-first: false` partout, inchangé |
| AWS SDK v2 | 2.17.233 | **2.55.4** | |
| MapStruct | 1.4.2.Final | **1.6.3** | |
| Lombok | 1.18.36 | **1.18.48** | |
| slf4j | 1.7.30 (pin) | **2.0.18** (BOM Boot) | pin retiré |
| r2dbc-postgresql | 1.0.1 (pin) | **1.1.2** (BOM Boot) | pin retiré ; c'est ce pin qui avait créé les forks `DefaultDatabaseClient` |
| protobuf | 3.7.1 / compat 2.5.0 | **retiré** | plus aucun module ne l'utilise depuis le retrait SAS/Thrift au S0 |
| antlr4 | 4.7.2 | **retiré** | idem |
| Elasticsearch | 8.5.1 | **retiré** | `search/` n'a pas été importé |
| `org.zalando:jackson-datatype-money` | 1.3.0 | **`tools.jackson.datatype:jackson-datatype-javax-money`** | module officiel Jackson 3 |
| HttpComponents | géré par le BOM Boot 2.6 | **4.5.14, épinglé à la main** | Boot 4 ne gère plus HttpComponents 4.x (il gère httpclient5). 4.x est en fin de vie : **à reprendre au S2** |
| okhttp | 4.9.3 | **4.12.0** (et non 5.x) | **Piège** : en 5.x, `com.squareup.okhttp3:okhttp` est un artefact de métadonnées Kotlin Multiplatform — le jar publié fait **754 octets** et ne contient aucune classe. Gradle redirige vers `okhttp-jvm` par les métadonnées de module ; **Maven ne les lit pas**. Et `io.minio:minio` 8.5.9 est bâti contre 4.12.0 |
| Maven (wrapper) | 3.8.4 | **3.9.11** | `wrapperUrl` ajouté, il manquait |
| Plugins Maven | compiler 3.8.1, surefire 2.22.1, failsafe 3.0.0-M5, enforcer 1.4.1… | 3.16.0 / 3.6.0 / 3.6.0 / 3.6.3 | `pl.project13.maven:git-commit-id-plugin` 2.2.6 → `io.github.git-commit-id:git-commit-id-maven-plugin` 10.0.1 |

## 2. Les cinq ruptures qui coûtent, et ce qu'elles ont coûté

### 2.1 Boot 4 a éclaté `spring-boot-autoconfigure`

`org.springframework.boot.autoconfigure.<tech>` devient `org.springframework.boot.<tech>.autoconfigure`,
dans un artefact `spring-boot-<tech>` distinct. Correspondance établie en lisant les jars 4.1.1,
pas de mémoire :

| Avant | Après |
|---|---|
| `…autoconfigure.r2dbc.R2dbcProperties` | `org.springframework.boot.r2dbc.autoconfigure.R2dbcProperties` |
| `…autoconfigure.r2dbc.ConnectionFactoryBuilder` | `org.springframework.boot.r2dbc.ConnectionFactoryBuilder` (**sans** `autoconfigure`) |
| `…autoconfigure.jdbc.*`, `.liquibase.*`, `.jackson.*`, `.freemarker.*`, `.gson.*`, `.mail.*`, `.groovy.template.*` | `org.springframework.boot.<tech>.autoconfigure.*` |
| `…autoconfigure.http.HttpMessageConverters` | `org.springframework.boot.http.converter.autoconfigure.HttpMessageConverters` |
| `…autoconfigure.security.servlet.{Security,UserDetailsService}AutoConfiguration` | `org.springframework.boot.security.autoconfigure.*` (le segment `servlet` disparaît) |
| `…autoconfigure.web.reactive.error.AbstractErrorWebExceptionHandler` | `org.springframework.boot.webflux.autoconfigure.error.*` |
| `…autoconfigure.web.servlet.WebMvcAutoConfiguration` | `org.springframework.boot.webmvc.autoconfigure.*` |
| `…web.embedded.netty.NettyServerCustomizer` | `org.springframework.boot.reactor.netty.NettyServerCustomizer` |

Inchangés : `.condition.*`, `.admin.*`, `.jmx.*`, `.task.*`, `web.WebProperties`,
`SpringBootApplication`, `AutoConfigureBefore`, `ImportAutoConfiguration`.

Disparus sans remplaçant applicable ici : `MultipartAutoConfiguration` et
`WebSocketServletAutoConfiguration`, retirés des listes `exclude` des `@SpringBootApplication`
(20 occurrences). C'étaient des exclusions défensives de la pile **servlet** dans une application
**WebFlux** : sans objet.

### 2.2 `spring.factories` n'est plus lu

`AutoConfigurationImportSelector` de Boot 4.1.1 ne lit **que**
`META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`. Un
`spring.factories` portant `EnableAutoConfiguration=` est ignoré **sans avertissement** : les 96
configurations auraient disparu en silence. Conversion faite, inventaire dans
[`FLAGS.md`](FLAGS.md).

### 2.3 Jackson 3 : `ObjectMapper` est immuable

Plus de `registerModule()`, `addMixIn()`, `enable(MapperFeature…)` ni `registerSubtypes()` sur le
mapper — tout est passé sur `MapperBuilder`. Les 9 `JacksonConfiguration` mutaient le bean
`ObjectMapper` partagé dans un `@PostConstruct` : ce point d'entrée n'existe plus. Ils exposent
maintenant un `JsonMapperBuilderCustomizer` (point d'extension de Boot 4). Les 10
`XxxJacksonConfigurer` passent de `configure(ObjectMapper)` à `configure(MapperBuilder<?, ?>)`.

Autres renommages : `SerializerProvider` → `SerializationContext`, `JsonSerializer` →
`ValueSerializer`, `JsonDeserializer` → `ValueDeserializer`, `JsonProcessingException` →
`JacksonException` (**non vérifiée**), `JsonMappingException` → `DatabindException`,
`Module` → `JacksonModule`. Les modules `jackson-datatype-jsr310` et `-jdk8` sont absorbés par
`jackson-databind` 3 : 134 blocs `<dependency>` retirés.

Conséquence en cascade : partout où un `catch (IOException)` entourait un appel Jackson, le `catch`
devient une erreur de compilation (« exception is never thrown »), et un `throws IOException` sur un
`serialize`/`deserialize` redéfini devient illégal.

### 2.4 `spring-security-oauth2` n'existe plus

Les 9 modules `clients/*` s'appuyaient sur `OAuth2FeignRequestInterceptor`, `OAuth2ClientContext` et
`ClientCredentialsResourceDetails` — le projet `spring-security-oauth2` est mort depuis 2019, et
le starter Feign de Spring Cloud 5.0.3 ne publie plus que `OAuth2AccessTokenInterceptor`.

### 2.5 `azure-spring-boot 2.3.5` bloquait la montée

`shared/kubernetes-core` tirait les SDK Azure et GCP pour les modes `gke`/`aks` de
`DefaultKubernetesClientFactory`, alors que tous les modules `aws-*`/`azure-*`/`gcp-*` avaient été
retirés au S0. `azure-spring-boot 2.3.5` est un artefact de l'ère Boot 2.3. `IMPORT.md` §5.3 le
donnait déjà à couper au S2 ; c'est devenu maintenant.

### 2.6 Autres ruptures relevées au passage

| Sujet | Rupture | Ce qu'on a fait |
|---|---|---|
| `org.springframework:spring-jcl` | **N'existe plus** en Spring Framework 7 (dernière version publiée : 6.2.19). `spring-core` dépend maintenant du vrai `commons-logging`, qui entre en collision de paquet avec `org.slf4j:jcl-over-slf4j`, déclaré dans 12 poms | Exclusion de `commons-logging:commons-logging` posée **une seule fois**, sur `spring-core`, dans le `dependencyManagement` racine. Les 36 exclusions de `spring-jcl` disséminées dans les poms sont devenues inertes : sans effet, pas nuisibles, laissées en place |
| Préfixe `feign.*` | N'existe plus dans le starter Feign de Spring Cloud 5.x. Les groupes passent sous le préfixe `spring.cloud.` propre au starter (`client`, `httpclient`, `oauth2`, `encoder`, `compression.request`). **Sans migration, les délais configurés sont ignorés en silence** | 11 `.yml` serveur migrés. Piège : ajouter un nouveau bloc `spring:` crée une **clé dupliquée dans le même document YAML** et SnakeYAML refuse de charger — il faut fusionner dans le bloc `spring:` déjà présent, ce qui préserve aussi le rattachement au profil |
| Codecs JSON de WebFlux | `Jackson2JsonEncoder`/`Decoder` sont les codecs **Jackson 2**. En Spring 7 les codecs Jackson 3 sont `JacksonJsonEncoder`/`Decoder` et prennent un `JsonMapper` ; le configurateur passe de `jackson2JsonEncoder(...)` à `jacksonJsonEncoder(...)` | fait dans `admin-rest-api`, `data-rest-api`, `wrapper-mlflow` ; `Jackson2ObjectMapperBuilder.serializerByType` devient un `SimpleModule` passé à `JsonMapper.builder()` |
| `org.springframework.security.crypto.codec.Hex` | Supprimé de Spring Security 7 | `java.util.HexFormat`, même sortie |
| `HttpHeaders` | N'implémente plus `MultiValueMap` en Spring 7 : `containsKey(Object)` a disparu | `containsHeader(String)` |
| `MockBean` | N'existe plus dans `spring-boot-test` 4.1.1 | `org.springframework.test.context.bean.override.mockito.MockitoBean` |
| `ResponseEntity.getStatusCodeValue()` | Supprimé en Spring 6/7 | `getStatusCode().value()` |
| `org.jetbrains.annotations.NotNull` | Arrivait transitivement par `kotlin-stdlib` via okhttp 4 ; okhttp 5 ne le tire plus | annotations purement indicatives, retirées |
| `ResteasyClientBuilder` | Classe **abstraite** depuis RESTEasy 4 : `new ResteasyClientBuilder()` ne compile plus | cast de `ClientBuilder.newBuilder()`, résolu par `ServiceLoader` |
| `ConnectionFactoryBuilder.of(R2dbcProperties, Supplier)` | N'existe plus ; l'assemblage depuis les propriétés est passé dans une classe de visibilité paquet | `withUrl(...)` + `username`/`password` |
| `LiquibaseProperties` | `getContexts()` et `getLabelFilter()` renvoient des `List<String>` ; `setLabels` → `setLabelFilter` ; `LiquibaseAutoConfiguration.LiquibaseConfiguration` est en visibilité paquet | `ProtectedLiquibaseConfiguration` recalé, garde-fou `drop-first` intact |

## 2 bis. Les cinq forks de ce dépôt, et leur verdict

Le plan n'en connaissait que trois. Il y en a cinq. Tous ont été instruits de la même façon :
diff insensible à l'indentation contre la source d'origine de la version employée, puis contre la
version cible.

| Fork | Écart réel | Verdict |
|---|---|---|
| `org.springframework.r2dbc.core.DefaultDatabaseClient` (563 l.) | **1 ligne** (`summingInt` → `summingLong`) | **supprimable** — corrigé en amont depuis Spring Framework 6.0 |
| `org.springframework.data.r2dbc.core.DefaultDatabaseClient` (1 709 l.) | **la même ligne** | **supprimable** — et la classe forkée n'existe plus du tout en `spring-data-r2dbc` 4.1.1 ; elle était déjà morte chez nous |
| `io.r2dbc.postgresql.codec.InstantCodec` | `TIMESTAMP` au lieu de `TIMESTAMPTZ` | **toujours nécessaire** — mais ce n'est pas un correctif de bug, c'est un alignement sur le schéma. Réexprimé en `GraalInstantCodec` + `CodecRegistrar` : plus de masquage de classpath |
| `org.zalando.jackson.datatype.money.*` (3 classes) | support de `@JsonUnwrapped`, absent de zalando 1.3.0 | **supprimable** — ce support existe **verbatim** en amont dans `tools.jackson.datatype.javax.money.MonetaryAmountSerializer` 3.1.5 |
| `CustomSpringEncoder` (copie du paquet `support` du starter Feign de Spring Cloud) | **aucun** : token pour token identique à l'amont 3.1.0, une fois neutralisés un `@SuppressWarnings` et un nom qualifié | **supprimable** — quelqu'un a copié la classe pour déboguer le multipart et n'a jamais rien changé |

Un sixième est en cours d'instruction : `com.github.fge.jsonpatch.ReplaceOperation`.

## 3. Vérification

- `gitleaks` : **0**. Attention à l'invocation — `gitleaks dir backend` cherche sa configuration
  dans `backend/.gitleaks.toml` et ne la trouve pas, ce qui produit 7 faux positifs déjà
  allowlistés. Les deux commandes justes sont `gitleaks dir . --redact --no-banner` depuis la racine
  (celle du `CLAUDE.md`) ou `gitleaks dir backend -c .gitleaks.toml --redact --no-banner`.
### Les chiffres, et comment ils ont été obtenus

`./mvnw -T1C clean -DskipTests package` : **BUILD SUCCESS**, 133 modules.
`./mvnw -T1C clean verify` : **BUILD SUCCESS** — ce qui ne veut rien dire, `testFailureIgnore=true`
est hérité du legacy et un test rouge ne fait pas échouer le build. Les chiffres qui comptent :

| | S0 (tag `pre-collapse`, JDK 17) | S1 (JDK 25, Boot 4.1.1) |
|---|---|---|
| Classes de test | 65 | 69 |
| Tests | 254 | **269** |
| Échecs | 56 | 60 |
| Erreurs | 45 | 62 |
| **Rouges** | **101** | **122** |

La référence S0 n'a pas été reprise du `IMPORT.md` : elle a été **remesurée**, en créant un worktree
détaché sur le tag `pre-collapse` et en y relançant `verify` sous JDK 17. Elle reproduit exactement
les chiffres du S0 (65 / 254 / 56 / 45), ce qui rend la comparaison légitime.

Le diff **test par test** entre les deux jeux de rapports surefire donne la réponse précise :

| | |
|---|---|
| Tests présents dans les deux | 248 |
| **Régressions (vert au S0 → rouge au S1)** | **22** |
| Réparations (rouge au S0 → vert au S1) | 0 |
| Tests ajoutés au S1 | 15, **tous verts** (`JsonUtilsTests`, `ForkedClassesWinTest`) |
| Tests disparus | 0 |

Les 22 régressions, par cause :

| Cause | Nb | Classes |
|---|---|---|
| Contexte WebFlux de test qui ne démarre plus (suite de la bascule `@AutoConfigureWebTestClient`, classes que le balayage n'a pas atteintes) | 15 | `CodeHandlerTests`, `CodeManagerTests`, `DeviceHandlerTests`, `InfrastructureHandlerTests`, `RunHandlerTests`, `ExperimentHandlerTests` (wrapper-mlflow) |
| **Différences de sérialisation Jackson 3** : inclusion des valeurs vides et des `null` | 5 | `billing JsonTests` (`sub_total`, horodatage d'essai), `clients/system JsonTests` (`on_success` : `[]` là où Jackson 2 écrivait `null`), `EnvHandlerTests` (`$.metadata` présent alors qu'il devait être absent) |
| Non encore diagnostiquées | 2 | `DatawarehouseHandlerTests.findDataWarehouses_json` (500), `InvoiceHandlerTests.downloadInvoice` (timeout), `SecurityConfigurationTests.test` |

La deuxième famille est la plus intéressante : **Jackson 3 n'a pas les mêmes règles d'inclusion par
défaut que Jackson 2**. C'est un vrai changement de contrat sur le fil, pas un défaut de test. Il
faut le trancher avant de brancher le front.

### Vers un `verify` honnête

`testFailureIgnore=true` rend le code de sortie muet : personne ne peut casser le build en cassant
un test. Proposition, **sans l'imposer**, en trois temps :

1. **maintenant** — figer le compte. Un contrôle qui échoue si le nombre de rouges dépasse la valeur
   consignée : la dette cesse de grandir, sans bloquer le S2 ;
2. **S2** — les 11 rouges « PostgreSQL requis » et les ~6 « service externe » deviennent verts avec
   Testcontainers (Postgres 16, Keycloak 26, SeaweedFS), ce que le plan prévoit déjà ;
3. **quand le compte atteint zéro** — retirer `testFailureIgnore` du pom racine. Pas avant : le
   retirer aujourd'hui rendrait le build rouge en permanence, et un build toujours rouge ne se lit
   plus.

## 3 bis. Ce qui reste volontairement en Jackson 2

Boot 4.1.1 importe **deux** BOM Jackson : `tools.jackson:jackson-bom` 3.1.5 **et**
`com.fasterxml.jackson:jackson-bom` 2.21.5. La cohabitation n'est pas un accident, elle est prévue
— et Spring publie même un artefact `spring-boot-jackson2`. Trois coins du backend en dépendent :

| Coin | Pourquoi | Conséquence |
|---|---|---|
| **JSON Patch** (`com.github.java-json-tools:json-patch` 1.12) | RFC 6902. Bibliothèque figée depuis 2020, **aucune version ne supporte Jackson 3**, sous aucun des deux groupId. `JsonPatch.fromJson`/`apply` prennent et rendent des `com.fasterxml.jackson.databind.JsonNode` | Toute la frontière est ramenée dans `shared/rest-api-core/.../JsonUtils.java`, **seul fichier du backend qui nomme un type Jackson 2**. Les 34 `applyPatchToXxx` des 27 handlers tiennent en une ligne |
| **Client admin Keycloak** 26.0.12 | Il déclare `resteasy-jackson2-provider` et la famille `com.fasterxml.jackson.*`. Son parent épingle 2.21.2 ; le BOM Boot les remonte à 2.21.5 | Aucune action : la dépendance arrive transitivement, exactement comme avec 18.0.2 |
| **`org.mlflow:mlflow-client` 2.13.1** | SDK tiers figé sur Jackson 2, et il embarque sa propre copie ombrée de protobuf (`org.mlflow_project.google.protobuf`) | C'est d'ailleurs pourquoi `protobuf-java` a pu être retiré du `dependencyManagement` : plus aucun module ne l'utilise directement |

En sens inverse, **fabric8 8.0.0 est passé à Jackson 3** (bâti contre 3.2.3 ; le BOM Boot impose
3.1.5, écart de version mineure). Il n'y a donc pas de Jackson 2 à prévoir de ce côté.

## 3 ter. Spring Cloud sert-il encore à quelque chose ?

Oui, à deux choses, et aucune ne peut disparaître au S1 :

- **le starter Feign de Spring Cloud** : les 9 modules `clients/*` en dépendent entièrement. Ils sont
  destinés à disparaître au S6 (bridges in-process `runAsSystem()`), pas avant — **c'est fait au
  chantier C6 du 2026-09-27** : `clients/`, les `remote-*` et le starter Feign de Spring Cloud sont partis ;
  ce document garde l'état du S1 ;
- **`org.springframework.cloud.bootstrap.BootstrapApplicationListener`** : les 10 applications
  l'ajoutent à la main dans leur `main()`. La classe existe toujours en `spring-cloud-context` 5.0.3.

Ce qui a été retiré : le bloc `spring-cloud-task-dependencies`, commenté depuis le S0 et dont la
propriété de version avait déjà disparu — il ne pouvait plus être décommenté tel quel.

## 3 quater. Deux pièges de test propres à Boot 4

| Piège | Symptôme | Correctif |
|---|---|---|
| **Le `WebTestClient` de `RANDOM_PORT`** | `No qualifying bean of type 'WebTestClient'` sur toute classe `@SpringBootTest(webEnvironment = RANDOM_PORT)` qui injecte un `WebTestClient`. En Boot 2 et 3, le bean venait d'un `ContextCustomizer` **implicite** (`WebTestClientContextCustomizer`) ; ce mécanisme a disparu | annoter les classes `@AutoConfigureWebTestClient` et ajouter `org.springframework.boot:spring-boot-webtestclient` en `test`. 18 classes concernées ici |
| **`io.fabric8:mockwebserver` désaligné** | `NoSuchMethodError: io.fabric8.mockwebserver.Context.<init>(tools.jackson.databind.ObjectMapper)` au démarrage de chaque test de scheduler | `kubernetes-server-mock` 8.0.0 ramène `mockwebserver` **7.4.1**, dont le `Context` prend un mapper **Jackson 2**. Aligner la version à la main sur celle du client dans le `dependencyManagement` |

## 4. Ce qui reste en arrière

| # | Sujet | État |
|---|---|---|
| 1 | HttpComponents 4.5.14 épinglé à la main | 4.x est en fin de vie ; 5 fichiers l'utilisent réellement. Passage à httpclient5 (géré par le BOM Boot) au S2 |
| 2 | le starter Feign de Spring Cloud 5.0.3 sur Boot 4.1.1 | publié contre Boot 4.0.8 ; combinaison non couverte. **Soldé au C6 (2026-09-27)** : starter et clients Feign supprimés, ponts en mémoire à la place |
| 3 | Les 96 classes restent `@Configuration` et non `@AutoConfiguration` | `@AutoConfiguration` implique `proxyBeanMethods=false` : le poser sur 96 classes changerait la sémantique sans test pour le couvrir |
| 4 | Le codec `Instant` reste nécessaire | parce que les 99 colonnes de date sont en `timestamp` sans fuseau. Le supprimer demande une migration du schéma en `timestamptz` : S2 |
| 5 | `testFailureIgnore=true` | hérité du legacy, toujours en place. Un test rouge ne fait pas échouer le build |

## 5. Les six forks de ce dépôt

Le plan n'en connaissait que trois (les R2DBC), et les donnait comme la raison de rester en Boot 2.
En les instruisant on en a trouvé trois autres. Méthode identique pour les six : `diff -u -w -B`
contre la source d'origine de la version employée — les forks avaient été ré-indentés, ce qui
masque leur contenu réel derrière un diff de plusieurs centaines de lignes.

| Fork | Écart réel | Verdict |
|---|---|---|
| `org.springframework.r2dbc.core.DefaultDatabaseClient` (563 l.) | **1 ligne** | **supprimable** |
| `org.springframework.data.r2dbc.core.DefaultDatabaseClient` (1 709 l.) | **la même ligne** | **supprimable** (la classe n'existe même plus en amont) |
| `io.r2dbc.postgresql.codec.InstantCodec` (77 l.) | `TIMESTAMP` au lieu de `TIMESTAMPTZ` | **nécessaire**, mais ce n'est pas un correctif de bug — réexprimé sans masquage de classpath |
| `org.zalando.jackson.datatype.money.*` (3 classes) | support de `@JsonUnwrapped` | **supprimable** (existe verbatim en amont en Jackson 3) |
| `CustomSpringEncoder` (paquet `support` du starter Feign de Spring Cloud) | **aucun** | **supprimable** |
| `com.github.fge.jsonpatch.ReplaceOperation` (95 l.) | un `@Slf4j` et une ligne `log.error` | **supprimable** — et elle journalisait en ERROR le document cible entier et la valeur du patch, alors que `SecretHandler`, `IdentityHandler` et `PaymentMethodHandler` passent par là |

**Cinq verdicts « supprimable » sur six.** Le seul qui survit n'a jamais corrigé un bug amont.

La leçon vaut d'être écrite : un fork non documenté finit par être invoqué comme une contrainte
d'architecture — « Boot 3 est bloqué par les forks R2DBC » — alors que plus personne n'a en tête ce
qu'il corrigeait. Le coût de l'instruction se compte en heures ; le coût de la croyance était de
rester sur une version en fin de support.
