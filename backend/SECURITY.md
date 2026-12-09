# backend/SECURITY.md — S3 : le correctif RBAC, l'identité des agents, le contrat

Suite de [`IMPORT.md`](IMPORT.md) (S0), [`UPGRADE.md`](UPGRADE.md) (S1) et
[`COLLAPSE.md`](COLLAPSE.md) (S2). Inventaire des drapeaux : [`FLAGS.md`](FLAGS.md).
Arbitrages de contrat : [`../docs/adr/0014-arbitrages-de-contrat-s3.md`](../docs/adr/0014-arbitrages-de-contrat-s3.md).

> ## À lire en premier, par tout le monde
>
> **Jusqu'à ce commit, `graal-api` n'avait aucune sécurité à lui.** `GraalSecurityConfig` ne
> portait que `@Slf4j` et `@EnableWebFluxSecurity`. En Spring Security 6, cette annotation portait
> `@Configuration` en méta-annotation ; **en 7.1.1 elle ne le porte plus** (vérifié au `javap` sur
> `spring-security-config-7.1.1.jar`). La classe n'était donc pas un candidat du balayage de
> composants, son bean `springSecurityFilterChain` n'existait pas, et **Spring Boot fournissait sa
> chaîne par défaut à la place** : `httpBasic`, CSRF actif, `anyExchange().authenticated()`.
>
> Ce que cela veut dire, concrètement, pour les autres chantiers :
>
> | Croyance | Réalité avant ce commit |
> |---|---|
> | « les routes publiques de `PUBLIC_MATCHER` sont ouvertes » | aucune ne l'était — `GET /tenants/{id}?attribute=realm` répondait 401 `WWW-Authenticate: Basic` |
> | « l'API valide les jetons contre le realm du locataire » | non : elle demandait un mot de passe HTTP Basic |
> | « le correctif RBAC protège les agents » | il n'était jamais atteint |
> | « un POST sans jeton sera refusé en 401 » | il était refusé en **403, par le filtre CSRF** |
>
> Rien de tout cela ne produisait d'erreur au démarrage, et `/actuator/health` répondait UP. C'est
> exactement le mode de panne que le plan redoutait pour les `spring.factories` : une pièce qui
> disparaît en silence à la montée de version. **Une annotation** ; le détail est au §7.2.
>
> Deux autres constats du même acabit, même commit : quatre changelogs maîtres référençaient des
> fichiers qui n'ont jamais existé (§7.1), et `PlatformDefaultConfig.metadatas` était `null`, donc
> **toute lecture de locataire levait un NPE** (§7.3).

## 1. Le trou RBAC, et ce qu'il laissait passer

`AbstractRbacService.hasPermission` répondait `Mono.just(true)` à **tout** jeton de type
`CLIENT`, sous un commentaire `// TODO check the permissions of the identity!!!!` :

```java
if (AuthenticationType.CLIENT.equals(authentication.getType())) {
    if (iss.endsWith("/realms/" + ADMIN_REALM)) return Mono.just(true);
    // TODO check the permissions of the identity!!!!
    return Mono.just(true);          // <-- tout client d'un realm TENANT
}
```

Qui tombait dans ce `return` : **tout client confidentiel d'un realm tenant qui n'émet pas
de revendication `user`** — un agent MCP, le client `proxy` des espaces de travail,
n'importe quel client créé à la main dans Keycloak par un administrateur de realm. Ces
jetons obtenaient **toutes** les permissions sur **toutes** les ressources du locataire.

`GRAAL_MCP_PROJECT_ID` côté serveur MCP est un garde-fou **client**, pas une frontière de
sécurité : il limite ce que l'agent *demande*, pas ce qu'il *peut*.

### Ce que fait le correctif

Trois chemins, et trois seulement :

