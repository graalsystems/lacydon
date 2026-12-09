# backend/COLLAPSE.md — S2 : l'état réel du collapse

Suite de [`IMPORT.md`](IMPORT.md) (S0) et [`UPGRADE.md`](UPGRADE.md) (S1).
Inventaire des drapeaux : [`FLAGS.md`](FLAGS.md).

## 1. Ce qui est fait, ce qui ne l'est pas

L'ordre anti-casse du plan (`docs/plan-relance.md` §2) a quatre étapes. **Les quatre sont faites.**
La fusion des `pom.xml`, longtemps repliée (§2), est **faite depuis le chantier C8 (2026-09-29)** : **3 poms**, voir §6.

| Étape du plan | État | Preuve |
|---|---|---|
| 1. Renommer les FQCN dupliqués | **fait** | 0 FQCN dupliqué en `src/main` (sur 1017 classes) |
| 2. `@Import` explicite par module | **fait** | 95 `.imports` supprimés ; 96 configurations importées une par une par 6 classes de `graal.systems.app.modules` |
| 3. `CoreBeans` unique | **fait** | `graal.systems.app.CoreBeans` ; `instantFactory` ×9, `forwardedHeaderTransformer` ×8, `codecCustomizer` ×8, `keycloakAdminClient` ×2, `resteasyClient` ×2 réunis ; `apiRouterFunction` ×8 renommés par service |
| 4. Codec forké dans `app` | **fait** | `GraalInstantCodec` + `GraalCodecRegistrar` + `META-INF/services` déplacés ; `ForkedClassesWinTest` vert dans `app` |
| Ports sans adaptateur → 501 | **fait** | `graal.systems.app.disabled` ; 4 ports, mesurés par analyse statique (4 interfaces `*Adapter` sans implémentation sur 91) |
| **Fusion des poms** | **fait (C8, 2026-09-29)** | 3 poms : parent, `protocol`, `app` (134 au S0, 91 après C6) ; §6 |

## 2. Le repli, et pourquoi il a été pris

Le plan prévoit ce repli explicitement (« J2 14:00 · Le collapse ne compile pas · Garder les
modules par adapter + le nouveau module `app` »). Ce n'est pas un échec de compilation mais un
arbitrage de séquence, et il est **documenté par des mesures** :

1. **Ce qui bloquait tout l'onboarding, c'était l'image, pas les poms.** Aucune image de
   `graal-api` n'existait, et le chart `deploy/graal` échoue au rendu tant que le tag est vide.
   L'image a besoin d'**un** module exécutable, pas de huit. `app` suffit, et il existe.
2. **Fusionner les arbres de sources aurait détruit la mesure.** Les collisions de chemins de
   ressources, comptées avant de décider : **54 chemins en collision** si l'on fusionne les
   `src/main/resources` et `src/test/resources` par module cible — dont 4 `db/changelog/db.changelog-master.xml`
   dans `engagement`, 2 dans `identity`, et les `application.yml`/`logback.xml` de test (×13 pour
   `workloads`, ×11 pour `engagement`). Chacun demande un arbitrage à la main.
3. **Les arbres de test portent encore 3 FQCN dupliqués** (`TestApplication` ×2,
   `ConverterTests` ×6, `RepositoryTestConfiguration` ×4) : sans effet tant que les modules sont
   séparés, bloquants dès la fusion.
4. **Le vrai bénéfice du collapse des poms est le temps de build**, pas la justesse. `mvnw -T1C
   clean verify` tourne en **2 min 11** sur 134 modules : ce n'est pas ce qui coûte aujourd'hui.

Ce qui reste à faire pour aller à 8 : fusionner les sources par module cible en traitant les 54
collisions, renommer les changelogs Liquibase `<svc>-*.xml` (étape 5 de
`.claude/agents/java-merge.md`, non commencée), et dédupliquer les 3 FQCN de test.

## 3. Ce que le premier démarrage réel a appris

