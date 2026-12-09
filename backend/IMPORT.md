# backend/IMPORT.md — import S0 du backend legacy

Source **LECTURE SEULE** : `~/git/team/platform/application/api` (ancien monorepo GitLab
`platform/application`). Rien n'est écrit dans le legacy, aucune valeur sensible n'en est recopiée.

Import par **liste blanche** : on copie ce qui est explicitement gardé, on ne copie pas le reste.

| | Legacy | `backend/` après S0 |
|---|---|---|
| Modules Maven (`pom.xml`) | **217** | **133** |
| Fichiers suivis | ~3 620 | 2 058 |

## 1. Ce qui est importé

| Dossier | Contenu |
|---|---|
| racine | `pom.xml`, `mvnw`, `mvnw.cmd`, `.mvn/` (wrapper *properties* seulement, pas le jar), `.gitignore` |
| `protocol/` | Contrat OpenAPI et sources générées |
| `clients/` | `common`, `iam`, `tenant`, `system`, `billing`, `notification`, `meta`, `code`, `firewalls` — uniquement ce dont les modules gardés ont besoin |
| `shared/` | `common`, `core`, `core-security`, `jdbc-core`, `kubernetes-core`, `netty-common`, `public-ips`, `rbac-security`, `rest-api-core`, `rest-api-security`, `vault-adapter` |
| `iam/`, `tenant/`, `system/`, `firewall/`, `billing/`, `support/`, `notification/`, `meta/`, `code/` | `api`, `domain`, `server` + les `extensions` gardées (§2) ; `system/jobs/kubernetes-tasks` |
| `wrapper-mlflow/` | Tel quel |

## 2. Ce qui est retiré, et pourquoi

### 2.1 Services entiers non importés

| Retiré | Raison |
|---|---|
| `quota/`, `search/`, `edge/`, `gateway/` | Hors périmètre v1 (`docs/plan-relance.md`, « Périmètre v1 ») |
| `cli/` | Outil séparé, hors monolithe |
| `integration-test/` | Réécrit au S2 avec Testcontainers |
| `extras/` | Zip Java Service Wrapper (Tanuki, **GPLv2** — incompatible avec la distribution visée) |
| `images/`, `dev/`, `distribution/` (racine) | Remplacés par `runtime-images/` et `dev/` du repo graal |
| `register.sh`, `README.adoc`, `MISSING.properties`, `third-party-file.ftl`, `NOTICE`, `.dockerignore` | Artefacts de l'ancien pipeline |

### 2.2 Modules retirés à l'intérieur des services gardés

Chaque retrait = suppression du dossier **+** du `<module>` dans le pom parent **+** de la
dépendance dans les poms `server` / `distribution`.

| Service | Modules retirés | Raison |
|---|---|---|
| `system` | `local-server` ; `extensions/local-{billing,code,firewall,iam,meta,tenant-registry}` | Doublons in-process du legacy ; remplacés au S6 par des *bridges* `runAsSystem()` |
| `system` | `extensions/{aws-eks, azure-aks, azure-blob-storage, azure-identity, azure-log-analytics, azure-applicationinsights-monitoring, gcp-gke, gcp-gcs-storage, scaleway-kapsule, yarn-bridge}` | Multi-cloud et Hadoop hors périmètre v1 (cible : auto-hébergement) |
| `system` | `extensions/search-elasticsearch`, `extensions/remote-timeline` | `search/` n'est pas importé ; `jdbc-timeline` est gardé comme implémentation locale |
| `system` | `extensions/{victoriametrics-metrics, metrics-monitoring, baremetal-loki-logging}` | Observabilité legacy ; **vérifié** : aucun module gardé n'en dépend, la compilation passe sans |
| `meta` | `proxy/`, `extensions/{base-thrift, hive-thrift, proxy-thrift}` | Hive Thrift metastore + code Thrift généré commité. `api`/`domain`/`jdbc-meta-storage`/`rest-api` sont gardés |
| `code` | `extensions/sas-interpreter`, `extensions/sas-lang` | Toute la chaîne SAS (ANTLR, parser généré, interpréteur Beam). `domain`, `rest-api` et `etl-interpreter` sont gardés : le low-code télécharge le code via `/api/v1/code?download` → `EtlInterpreter` |
| `billing` | `extensions/stripe-billing-repository`, `jobs/` (`common-tasks`) | Stripe hors périmètre v1 |
| `notification` | `extensions/twilio-sms-provider` | SMS hors périmètre v1 |
| `clients` | `go`, `python`, `quota`, `search`, `timeline` | Clients d'autres langages et des services non importés |
| tous | `distribution/` (9 modules) | appassembler / Java Service Wrapper (Tanuki, GPLv2) |
| tous | `Dockerfile` par service (10) | Une seule image au S10 |