| Cas | Décision | Pourquoi |
|---|---|---|
| `isAdmin` | accordé | Le drapeau n'est posé que par le résolveur, après avoir résolu le sujet dans les utilisateurs du locataire `graal-admin` |
| Jeton machine du realm **plateforme** (`iss` = `…/realms/admin`) **et** portant le rôle realm `platform-admin` | accordé | Appels internes (`graal-internal`, `graal-seed`). Le rôle vient de `dev/keycloak/README.md` §3 ; `graal.security.rbac.admin-realm-role`, vide = comportement du legacy |
| Tout le reste, **jeton machine d'un realm tenant compris** | affectations en base | `principal_type` / `principal_id`, exactement comme un utilisateur |

Pour un jeton machine sans utilisateur, `principal_id` est le `azp` du jeton (à défaut son
`sub`). Pour une « Application graal » créée par `POST /applications`, `azp` **est** son
identifiant : une affectation `('client', <id de l'application>)` lui donne ses droits.

### Ce qui ne change pas

Une **Application graal** créée par `POST /applications` porte un mappeur qui fige la
revendication `user` sur son propriétaire. Le résolveur la classe donc `USER`, et elle
hérite des droits de ce propriétaire — modèle du legacy, conservé, et déjà borné par la
base. C'est le client **sans** cette revendication qui n'avait aucune borne.

### La preuve

`RbacIT` (`shared/rbac-security`), 15 tests. La résolution des affectations est remplacée
par une table en mémoire qui **enregistre chaque couple `(principal_type, principal_id)`
interrogé** : le test prouve non seulement le refus, mais **sous quelle identité** la
question a été posée. Il couvre aussi le refus effectif de l'opération
(`doIfPermission` lève `UNAUTHORIZED` et l'effet de bord n'a pas lieu), l'émetteur qui
ressemble au realm plateforme sans en être (`…/realms/not-admin`), et les deux chemins
inchangés (administrateur plateforme, utilisateur).

> `**/*IT.java` a été ajouté aux `includes` de surefire. Sans cette ligne, le plan nomme
> `RbacIT`, `SecurityChainIT` et `MigrationsIT` des fichiers qui seraient **compilés et
> jamais exécutés** — un test vert qui ne tourne pas est pire que pas de test.

## 2. Le second défaut de la même méthode, non documenté jusqu'ici

`assignForCurrentUser` appelait :

```java
assign(tenant, principalType, principalId, roleId, resourceType, resourceId);
```

sur une signature :

```java
assign(Tenant tenant, String roleId, String principalType, String principalId, …);
```

Trois arguments décalés d'un cran. Chaque affectation automatique — `project-owner`,
`bucket-owner`, `experiment-owner`, `workspace-owner`, `device-owner`, `enrollment-owner`,
`stream-owner` — partait donc en base avec `role_id = "user"`,
`principal_type = <id de l'utilisateur>` et `principal_id = "project-owner"`. Une ligne que
`findPermissionsForPrincipalAndResource`, qui filtre sur `principal_type` / `principal_id`,
**ne retrouve jamais**.

Conséquence : le créateur d'un projet n'avait aucun droit sur ce qu'il venait de créer.
Invisible tant que le trou ci-dessus accordait tout, et **révélé** par sa fermeture.

## 3. Les quatre autres correctifs obligatoires

| # | Correctif | État trouvé | Preuve |
|---|---|---|---|
| 1 | `drop-first` | Déjà à `false` partout (S2). Ce qui manquait, c'est le test | `LiquibaseNeverDropsFirstTest` : balaie tout le dépôt (`.yml`, `.yaml`, `.properties`, `.java`), refuse `drop-first: true` et `setDropFirst(true)`, **quel que soit le profil** — là où le garde-fou de `ProtectedLiquibaseConfiguration` ne couvre que `dev`/`beta`/`prod`. Une assertion de non-vacuité vérifie qu'au moins 10 fichiers déclarent encore la propriété |
| 2 | Schéma faux | **4 occurrences**, pas 1 : `insert into s_system.invoice_item`, `delete from s_system.transaction`, `delete from s_system.subscription`, plus une ligne commentée. Les quatre tables vivent dans `s_billing` | `StorageSchemaIsolationTest` : chacun des 9 modules de stockage ne cite que son propre schéma |
| 3 | `Mono.just(null)` | 21 occurrences, toutes dans `R2dbcActivityRepositoryAdapterImpl`. `Mono.just(null)` lève un NPE **à la construction**, donc depuis la pile de l'appelant, hors de portée de tout `onErrorResume` — et ces méthodes sont appelées en effet de bord à chaque création de run, de projet ou de bucket | Test par réflexion sur les 21 méthodes : toutes complètent à vide |
| 4 | Gate moyen de paiement | Il n'était pas « désactivé par config » : il était **armé sans moyen de le désarmer**, sur une fonction (Stripe) retirée du périmètre v1, avec pour seul adaptateur un client Feign en boucle sur soi-même. Tout run partait en `NO_VALID_PAYMENT_METHOD` | `graal.billing.payment-method-gate.enabled`, `false` par défaut. `PaymentMethodGateTest` : coupé ⇒ l'adaptateur n'est même pas appelé ; armé ⇒ le refus revient. Les trois gestionnaires qui portent la garde (`JobManager`, `DataWarehouseManager`, `StreamManager`) partagent le même drapeau |