`graal-api` n'avait **jamais** démarré. Il démarre maintenant — en 10 s dans l'image, rootfs en
lecture seule, uid 10001, `--cap-drop ALL` — et il sert (`/actuator/health/liveness` → 200).
Le chemin pour y arriver a révélé **six défauts** qu'aucun test ne pouvait voir, puisque aucun test
ne montait le contexte complet (c'est fait depuis le chantier C7 du 2026-09-28 :
`app/…/context/GraalApplicationContextTest`, par le `main`, contre un PostgreSQL jetable :
Testcontainers par défaut — **rejoué le 2026-09-28 à 10:18** sans `GRAAL_TEST_POSTGRES_URL`,
`postgres:16-alpine` : exécution `gardes` **73 tests, 0 rouge** ; pendant le C7, faute de Docker,
les verts l'avaient été sur un PostgreSQL 16.15 local désigné par cette variable) :

| # | Défaut | Correctif |
|---|---|---|
| 1 | Neuf classes nommées `JacksonConfiguration`, `DomainConfiguration`, `RestApiConfig`… → neuf beans de même nom (`ConflictingBeanDefinitionException`) | `FullyQualifiedAnnotationBeanNameGenerator` sur la `SpringApplication` |
| 2 | Les 57 interfaces clientes Feign générées ont un `contextId = "${x.contextId:${x.name}}"` : placeholder imbriqué sans défaut → `Service id not legal hostname (${catalog.name})` | `feign-loopback.yml`, généré depuis les sources générées — fichier, clients et dépendance Feign supprimés au chantier C6 (2026-09-27), remplacés par les ponts en mémoire de `graal.systems.app.bridge` |
| 3 | `clients/notification` était le seul des neuf à avoir son `@ConditionalOnProperty` **commenté** (depuis le legacy) : l'intercepteur OIDC était construit sans identifiants et échouait | condition remise en service |
| 4 | `TimelineConfig` balayait `fr.layer4.data.job.timeline.remote`, paquet **qui n'existe plus** (module écarté au S0) : `ActivityRepositoryAdapter` n'était jamais trouvé | balayage corrigé vers `…timeline.local` |
| 5 | `system/extensions/api-docs` tire **springdoc-openapi 1.5.8** (ligne Boot 2, ère javax) : `NoClassDefFoundError: LocalVariableTableParameterNameDiscoverer` sous Spring 7 | **coupé par son drapeau** `graal.system.api-docs.enabled=false` — premier usage réel du tableau |
| 6 | 27 propriétés obligatoires n'existaient plus (elles vivaient dans les `platform-<service>.yml` des anciens serveurs) : une seule manquante fait échouer tout le démarrage | `graal-defaults.yml`, une ligne par propriété, valeurs vides et placeholders `${VAR}` |

## 4. Ce qui n'est PAS vérifié

- **Aucune base, aucun Keycloak.** `/actuator/health` répond **503** (`DOWN`) : c'est le bon
  comportement, pas un défaut. Liquibase n'a jamais tourné, aucune requête R2DBC n'a été exécutée.
- **Les routes publiques ne répondent pas encore comme prévu sans base** :
  `GET /api/v1/tenants/{id}?attribute=realm` rend 401 et non 200, parce que le
  `TenantBasedReactiveAuthenticationManagerResolver` doit résoudre le locataire en base pour
  décider ; `POST /api/v1/devices` et `POST /api/v1/tickets` rendent 403. À re-mesurer avec une
  base seedée, c'est le travail de la boucle locale.
- **Les 501 `feature_disabled` n'ont jamais été observés sur le fil** : ils demandent une requête
  authentifiée qui atteigne un des quatre ports bouchonnés.
- **`wrapper-mlflow` n'est pas monté** dans `app` (son `RestApiConfig` balaie un paquet qui
  contient aussi son `@SpringBootApplication` et son `@EnableWebFluxSecurity`).
- **L'image pèse 588 Mo**, le jar 289 Mo pour **577 dépendances**, dont des jars que plus rien ne
  devrait tirer : `snowflake-jdbc` (30 Mo), `stripe-java` (6,8 Mo), `hadoop-*`, `Saxon-HE`. C'est
  de l'hygiène de dépendances, pas traité ici.
- **Rien n'a tourné sur un cluster** : ni PSA restricted réel, ni probes Kubernetes.

## 5. L'image

`backend/Dockerfile`, cible `registry.example.com/graal/graal-api:<tag>`. **Rien n'est poussé
depuis ce dépôt.**

- base `eclipse-temurin:25-jre` **épinglée par digest** (`sha256:bb036ed6…`, OpenJDK 25.0.4+7 LTS,
  relevé le 2026-09-25) ;
- `uid 10001`, `runAsNonRoot` compatible (uid numérique, pas de nom) ;
- **rootfs en lecture seule** : `-Djava.io.tmpdir=/tmp` ET `-XX:-UsePerfData` — sans le second, la
  JVM écrit `hsperfdata` sous `/tmp` *avant* de lire `java.io.tmpdir` ;
- **forme mince** : `COPY app/target/graal-api.jar`, conformément au contrat du pipeline CI (quand
  Kaniko démarre, `backend/` porte déjà les jars de `mvnw verify`). L'étape multi-stage ne compile
  rien, elle éclate le jar en couches (dépendances / loader / snapshots / application) pour ne pas
  repousser 290 Mo à chaque commit ;
- **pas de `.dockerignore`** dans `backend/` : en ajouter un qui exclurait `*/target/` casserait
  le build CI.

Vérifié localement :

```
docker build -t graal-api:s2-local -f backend/Dockerfile backend
docker run --rm --read-only --tmpfs /tmp:rw,noexec,nosuid,size=256m \
  --user 10001:10001 --cap-drop ALL -p 8080:8080 graal-api:s2-local
# Started GraalApplication in 9.969 seconds
# id -> uid=10001(graal) gid=10001(graal)
# GET /actuator/health/liveness -> 200
```