Aucun profil `spring-native` / `native-image` ni plugin appassembler ne subsiste dans les poms
importés (vérifié par `grep`).

### 2.3 Fichiers retirés à l'intérieur de modules gardés

| Fichier legacy | Raison |
|---|---|
| `shared/kubernetes-core/src/test/java/.../FailTests.java` | Contient une clé privée en clair |
| `system/domain/src/test/java/.../MyTests.java` | Contient une clé privée en clair |
| `system/domain/input.txt.sig` | Signature liée à la clé ci-dessus |
| `system/extensions/jdbc-job-storage/.../data/local/WAIT_updates-0.2-data-infrastructure.csv` | Jeu de données mort : kubeconfigs base64, clés privées, secret Azure AD, clé AWS |
| `billing/domain/src/main/resources/sign.jks` | **Matériel cryptographique** (keystore de signature des factures PDF). Voir §5, point 1 |
| `system/server/src/main/java/.../Crypto.java` | Utilitaire mort, non référencé (vérifié) |
| `wrapper-mlflow/src/main/resources/prediction.env` | Jeton en clair |

## 3. Java 17 sans avant-première

`--enable-preview` a été retiré des trois endroits du `pom.xml` racine (compiler, surefire,
failsafe), ainsi que `-Xlint:preview`.

Les `switch` à patrons (`case <Type> <var> -> ...`, JEP 406, en avant-première sous JDK 17) ont été
réécrits en chaînes `if / else if` avec `instanceof` à patron (standard depuis Java 16).
**Réécriture à comportement identique** : même ordre de test, mêmes valeurs retournées, même
exception par défaut.

| Fichier | `switch` réécrits | étiquettes `case` (dont en commentaire) |
|---|---|---|
| `system/extensions/kubernetes-scheduler/.../k8s/JdbcUtils.java` | 4 | 25 (+3) |
| `system/extensions/kubernetes-scheduler/.../k8s/KubernetesDataWarehouseSchedulerAdapter.java` | 1 | 1 |
| `system/extensions/kubernetes-scheduler/.../k8s/KubernetesStreamSchedulerAdapter.java` | 1 | 1 |
| `system/extensions/remote-billing/.../billing/remote/Converter.java` | 2 | 9 |
| `system/domain/.../domain/EventManager.java` | 1 (instruction) | 8 |
| `system/domain/.../domain/DataWarehouseManager.java` | 1 (instruction) | 2 |
| `system/domain/.../domain/StreamManager.java` | 1 (instruction) | 2 |
| `support/extensions/remote-billing/.../billing/remote/Converter.java` | 2 | 10 |
| `support/extensions/remote-notification/.../RemoteMessageSenderAdapterImpl.java` | 1 | 3 |
| `support/domain/.../ActionManager.java` | 1 | 1 |
| `support/domain/.../TicketManager.java` | 1 | 1 (+2) |
| **Total** | **16** | **63 (+5)** |

Deux avant-premières d'une autre nature, dans des `switch` sur `String` :
`case null ->` dans `billing/extensions/rest-api/.../CostHandler.java` et `.../UsageHandler.java`.
Le legacy traitait « paramètre de requête `for` absent » comme « dimension `tenant` » ; c'est
désormais écrit à la source (`request.queryParam("for").orElse("tenant")`), et le `switch` n'a plus
de branche `null` — comportement identique, y compris le `default ->` d'erreur.

> Le premier passage d'import n'avait trouvé que les `case <Type> <var> ->` (forme expression).
> Les trois `switch` **instruction** (`case <Type> o:` … `break;`) et les deux `case null` n'ont été
> révélés que par une compilation **propre** (`clean`) sans `--enable-preview` : une compilation
> incrémentale les laisse passer.

Autre nettoyage Java 17 dans le pom racine : `-XX:MaxPermSize=256m` retiré de la ligne d'arguments
failsafe (option supprimée depuis Java 8, la JVM 17 refuse de démarrer avec).

## 3 bis. Greffons du build legacy neutralisés

Deux plugins du build legacy rendaient `./mvnw -T1C verify` rouge pour des raisons étrangères au
code. Ils ne sont pas supprimés, ils sont **sortis du cycle de vie**, avec la commande pour les
rejouer à la main.