## 4. Le contexte de seed `graal`

Aucun contexte du legacy n'était utilisable :

- **`prod` est cassé** : les changelogs référencent **47** CSV par contexte, `data/prod/` en
  contient **17**. Il en manque **30** (14 iam, 14 system, 2 billing), et un `loadUpdateData`
  sur un fichier absent fait échouer la migration.
- **`local`, `dev`, `staging`, `beta`** portent les locataires de démo du legacy
  (`platform-demo-azure`, `platform-bka-internal`…), des utilisateurs avec mot de passe, des
  secrets, et des `${S3_ACCESS_KEY_ID}` que **Liquibase ne substitue pas** (ce sont des
  *changelog parameters*, pas l'environnement — `ENV.md` §4.1) : la chaîne littérale
  partirait en base.

`graal` contient **uniquement des données de référence** : les 31 rôles et leurs 86
permissions (plus les 6 mises à jour), les 21 types d'instance, les 10 versions de runtime,
les 25 quotas par défaut et par palier de SKU, et le locataire plateforme `graal-admin`.
Tout le reste est un fichier **à en-tête seule** : présent, pour que la migration passe ;
vide, pour qu'elle n'invente rien.

`SeedGraalContextTest` vérifie les 47 fichiers, l'absence de tout `${`, l'absence des
locataires de démo, que les tables de secrets et de démo sont vides, que les tables de
référence ne le sont pas, et que le contexte est déclaré dans les 9 changelogs maîtres.

## 5. Keycloak : l'identité des agents et trois durcissements

| # | Sujet | Avant | Après |
|---|---|---|---|
| 1 | **« Application graal » du locataire** | Le provisionnement créait `graal-ui`, `proxy`, le scope broker et le fournisseur d'identité. **Rien pour un agent** — l'acte 7 n'avait pas d'identité | Client confidentiel `client_credentials` (`keycloak.agent-client-id`, défaut `graal-agent`), sans aucun flux interactif, portant la revendication `tenant` figée et **aucune revendication `user`**. Il n'agit pour le compte de personne, donc **zéro droit** jusqu'à affectation explicite. Son secret va dans les métadonnées du locataire, comme celui de `proxy` |
| 2 | **Alias du fournisseur d'identité** | Alias `admin`, nom d'affichage `keycloak-admin` ; le résolveur appelait `/realms/<realm>/broker/**keycloak-admin**/token`. Keycloak route sur l'**alias** : 404 silencieux, et l'élévation « administrateur plateforme » dans un realm tenant n'a jamais pu fonctionner | `SharedConstants.ADMIN_IDP_ALIAS`, cité des deux côtés |
| 3 | **`graal-ui`** | `redirectUris: ["*"]`, `webOrigins: ["*"]`, ROPC activé, **pas de PKCE** | PKCE `S256` imposé (`dev/keycloak/README.md` §5.2), implicit et device coupés, ROPC coupé par défaut (`keycloak.ui-direct-access-grants`), URI prises dans `keycloak.ui-redirect-uris`. Non configuré : on garde `*` — mais en **WARN**, pas en silence |
| 4 | **Décodeur JWKS** | `JwtDecoders.fromIssuerLocation(publicUrl)` : le pod sortait par l'ingress pour lire un document public de sa propre plateforme | `keycloak.jwks-endpoint` sépare l'URL qui *identifie* l'émetteur (publique, validée par `keycloak.issuers`) de celle par laquelle le pod le *joint*. Le trajet change, l'émetteur accepté jamais |

Tests : `KeycloakTenantIdentityAdapterTest` (8), `JwksAndIssuersTest` (5).

## 6. Low-code

| Sujet | Décision |
|---|---|
| `RemoteCodeVerifierAdapterImpl` | `POST {LOWCODE_URL}/tasks/actions`, JSON, **sans `Authorization` ni `X-Tenant`**. Le filtre OAuth2 est retiré, pas repointé : le service est ClusterIP et n'a rien pour vérifier un jeton (ADR 0009). Le paramètre `source` disparaît — il ne servait qu'à choisir un interpréteur, et il n'y en avait qu'un |
| `EtlInterpreter.translate()` | `/code?language=` → `/tasks/actions` avec `type: code`. Route DEPRECATED côté Python depuis le 2023-10-31 : **2 ans et 3 mois** de retard. `lowcode/` peut maintenant supprimer `POST /code` |
| `mode` ≠ `LanguageType` | `LowCodeLanguages` porte la table. `apache_beam` → `beam` (seul vrai renommage) ; **`ray` refusé à l'entrée**, sans appel réseau, avec une erreur qui nomme le champ `mode`. Le scheduler sait lancer du Ray, le low-code ne sait pas en *générer* le code |

Preuve : un vrai serveur HTTP (celui du JDK, aucune dépendance ajoutée) sur un vrai port —
c'est le seul moyen de prouver l'**absence** des en-têtes.

## 7. Ce que le montage k3d a renvoyé, et ce qui en est sorti

Six défauts backend ont été trouvés en montant la plateforme sur k3d. Les voici, et ce qu'ils sont
devenus — quatre corrigés, un ramené à sa vraie cause, un renvoyé à `deploy/`.

### 7.1 « Liquibase ne tourne pas, donc il n'y a aucun schéma »

Le bloqueur. Trois causes cumulées, détaillées dans le javadoc de `GraalMigrations` :
`spring.liquibase.enabled: false`, un `ProtectedLiquibaseConfiguration` sous une propriété que
personne ne pose, et **aucune DataSource JDBC** — le monolithe n'a qu'une connexion R2DBC.

`graal.systems.app.liquibase` joue les **neuf** changelogs, un par schéma, après un
`CREATE SCHEMA IF NOT EXISTS` idempotent : un seul changelog du legacy créait son schéma, et sous
contexte `local` ; sur une base fournie par l'opérateur Zalando, **personne** ne les crée.

En faisant tourner l'image, deux défauts de plus sont sortis — invisibles jusque-là parce que
**rien n'avait jamais joué ces fichiers** :

| Défaut | Détail |
|---|---|
| **Quatre changelogs maîtres référencent des fichiers qui n'existent pas** | `db.changelog-iam-updates-0-3.xml` et `-0-4.xml` (tiret au lieu du point, et les fichiers correspondants n'existent sous aucune orthographe), `db.changelog-job-updates-0.7.xml`, `db.changelog-{notification,support}-init-data.xml` |
| **Tous omettaient les changelogs de DONNÉES** | `*-init-data.xml`, `*-updates-*-data.xml` : c'est-à-dire tout le seed — rôles, permissions, types d'instance, quotas |