Une seule réplique, stratégie `Recreate` côté chart : websocket, watcher et cron sont en mémoire.
Rien dans `app` ne suppose plusieurs répliques.

## 6. C8 : la fusion en trois poms (2026-09-28 → 29)

Cible retenue par la revue du 2026-09-27 : **parent + `protocol` + `app`**, pas huit modules (huit
poms garderaient le piège `-pl … -am` sans rien apporter que Modulith ne donne). `protocol` garde son
chemin : `web/apps/mcp/test/contract.test.ts` le lit.

**Méthode.** Un contexte à la fois, dans l'ordre tenant → iam → notification → billing → support →
meta → code → wrapper-mlflow → system → firewall → shared (un contexte ne part que quand plus rien
de ce qui reste n'en dépend : chaque étape compile). Par contexte, deux commits : un **move pur**
(`tools/c8/move.sh`, `git mv` seuls, arrêt sur collision, 11 commits et **1 607 fichiers, tous en
R100**) puis un commit **pom** (`tools/c8/pom.py` : dépendances externes directes reportées dans
`app`, scope le plus large, exclusions en intersection, BOM importés, jamais une déclaration plus
étroite que le scope déjà résolu). Après chaque étape, `tools/c8/check.sh` compare la liste runtime
externe d'`app` à la base, et un `verify` complet compare la **liste des tests, nom par nom et
statut par statut** (`tools/c8/tests.py`).

**Ce que la fusion a demandé**, chaque point mesuré à l'étape où il est apparu :

| Problème | Correctif |
|---|---|
| 33 `logback.xml` et 30 `application.yml` de test sur un seul classpath ; un `application.yml` de test aurait masqué celui d'`app/src/main` | un seul `logback.xml` ; les 10 `application.yml` porteurs de configuration deviennent `application-<ctx>-test.yml` + `@ActiveProfiles` (26 tests) |
| le contexte complet ramassait les configurations de TEST des modules (`RepositoryTestConfiguration` : `instantFactory` en double) | les 50 `@ComponentScan` excluent `TypeExcludeFilter` ; `ModuleTestClassesExclusion` (listener de test, `spring.factories` de test) y enregistre un délégué **pour `GraalApplication` seulement** |
| JUnit 4 (`migrationsupport`) désarmait le filtrage par tag : l'exécution `gardes` ne trouvait **aucun** test, et les gardes rouges passaient en `default-test` | plus aucun test JUnit 4 ; `migrationsupport` retiré |
| les tests de handler (`TestApplication`) voyaient `spring-boot-security`, qu'aucun module `rest-api` n'avait : 401/403 partout | `@ModuleTestApplication` (test d'`app`) : un `@SpringBootApplication` qui exclut l'auto-configuration de sécurité |
| la `TestApplication` de `system.api` ramassait celle de `system.api.admin` | `@ComponentScan` direct qui exclut `admin|common|data`, comme `RestApiConfig` |
| la médiation Maven (« le plus proche gagne ») change de chemin en aplatissant l'arbre | bloc `C8-MEDIATION` d'`app/pom.xml` : les versions du jar d'avant figées (commons-compress 1.19, jaxb-api 2.3.1, commons-collections4 4.5.0, commons-text 1.15.0) ; liquibase-core, mssql-jdbc et reactor-extra, déclarés en version explicite par des modules, portent la version du jar ; les exclusions posées sur `kubernetes-scheduler` reposées sur les deux `hadoop-*` |
| `wrapper-mlflow` n'était dans aucun jar : à la racine du classpath, son `logback-spring.xml` serait devenu celui de graal-api | ressources sous `app/src/main/resources/mlflow/` ; `ModularityTest` ignore `graal.systems.mlflow` (non monté, C14) |

**Mesure finale**, contre `main` (`c096d99b`) le même jour, même poste :

| | `main` | C8 |
|---|---|---|
| poms | 91 | **3** |
| tests / rouges / gardes | 628 / 78 / 73 verts | **628 / 78 / 73 verts, 0 écart nom par nom** |
| dépendances runtime externes | 474 | 475 : **+ `mlflow-client` 2.13.1** (la façade MLflow est compilée dans `app`) |
| `BOOT-INF/lib` | 531 | 464 : 68 jars internes en moins, aucun jar externe retiré ni changé de version |
| `graal-api.jar` | 270,4 Mo | 279,1 Mo |
| `verify -T1C -o` | 5 min 55 | 5 min 56 |

**Pas fait dans C8** : `surefire forkCount=1C` (paralléliser les forks avec Testcontainers est un
changement d'exécution à mesurer à part) ; la montée des versions figées par `C8-MEDIATION`
(commons-compress 1.19 est vulnérable) ; le montage de MLflow (C14).