| Plugin | Où | Problème | Ce qui a été fait |
|---|---|---|---|
| `org.liquibase:liquibase-maven-plugin:4.6.2` (`dropAll` + `update` en `pre-integration-test`) | les 9 modules `*/extensions/jdbc-*` | (1) `dropAll` vise `${db.url}`, soit `localhost:5432` par défaut : purger la mauvaise base locale est un accident à un caractère près (risque déjà signalé dans `docs/plan-relance.md`) ; (2) même neutralisé par `<skip>`, le plugin ouvre et ferme un `Scope` Liquibase — en build parallèle `-T1C`, deux modules s'entrelacent et le build casse sur `Cannot end scope … when currently at scope …` | Bloc `<executions>` retiré (la `<configuration>` reste, avec `<skip>${skip.integration.tests}</skip>`). Rejeu manuel : `./mvnw -pl <module> liquibase:update -Dskip.integration.tests=false -Ddb.url=…`. Le schéma de test sera monté par Testcontainers au S2 |
| `com.github.eirslett:frontend-maven-plugin:1.12.0` (MJML → HTML) | `notification/domain` | Télécharge node v16.3.0 (~80 Mo) **dans l'arbre des sources** puis lance `npx` avec l'option « yes » sur la **dernière** version de mjml : build non reproductible, et au 2026-09-24 cette version de mjml ne démarre plus sur node 16 (`undici` utilise des champs privés `#target`, node ≥ 18 requis) | Plugin déplacé dans un profil `mjml` (opt-in). `register.html` / `welcome.html` sont commités à côté des `.mjml`. Régénération : `./mvnw -pl notification/domain -Pmjml generate-resources`. À reprendre au S3 : épingler la version de mjml et monter `nodeVersion` |

> Au passage : `notification/domain/node/node`, le **binaire node de 79 Mo** téléchargé par ce
> plugin, avait été commité par le premier passage d'import. Il est retiré et ignoré
> (`backend/.gitignore`).

## 4. Ports restés sans adaptateur → *stubs* S2

Quatre interfaces de port n'ont plus d'implémentation sur le classpath. Au S2 elles reçoivent soit
un adaptateur no-op, soit un routage `feature_disabled` **501** (jamais 404 — règle 2 du
`CLAUDE.md`).

| Port | Déclaré dans | Implémentation legacy retirée |
|---|---|---|
| `MetricRepositoryAdapter` | `system/api/.../job/adapter/` | `system/extensions/victoriametrics-metrics` |
| `SearchOperationAdapter` | `system/api/.../job/adapter/` | `system/extensions/search-elasticsearch` |
| `RemotePaymentMethodRepositoryAdapter` | `billing/api/.../billing/adapter/` | `billing/extensions/stripe-billing-repository` |
| `RemoteTransactionRepositoryAdapter` | `billing/api/.../billing/adapter/` | `billing/extensions/stripe-billing-repository` |

## 4 bis. Résultat de `./mvnw -T1C verify` (2026-09-24)

`BUILD SUCCESS` — mais **les tests ne sont pas verts**. Le pom racine porte
`<testFailureIgnore>true</testFailureIgnore>` (hérité du legacy) : un test rouge ne fait pas
échouer le build. C'est un piège à connaître ; le retirer fait partie du S2, pas du S0.

| | |
|---|---|
| Classes de test exécutées | 65 |
| Tests | **254** |
| Échecs (`failures`) | **56** |
| Erreurs (`errors`) | **45** |
| Ignorés (`skipped`) | **0** |
| Tests d'intégration | **non exécutés** (`skip.integration.tests=true`, voir §3 bis) |

Le S0 ne corrige aucun de ces tests (consigne du brief). Causes, par famille :