Pourquoi personne ne l'avait vu : ces masters vivent dans les **modules de stockage** et
n'étaient exercés que par les tests d'intégration, eux-mêmes désactivés
(`skip.integration.tests=true`). Le legacy jouait en réalité la chaîne de
`<svc>/server/…/db.changelog-master.xml`, un mince enrobage qui inclut les fichiers du module de
stockage — et **`<svc>/server` n'est plus dans le monolithe**. Les neuf listes sont désormais
alignées sur cette chaîne-là.

### 7.2 La chaîne de sécurité n'existait pas

`GraalSecurityConfig` ne portait que `@Slf4j` et `@EnableWebFluxSecurity`. En Spring Security 6,
`@EnableWebFluxSecurity` portait `@Configuration` en méta-annotation ; **en 7.1.1 elle ne le porte
plus** (vérifié au `javap` sur `spring-security-config-7.1.1.jar` : il ne reste que `@Retention`,
`@Target`, `@Documented`, `@Import`). La classe n'était donc pas un candidat du balayage, son bean
`springSecurityFilterChain` n'existait pas, et Spring Boot fournissait **sa chaîne par défaut** :
`httpBasic`, CSRF actif, `anyExchange().authenticated()`.

Mesure avant le correctif, sur l'image, contre une vraie base :

