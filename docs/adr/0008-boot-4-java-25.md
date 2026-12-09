# ADR 0008 — Spring Boot 4.1 et Java 25 dès le S1

- **Statut** : acceptée
- **Date** : 2026-09-24
- **Décideur** : Vincent Devillers
- **Remplace** : la ligne P2 de `../plan-relance.md` (« Boot 2.7.18 seulement si
  une timebox de 3 h suffit. Boot 3 hors des 2 semaines »)

## Contexte

Le plan de relance gardait le backend sur Spring Boot 2.6.2 et Java 17, avec une justification
explicite : « Boot 3 est bloqué par les forks R2DBC et le mode preview ». Le mode preview a été
retiré au S0 (`backend/IMPORT.md` §3). Restaient les trois forks R2DBC, donnés comme le vrai
verrou.

La première tâche du S1 a donc été de les instruire, fork par fork, avant toute autre décision :
retrouver le bug amont que chacun corrigeait, le comparer à la classe d'origine de l'époque,
chercher le correctif amont et la version où il a atterri.

## Verdict sur les trois forks R2DBC

Méthode : diff insensible à l'indentation entre chaque fork et la source d'origine du jar de
l'époque (`spring-r2dbc-5.3.14-sources.jar`, `spring-data-r2dbc-1.5.10-sources.jar`,
`r2dbc-postgresql-1.0.1.RELEASE-sources.jar`), puis contre les sources des versions livrées par
Boot 4.1.1 (`spring-r2dbc-7.0.9`, `spring-data-r2dbc-4.1.1`, `r2dbc-postgresql-1.1.2.RELEASE`).
Les forks avaient été ré-indentés (tabulations → espaces), ce qui masque leur contenu réel derrière
un diff brut de plusieurs centaines de lignes.

| # | Fork | Écart réel avec l'amont | Cause | Verdict |
|---|---|---|---|---|
| 1 | `org.springframework.r2dbc.core.DefaultDatabaseClient` (563 lignes) | **une seule ligne** : `Collectors.summingInt(Integer::intValue)` → `summingLong(Long::longValue).map(e -> e.intValue())` | Ce n'est pas un bug amont. Le legacy avait épinglé `r2dbc-spi 1.0.0` / `r2dbc-postgresql 1.0.1` sous Boot 2.6.2, alors que Spring Framework 5.3 était compilé contre `r2dbc-spi 0.8` où `Result.getRowsUpdated()` renvoie `Publisher<Integer>`. En 1.0 il renvoie `Publisher<Long>` : incompatibilité binaire, pas défaut de code | **Supprimable.** Spring Framework 6.0 a pris `r2dbc-spi 1.0` comme socle ; `spring-r2dbc 7.0.9` écrit nativement `.cast(Number.class).collect(Collectors.summingLong(Number::longValue))` et `sumRowsUpdated` renvoie `Mono<Long>` |
| 2 | `org.springframework.data.r2dbc.core.DefaultDatabaseClient` (1 709 lignes) | **la même ligne unique**, au même endroit | Idem | **Supprimable, deux fois.** (a) Corrigé en amont comme le n°1 ; (b) la classe forkée était déjà `@Deprecated since 1.2` et **n'existe plus du tout** dans `spring-data-r2dbc 4.1.1` (vérifié : 0 entrée `DatabaseClient` dans le jar). En outre elle était déjà **morte** dans notre code : les 47 imports de `DatabaseClient` visent tous `org.springframework.r2dbc.core.DatabaseClient` |
| 3 | `io.r2dbc.postgresql.codec.InstantCodec` (77 lignes) | `TIMESTAMPTZ`/`TIMESTAMPTZ_ARRAY` → `TIMESTAMP`/`TIMESTAMP_ARRAY` dans le constructeur, et `getDefaultType()` qui renvoie `null` | **Ce n'est pas un correctif de bug** : c'est un choix d'alignement sur le schéma. Les 99 colonnes de date du schéma sont déclarées `timestamp` sans fuseau (propriété Liquibase `timestamp.type`, `value="timestamp" dbms="postgresql"`). Le codec natif envoie les paramètres `Instant` avec l'OID `TIMESTAMPTZ` (1184) ; PostgreSQL applique alors une conversion d'affectation dont le résultat dépend du réglage `TimeZone` de la session serveur. `r2dbc-postgresql 1.1.2` fait toujours ce choix : l'amont ne le « corrigera » jamais | **Toujours nécessaire — mais réécrit, et ce n'est plus un fork.** Voir ci-dessous |

### Ce qui remplace le fork n°3

Plutôt que de remettre une classe qui **masque** `io.r2dbc.postgresql.codec.InstantCodec` dans le
classpath — ce qui dépend de l'ordre de chargement et casse en silence à chaque montée du pilote —
le comportement est réexprimé par l'API publique du pilote :

- `io.r2dbc.postgresql.codec.GraalInstantCodec` : classe **nommée différemment**, qui ne masque
  rien. Elle reste dans le paquet `io.r2dbc.postgresql.codec` parce que sa classe mère
  `AbstractTemporalCodec` y est de visibilité paquet — c'est la seule contrainte qui subsiste ;
- `graal.systems.jdbc.r2dbc.GraalCodecRegistrar` : un `CodecRegistrar` (SPI publique du pilote) qui
  fait `registry.addFirst(...)`, donc précédence **déterministe** sur le codec natif ;
- déclaré dans `META-INF/services/io.r2dbc.postgresql.extension.Extension` : l'auto-détection des
  extensions est active par défaut, y compris quand Spring Boot construit la `ConnectionFactory`
  depuis une URL R2DBC.