| Famille | Volume | Cause |
|---|---|---|
| Service externe requis | ~11 erreurs | `PublicIpsTests` (appel HTTP sortant), `EtlInterpreterTests` (FastAPI low-code sur `localhost:8000`), `ImageCheckingRunEnricherTests` (résolution DNS d'un registre), `clients/*/ClientTests` (`OAuth2AccessDenied` : pas de Keycloak) |
| PostgreSQL requis | ~12 erreurs | `R2dbcExperimentRepositoryAdapterImplTests`, `RemoteUsageRegistryAdapterImplTests` |
| Gabarits FreeMarker : champ absent du jeu de test | ~35 | `apiserver` (`kubeconfig.ftl`, 21×), `run.metadata` (`job.yaml.ftl`, 18×), `job.options.driverInstanceType` (`spark.run.sh.ftl`, 9×), `workspace.type` (`workspace.network-policies.yaml.ftl`, 3×). Les tests appellent le moteur de rendu directement, sans passer par le code qui peuple ces clés |
| Attentes REST / JSON | ~40 échecs | `Content-Type` nul au lieu du type `application/vnd.graal.systems.v1.*`, `200` au lieu de `404`, `401` au lieu de `200`, `resources.requests` absent du JSON |
| Chemin Windows codé en dur | 1 erreur | `DataTests.test` lit `C:\Users\devil\IdeaProjects\team\…` |
| **Régression du S0** | **2 erreurs** | `InvoiceManagerTests.renderPersonalInvoice` / `renderProfessionalInvoice` : `FileNotFoundException` sur `sign.jks`, volontairement non importé (§2.3, §5 point 1) |

Vérifié : les trois `switch` que j'ai réécrits dans `system/domain` sont couverts par des tests qui
**passent** (`EventManagerTests.getInstanceTypes_bash`, `getInstanceTypes_spark`) ; le seul test rouge
de cette classe, `processEvent`, n'appelle pas la méthode réécrite.

> **Pas de référence legacy.** Aucun `mvn` n'a été lancé sur `~/git/team` : cela écrirait des
> `target/` dans un arbre déclaré en lecture seule. Je ne peux donc pas *certifier* que les 99 autres
> tests rouges l'étaient déjà avant l'import — je peux seulement montrer que leurs causes (réseau,
> base de données, champ absent d'un jeu de test, chemin Windows) sont étrangères aux modifications
> du S0, et que les modules concernés n'ont pas eu de changement de code source, sauf le cas
> `sign.jks` ci-dessus.

## 5. Points ouverts / écarts connus

1. **`sign.jks` manquant.** `billing/domain/.../InvoiceManager.addSignature()` charge
   `ClassPathResource("sign.jks")`. Le keystore n'est pas importé (matériel cryptographique). La
   signature des factures PDF échouera tant qu'un keystore n'est pas fourni par configuration
   (S2 : chemin + mot de passe en `${VAR}`, ou fonction coupée → 501). C'est la **seule** ressource
   du classpath référencée et absente (vérifié exhaustivement sur `ClassPathResource(...)`,
   `getResourceAsStream(...)` et `classpath:...`).
2. **Gabarits FreeMarker référencés et absents**, déjà absents **dans le legacy** (régression
   antérieure, pas causée par l'import) : `mxnet.mxnetjob.yaml.ftl`,
   `stream.network-policies.yaml.ftl`, et un nom construit dynamiquement
   (`kubernetes.yaml…ftl`). En revanche `kubeconfig.ftl` et `kubeconfig.yaml.ftl` **ont été
   rétablis** : ils n'avaient pas été écartés pour leur contenu mais avalés en silence par la règle
   `kubeconfig*` du `.gitignore` racine (hygiène anti-jeton). Ce sont des gabarits sans aucune
   valeur — le jeton et le CA sont lus à l'exécution dans
   `/var/run/secrets/kubernetes.io/serviceaccount/` — et `kubeconfig.ftl` est appelé deux fois par
   `KubernetesJobSchedulerAdapter`. La ré-inclusion est dans `backend/.gitignore` (un `.gitignore`
   plus profond l'emporte), pour ne pas affaiblir la règle générale du dépôt.
3. **`shared/kubernetes-core` tire encore les SDK cloud** (`google-cloud-compute`,
   `google-cloud-container`, `azure-spring-boot`) pour les modes `gke`/`aks` de
   `DefaultKubernetesClientFactory`, alors que tous les modules `aws-*`/`azure-*`/`gcp-*` sont
   retirés. Gros volume de dépendances pour du code mort : à couper au S2.
4. **Substitution Liquibase** des `${...}` dans les CSV de `loadData` et un `valueComputed` :
   voir `ENV.md` §4.1.
5. **`spring.profiles.active: local,local-vincent`** retiré de tous les `platform-*.yml` : il faut
   désormais fournir `SPRING_PROFILES_ACTIVE`. Les blocs `on-profile: local-vincent` subsistent
   (inertes) et seront supprimés avec le reste de la configuration legacy au S2.
6. `drop-first` / `dropFirst` : **`false` partout** (vérifié).
7. Les `META-INF/spring.factories` (95 fichiers) sont **conservés tels quels** au S0 ; leur
   suppression au profit d'un `XxxModuleConfiguration` par module est l'étape S1 du
   `.claude/agents/java-merge.md`.