```
GET  /api/v1/tenants/graal-admin?attribute=realm  ->  401, WWW-Authenticate: Basic realm="Realm"
POST /api/v1/devices                              ->  403 (CSRF)
```

Ce n'était donc pas « une route publique mal déclarée » : **toute la sécurité multi-realm de
graal-api était du code mort**, et le correctif RBAC du §1 avec elle. Une annotation.
`SecurityChainIT` fige la règle, en plus des routes publiques elles-mêmes.

### 7.3 `PlatformDefaultConfig.metadatas` était `null`

La valeur venait de `platform-tenant.yml`, que le monolithe ne charge plus. **Chaque lecture de
locataire** (`R2dbcTenantRegistryAdapterImpl`, les trois `*TenantPlatformAdapter`) levait un
`NullPointerException` — donc la page de login, et le résolveur d'émetteur avec elle. Initialisée
à une carte vide : « aucun défaut de plateforme ».

### 7.4 TLS et SMTP

| Défaut | Correctif |
|---|---|
| Une base Zalando refuse toute connexion en clair (`hostnossl all all all reject`) | `?sslMode=${GRAAL_DB_SSL_MODE:prefer}` dans l'URL par défaut. `prefer` négocie TLS contre Spilo et retombe en clair contre le Postgres nu de `dev/compose.yaml`. La traduction vers JDBC renomme `sslMode` en `sslmode` : pgjdbc ne lit que la minuscule |
| `/actuator/health` DOWN dès que le SMTP n'est pas configuré (`mail.smtp.auth: true` en dur) | `GRAAL_SMTP_AUTH` / `GRAAL_SMTP_STARTTLS` (`false`), et le contrôle de santé du courrier s'allume avec le SMTP (`GRAAL_SMTP_HEALTH_ENABLED`) |

### 7.5 Le gabarit de job, et ce qu'il y avait derrière

Le défaut annoncé était « aucun `securityContext` ». La cause exacte est plus large : **le
scheduler fabriquait lui-même tout ce que la plateforme est censée fournir**, et chacun des trois
gestes est impossible sur le paved road.

| Geste | Où | Pourquoi c'est un 403 garanti | Après |
|---|---|---|---|
| **Créer le Namespace** | `NamespaceUtils.getOrCreateNamespace` — `"tenant-" + tenant.getId()` | `Namespace` est **cluster-scoped**, et le plan dit « aucun droit cluster-admin » | Namespace **reçu** (`graal.run.namespace` ← `GRAAL_RUN_NAMESPACE`), jamais créé. Un seul point de correction pour les six adaptateurs qui l'appelaient |
| **Créer un ServiceAccount et un RoleBinding par job** | `KubernetesJobSchedulerAdapter.prepareServiceAccountAndRbac` | Le Role `graal-scheduler` interdit `create serviceaccounts` et `rolebindings`. Et le RoleBinding visait le ClusterRole **`edit`** : chaque pod de job utilisateur pouvait modifier tout le namespace | SA `graal-runner` fourni par la plateforme (`graal.run.service-account`), et `automountServiceAccountToken: false` |
| **Créer un Secret `dockerconfigjson` par job** | même méthode | `graal-run` **ne doit recevoir aucun Secret** : c'est la décision qui protège du code utilisateur qui irait lire les clés du voisin | Supprimé. Les images de runtime vivent dans le projet Harbor **public** `graal-runtime` et se tirent anonymement. `runnerImagePullSecret` reste posable pour une installation sur registre privé |