`ForkedClassesWinTest` (dans `shared/jdbc-core`, nom prévu par `.claude/agents/java-merge.md`)
prouve les quatre points : aucune classe amont n'est masquée (chaque classe vient bien de son jar
d'origine), le `DatabaseClient` de spring-data a disparu, le registrar est bien découvert par
`ServiceLoader` et s'enregistre bien en tête, et un `Instant` part avec l'OID 1114 et non 1184.

Écart connu et assumé : le fuseau de décodage est `ZoneId.systemDefault()` (le défaut du pilote) ;
un `timeZone` explicite dans l'URL R2DBC ne serait pas repris.

### Ce qu'il faudrait faire pour supprimer aussi le n°3

Migrer les colonnes en `timestamptz`. Le décodage actuel applique déjà `ZoneId.systemDefault()`
côté JVM, donc le montage entier suppose implicitement JVM = serveur = UTC. C'est un travail de
schéma (Liquibase) et de vérification sur base réelle : hors S1, à poser au S2.

## Conséquence : la migration n'est pas bloquée

Le verrou annoncé n'existait pas. Deux forks sur trois étaient du code mort ou corrigé en amont
depuis Spring Framework 6.0 ; le troisième n'a jamais été un correctif de bug et se réexprime en
40 lignes d'API publique. La décision de Vincent du 2026-09-24 est donc tenable :

- **Spring Boot 2.6.2 → 4.1.1** (Spring Framework 7.0.9, Spring Data 2026.0.1) ;
- **Java 17 → 25 LTS** (`maven.compiler.release`) ;
- **Jackson 2 → 3** (`tools.jackson.*`), avec `jackson-2-bom 2.21.5` conservé pour les SDK tiers ;
- `javax.*` → `jakarta.*` ;
- `META-INF/spring.factories` → `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`.

Les vrais points durs du S1 sont ailleurs, et ils n'avaient pas été identifiés par le plan :

| Point dur | Nature |
|---|---|
| `clients/*` (9 modules Feign) | `OAuth2FeignRequestInterceptor`, `OAuth2ClientContext` et `ClientCredentialsResourceDetails` viennent de `spring-security-oauth2`, projet en fin de vie depuis 2019. `spring-cloud-openfeign 5.0.3` ne publie plus que `OAuth2AccessTokenInterceptor` |
| `spring-cloud-openfeign 5.0.3` | Publié contre Boot **4.0.8**, pas 4.1.x : combinaison non couverte par le train Spring Cloud |
| `shared/kubernetes-core` | Tire `azure-spring-boot 2.3.5` (artefact de l'ère Boot 2.3) pour les modes `gke`/`aks` de `DefaultKubernetesClientFactory`, alors que tous les modules `aws-*`/`azure-*`/`gcp-*` ont été retirés au S0 |
| `org.mlflow:mlflow-client` | SDK tiers figé sur Jackson 2 et protobuf |
| `openapi-generator-maven-plugin 5.3.1` | Génère du `javax` + Jackson 2 + Spring Cloud OpenFeign 3 dans 8 modules `clients/*` |

## Alternatives écartées

- **Rester en Boot 2.6.2** : fin de support depuis 2022, et Java 25 ne peut pas compiler contre
  Spring 5.3.
- **Étape intermédiaire par Boot 3** : double passage `javax`→`jakarta` puis Jackson 2→3, pour un
  socle qu'on quitterait aussitôt. Le coût de la double migration dépasse celui du saut direct.
- **Garder le fork n°3 dans `app` avec masquage de classpath** (la solution prévue par le brief) :
  fonctionne, mais fait dépendre la justesse des écritures de l'ordre du classpath. `addFirst` sur
  le registre donne la même précédence sans cette fragilité.

## Post-scriptum : il y avait cinq forks, pas trois

Le plan n'en connaissait que trois. L'instruction des trois a conduit à en trouver trois autres, par
la même méthode (diff insensible à l'indentation contre la source d'origine de la version employée,
puis contre la version cible) :

| Fork | Découvert par | Écart réel | Verdict |
|---|---|---|---|
| `org.zalando.jackson.datatype.money.*` (3 classes, split-package) | la montée Jackson 3 | le support de `@JsonUnwrapped`, absent de `org.zalando:jackson-datatype-money:1.3.0` | **supprimable** — ce support existe **verbatim** en amont dans `tools.jackson.datatype.javax.money.MonetaryAmountSerializer` 3.1.5. `FieldNames` était une copie conforme, `BigDecimalAmountWriter` ne différait que par une annotation `@API` retirée |
| `org.springframework.cloud.openfeign.support.CustomSpringEncoder` | la montée Spring Cloud | **aucun** : identique jeton pour jeton à l'amont 3.1.0, une fois neutralisés un `@SuppressWarnings` et un nom qualifié. Le `// TODO <------ WHAT THE HELL` ne corrigeait rien | **supprimable** — la classe avait été copiée pour déboguer le multipart et n'a jamais été modifiée. De toute façon elle n'aurait pas compilé contre l'amont 5.0.3 (`FeignUtils.getHeaders` supprimé, constructeur changé) |
| `com.github.fge.jsonpatch.ReplaceOperation` | la montée Jackson 3 | en cours d'instruction au moment d'écrire | voir le rapport du chantier JSON Patch |

Total : **quatre verdicts « supprimable » sur cinq instruits**. Le seul fork qui survit — le codec
`Instant` — n'a jamais été un correctif de bug amont, et il ne masque plus rien.

La leçon vaut d'être écrite : un fork non documenté finit par être invoqué comme une contrainte
d'architecture (« Boot 3 est bloqué par les forks R2DBC ») alors que personne n'a plus en tête ce
qu'il corrigeait. Le coût de l'instruction a été de quelques heures ; le coût de la croyance était
de rester sur une version en fin de support.