**Effet de bord à connaître** : `EventWatcher` filtrait les événements sur
`namespace.startsWith("tenant-")`. Avec un namespace d'exécution unique, ce test est faux pour
**tous** les événements : le watcher aurait tout ignoré et aucun run n'aurait jamais changé d'état.
Il interroge maintenant `NamespaceUtils.isRunNamespace`. `RunNamespaceTest` couvre les deux
conventions.

Le `securityContext` lui-même est au §5. Le sidecar de métriques est coupé : il poussait vers
VictoriaMetrics (retiré du périmètre), portait deux secrets **sur la ligne de commande du
conteneur**, et faisait `curl -k`.

### 7.6 Le dictionnaire des variables

`backend/ENV.md` §2 dit désormais la vérité, clé par clé. Deux doublons corrigés côté application
(`GRAAL_SMTP_USER` / `GRAAL_SMTP_USERNAME`, `GRAAL_SMTP_NAMESERVERS` / `GRAAL_DNS_RESOLVERS`).
Le reste est à aligner côté chart, comme décidé.

### 7.7 Ce qui a été mesuré, en vrai

Image `graal-api:s3-securite`, `docker run --read-only --user 10001:10001 --tmpfs /tmp`, contre un
PostgreSQL 16 vierge :

| Contrôle | Résultat |
|---|---|
| Démarrage | `Started GraalApplication in 14.0 seconds` |
| Migrations | 9 changelogs joués, **8 schémas, 76 tables** |
| Seed `graal` | 49 rôles, 118 permissions, 18 types d'instance, 1 locataire — **0 utilisateur, 0 secret** |
| `/actuator/health/liveness` · `/readiness` | 200 · 200 |
| `GET /api/v1/tenants/graal-admin?attribute=realm` | **200**, `{"realm":"admin","description":"Admin tenant","name":"Admin tenant","id":"graal-admin"}` |
| Locataire inconnu, même route | **404** |
| `GET /api/v1/projects`, `/jobs`, `/me` | **401**, `WWW-Authenticate: Bearer` |

Rejoué à l'identique après les correctifs du scheduler (§7.5), avec
`GRAAL_RUN_NAMESPACE=graal-run` et `GRAAL_RUNNER_SERVICE_ACCOUNT=graal-runner` posés :
mêmes résultats, `Started GraalApplication in 19.5 s`.

## 8. Ce qui n'est PAS vérifié

- ~~**Rien n'a été confronté à un Keycloak qui tourne.**~~ **Fait au S5** (§9) : le chemin
  utilisateur complet a été mesuré sur l'image, contre le Keycloak, le Postgres et le SeaweedFS de
  `dev/compose.yaml`, avec de vrais jetons (`graal-seed`, `graal-ui` d'un realm tenant, une Identity
  `client_credentials`, une Application). Reste non confronté : l'élévation d'un administrateur
  plateforme **par le broker** (`(admin)` dans le nom), et Ceph.
- **Aucune migration Liquibase n'a été jouée** : le contexte `graal` est vérifié par une
  analyse statique des changelogs et des CSV, pas par un `update` sur une base.
- **L'appel low-code n'a pas été confronté au vrai service** : le serveur du test est un
  double. Les deux tests d'`EtlInterpreter` qui exigent un low-code sur `localhost:8000`
  restent rouges, comme avant.
- **`platform-admin` n'est exigé que sur les jetons MACHINE du realm plateforme.** Il n'est
  **pas** exigé sur les jetons d'utilisateurs de ce realm : le chemin d'élévation par le
  broker (`(admin)` dans le nom) présente le jeton du realm **tenant**, qui ne porte pas ce
  rôle. L'exiger là casserait l'élévation. À rouvrir quand ce chemin aura été éprouvé sur un
  Keycloak réel.
- **`createProject` répond 201, le contrat annonce 200.** Non corrigé : seconde addition, à
  faire avec la régénération du client front.

## 9. S5 — le coffre des locataires et le chemin utilisateur, mesurés

Le détail est dans [`../docs/adr/0015-les-secrets-d-un-locataire-sont-chiffres-en-base.md`](../docs/adr/0015-les-secrets-d-un-locataire-sont-chiffres-en-base.md)
(la décision) et `../docs/handoff/J3-11.md` (la mesure, commande par
commande). Ce qu'il faut retenir ici :

| # | Sujet | Avant | Après |
|---|---|---|---|
| 1 | **Secrets d'un locataire** | Vault (retiré) : `POST /tenants` → 501 ; `proxy-client-secret` et `agent-client-secret` **en clair** dans `s_tenant.tenant.metadata` ; `s_iam.identity.secret` en clair | Chiffrés en base (AES-256-GCM, clé par locataire dérivée de `GRAAL_SECRETS_SALT_KEY` par HKDF). Mesuré : 6 valeurs `enc:v1:` en base, 0 clair ; `GET /tenants/{id}` et la liste rendent `***` |
| 2 | **Sel absent** | Variable sans lecteur | Le démarrage s'arrête en nommant la variable (mesuré sur l'image) |
| 3 | **`PATCH /tenants/{id}`** | Réécrivait en clair ce que la lecture avait ouvert (vrai aussi avec Vault) | Rescelle en relisant la ligne : les clés scellées en base le restent |
| 4 | **Échec du provisionnement Keycloak** | Avalé (`catch` + `log.error`) : locataire créé en base sans realm, compensation jamais déclenchée | `IDENTITY_PROVISIONING_FAILED`, repropagé : la compensation supprime realm et ligne |
| 5 | **Id de locataire** | Toujours remplacé par un UUID (`X-Tenant: energie-demo` impossible) | Un slug fourni est honoré, un doublon est refusé **avant** de créer quoi que ce soit (la compensation supprime par id : elle aurait effacé l'existant) |
| 6 | **`GET /assignments?resource_type=…`** | `400 UNKNOWN` dès qu'une affectation porte `principal_type = client` — celle qu'un agent reçoit depuis le correctif du §1 | Le principal `client` est résolu (Identity, Application, ou l'id tel quel) ; le secret d'une Identity n'est jamais dans la liste |
| 7 | **`DELETE /assignments/{id}`** | `404` après avoir supprimé (un `flatMap` sur un `Mono<Void>`) | `202` |
| 8 | **Secret d'une Identity** | Rendu à tout lecteur de `GET /identities/{id}` | Vue `Internal` seulement : à la création (révélation unique), et aux administrateurs / appels internes |
| 9 | **`createUser`, `createIdentity`** | Compensation non souscrite (utilisateur / client Keycloak orphelin) | Souscrite, erreur repropagée — même correctif que `TenantManager` (J2 §4bis n°5) |

**La preuve de l'acte 7, mesurée** (locataire créé par le seed, `claire` créée par `POST /users`,
jeton `password` sur `graal-ui` du realm tenant) : une **Identity** créée par `claire`
(`POST /identities`) obtient un jeton `client_credentials` qui porte `tenant` et **pas** `user` →
classée `CLIENT` → `GET /projects/{id}` refusé (`UNAUTHORIZED`), `GET /projects` vide ; `claire`
lui affecte `Project Reader` (`principal_type = client`, `principal_id` = l'id de l'Identity) →
`200`, liste à un élément ; `DELETE /assignments/{id}` → refusé à nouveau. Une **Application**
(`POST /applications`) porte la revendication `user` : elle hérite des droits de `claire` sans
affectation propre — le modèle du legacy, conservé et désormais **mesuré**.

Deux écarts de contrat relevés, non corrigés ici : `UNAUTHORIZED` sort en **HTTP 400** (le
gestionnaire d'erreurs du module `system`, chantier 12) ; `User` sérialise `remoteUserId` en
camelCase là où `merged.yaml` dit `remote_user_id`, et `GET /me` le rend `null` alors que la base
le porte.

