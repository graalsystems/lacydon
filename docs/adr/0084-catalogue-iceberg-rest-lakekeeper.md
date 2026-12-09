# ADR 0084 — Le catalogue Iceberg de graal devient un catalogue REST standard, Lakekeeper : Trino et les runs passent par lui, avec des identifiants S3 vendus par table

**Date** : 2026-10-19 · **Statut** : **acceptée** le 2026-10-19 (décision de Vincent : « lance le lot 1 Lakekeeper ») ; la bascule suit le §5, POC k3d d'abord (critères §5) ; **étape 4 bloquée** par un critère rouge (revue de sécurité du lot 1, emplacements non bornés au namespace) ; **choix du produit remplacé** par l'[ADR 0087](0087-catalogue-iceberg-polaris-plutot-que-lakekeeper.md) (acceptée le 2026-10-23 : Polaris 1.8.0, qui ferme le critère rouge, mesuré) ·
**Portée** : `deploy/graal` (nouveaux composants `lakekeeper`, `openfga`, `opa` ; bloc `trino`), `deploy/postgres`
(deux bases), `backend/app` (`system.iceberg`, `system.sql`, RBAC du catalogue), gabarits du scheduler
(`pull-secrets-and-files`, `iceberg.catalog.sh.ftl`), images de runtime, l'infrastructure de l'exploitant (quota, NetworkPolicy) ·
**Remplace, à l'étape 4 de sa bascule (§5)** : [ADR 0020](0020-iceberg-catalogue-jdbc.md) §2, [ADR 0021](0021-decisions-de-conception-du-27-09.md)
D-O1, [ADR 0029](0029-facade-rest-iceberg-dans-graal-api.md) §4 à §7 · **Tranche** : [ADR 0032](0032-un-schema-iceberg-par-projet.md) (§4.6, option B′)

## Contexte

L'architecture en place au 2026-10-19 (`origin/main` 17f174bf) :

- **Un catalogue Iceberg JDBC** dans la base `iceberg` du PostgreSQL de graal (ADR 0020 §2).
- **Une façade REST maison** dans graal-api, `/iceberg/<locataire>/v1/**` (ADR 0029). Elle sert un
  sous-ensemble du protocole aux runs, avec un jeton de run et une signature S3 déportée bornée par
  STS au préfixe `t_<locataire>/`.
- **Trino 483 en direct sur le catalogue JDBC** (`deploy/graal/templates/trino.yaml`) :
  - `iceberg.catalog.type=jdbc` ;
  - **une clé S3 statique du bucket entier**, tous locataires confondus (`s3.aws-access-key=${ENV:ICEBERG_S3_ACCESS_KEY}`) ;
  - des règles `file` qui donnent à `graal-query` la lecture de tout le catalogue.
- **L'isolation entre locataires dans Trino** n'est pas faite par le moteur. graal-api la tient : il fait
  analyser chaque requête par `EXPLAIN (TYPE IO, FORMAT JSON)` et refuse toute table hors du schéma
  (`JdbcDataWarehouseSqlAdapter#checkPlan`). Ce contrôle dépend du format JSON du plan de Trino 483.

L'analyse du catalogue du 2026-10-19 (22 défauts, lecture du code seule) en tire quatre défauts
structurels. Aucun ne se corrige sans changer d'architecture :

1. **Le droit du catalogue ne s'applique pas au moteur.** Qui requête un entrepôt lit tout
   `t_<locataire>`, sans tenir compte de ses droits sur le catalogue (dette 42, ADR 0032 non tranchée).
2. **Deux composants portent la clé du bucket entier** : Trino et graal-api. Une fuite de l'un donne
   les tables de tous les locataires.
3. **La façade est partielle et interne.** Il lui manque :
   - `rename`, `register`, les vues, les transactions multi-tables, l'endpoint de jeton OAuth2 et `loadCredentials` ;
   - l'accès externe : aucun outil BI ni Spark de poste ne peut s'y brancher.

   Toute l'I/O S3 des runs passe par la signature de graal-api. La signature déportée a déjà coûté
   un correctif à PyIceberg (course du signataire, `bdb8b934`, image python `1d2ceb07`).
4. **Spark natif, Dask, Flink, les notebooks et RStudio ne reçoivent aucune configuration de catalogue.**

L'ADR 0020 (« Ce qui ferait changer d'avis ») et l'ADR 0029 nomment déjà ce déclencheur : une
gouvernance fine au niveau du catalogue, ou un catalogue REST tiers qui sache déléguer
l'authentification à Keycloak par locataire. Cette fiche choisit ce catalogue.

Ce qui est fixé et que la décision respecte :
- un locataire ne lit jamais un autre locataire ;
- aucune clé S3 longue durée ne part vers un run (ADR 0025, règle 9 de `backend/CLAUDE.md`) ;
- le contrat REST `/api/v1` n'évolue que de façon additive (la façade `/iceberg` est **hors contrat**) ;
- aucun objet cluster-scoped, Secret, Role ni NetworkPolicy dans `deploy/` (règle 4) ;
- images `registry.example.com/*` signées (ADR 0030) ;
- pods PSA restricted ;
- un realm Keycloak par locataire, créé à chaud par `POST /tenants`.

## Options étudiées

Recherche du 2026-10-19 ; sources datées en fin de fiche.

| Critère | **Lakekeeper** (recommandé) | Apache Polaris | Façade maison étendue |
|---|---|---|---|
| Version stable | **v0.14.1**, 2026-10-16 (v0.14.0 le 2026-10-07). **Pré-1.0** : la 0.14.0 liste 5 changements cassants | **1.8.0**, 2026-09-28 ; projet de premier niveau de l'ASF (annonce du 2026-03-05) | — (code de graal : 10 classes, 2 603 lignes sous `system/iceberg`) |
| Licence, langage | Apache-2.0, Rust. Mainteneur : Vakamo, qui vend une édition « Plus » (Cedar, contrôle d'accès par tags) | Apache-2.0, Java (Quarkus) | — |
| OIDC Keycloak | Oui. Fournisseur principal plus fournisseurs nommés `LAKEKEEPER__OPENID_PROVIDERS__<IDP_ID>__URI` : liste **statique** (variables d'environnement), essayée dans l'ordre. `REQUIRE_CONNECTED_ON_STARTUP` vaut `true` par défaut | Oui. Tenants OIDC Quarkus `quarkus.oidc.<tenant>.*`, statiques. Un realm Polaris = un tenant OIDC | Déjà fait : résolution du realm par locataire dans `GraalSecurityConfig` |
| Un realm par locataire, créé à chaud | **Non natif** : chaque realm = une variable de plus et un redémarrage. Contournement retenu au §2 : graal-api comme émetteur unique | **Non natif**, même limite | Oui |
| Autorisation | OpenFGA (≥ 1.11, testé en 1.14), hiérarchique, héritage de haut en bas ; « managed access » par namespace. Ni lignes ni masques | RBAC interne ; OPA en **préversion** (« may see breaking changes ») ; Ranger en bêta | RBAC de graal, par locataire seulement |
| Vended credentials sur S3 compatible | Oui, `flavor: s3-compat`, `sts-enabled`. **Politique de session bornée à l'emplacement de la TABLE** (code `get_sts_policy_string`, lu le 2026-10-19). Testé par l'amont sur AWS, Silo et SeaweedFS, **pas sur Ceph** | Oui (STS `AssumeRole`), mode « sans STS » pour le S3 compatible | Oui, par locataire (préfixe `t_<loc>/`), prouvé sur RGW |
| Remote signing | Oui. **L'amont le déclare non sûr sur Ceph RGW avant 19.2.6 / 20.2.4**. Le RGW de `data` est en **20.2.4 Tentacle** depuis le 2026-10-02 | **Non implémenté** (« Polaris does not implement remote signing », documentation de `main`) | Oui, c'est le mode actuel |
| Événements de changement | CloudEvents vers **NATS ou Kafka** seulement (ou journal, `LAKEKEEPER__LOG_CLOUDEVENTS`) | Écouteurs d'événements, dont OpenTelemetry (1.7.0) | Fin de run seulement |
| Trino par OPA | **Pont OPA fourni** (politiques Rego de l'amont) : catalogue, schéma, table, colonnes (`FilterColumns`, `SelectFromColumns`). Pas de filtre de ligne ni de masque | Aucun pont pour Trino : Rego à écrire | `EXPLAIN` maison |
| Register de tables existantes | Oui (endpoint `register` du protocole ; cité par la page S3 de l'amont) | Oui (protocole) | Non servi |
| Empreinte | **Non publiée** : le chart amont laisse `catalog.resources: {}`. Plus OpenFGA (Go) et OPA (Go) | JVM Quarkus, non mesurée | Nulle (dans graal-api) |
| HA, sauvegarde | Sans état ; plusieurs répliques ; PostgreSQL ≥ 15 (graal : 17). Sauvegarder **ensemble** la base du catalogue et OpenFGA ; `lakekeeper openfga reconcile` après restauration | Sans état, base relationnelle | Celle de graal-api |

**Pourquoi pas Polaris** :
- pas de remote signing ;
- un OPA en préversion, sans pont Trino : graal écrirait toutes les politiques ;
- le même verrou des realms statiques.

Polaris reste l'alternative si Lakekeeper échoue au POC sur un point bloquant. L'ASF lui donne une
gouvernance plus solide qu'un éditeur unique.

**Pourquoi pas la façade étendue** : il faudrait écrire et maintenir dans graal-api :
- un serveur REST Iceberg complet (vues, `register`, transactions, OAuth2, `loadCredentials`) ;
- une autorisation Trino par OPA, dont le Rego serait entièrement à écrire ;
- la compatibilité de chaque nouvelle version des clients.

Le coût de maintenance se voit chez l'amont : la 0.14.1 corrige encore les signatures d'écriture
d'Iceberg 1.12+. graal deviendrait éditeur de catalogue, ce qui n'est pas son métier.

## Décision

### 1. Composants

Lakekeeper devient **l'unique catalogue Iceberg** de graal. C'est un composant du chart `graal`
(namespace `graal`), désarmé par défaut (`lakekeeper.enabled: false`), et il est rendu par des gabarits
de `deploy/graal`, **pas** par le chart amont. Le chart amont, lu le 2026-10-19 :
- crée un ServiceAccount et un Secret de clé de chiffrement ;
- embarque un PostgreSQL au mot de passe `password` ;
- laisse le `securityContext` vide.

| Composant | Image (miroir Harbor, ADR 0030) | Répliques | État |
|---|---|---|---|
| `lakekeeper` (serveur + Job de migration) | `quay.io/lakekeeper/catalog` en v0.14.1 (à confirmer au miroir) | 1 au POC et en première prod, 2 ensuite | base `lakekeeper` du cluster `graal`, rôle généré par l'opérateur Zalando (ADR 0003) |
| `openfga` | `openfga/openfga` ≥ 1.11 | idem | base `openfga`, même cluster |
| `opa` + pont Lakekeeper | `openpolicyagent/opa` ; politiques `authz/opa-bridge` **de la même version que le serveur** (exigence de l'amont) | 1 | sans état |

Configuration et secrets :
- secrets du serveur : `LAKEKEEPER__SECRET_BACKEND=postgres`, `LAKEKEEPER__PG_ENCRYPTION_KEY` lu d'Infisical (`/app`) ;
- pas d'authentification Kubernetes : elle exige un ClusterRoleBinding `system:auth-delegator`, refusé par la règle 4 ;
- interface web de Lakekeeper non exposée, aucun VirtualServer : Lakekeeper est joint par son Service
  depuis `graal` (graal-api, Trino, OPA) et depuis `graal-run` (les runs) ;
- TLS : Lakekeeper ne le termine pas lui-même (« production checklist ») ; même patron que Trino si
  la revue sécurité l'exige (Issuer namespacé + sidecar), sinon HTTP interne sous NetworkPolicy, à trancher au POC.

### 2. Identité : graal-api est l'émetteur OIDC de Lakekeeper

Lakekeeper ne fait confiance qu'à **deux émetteurs statiques** :

- **graal-api, émetteur interne** (fournisseur principal) :
  - il publie `/.well-known/openid-configuration` et un JWKS sous `/iceberg/oidc` (interne, même garde « pas d'ingress » que l'ADR 0029 §8) ;
  - il signe en ES256 avec une clé **dédiée** `ICEBERG_CATALOG_SIGNING_KEY` (Infisical `/app`, graal-api seul) ;
  - il n'émet qu'après avoir vérifié **le jeton Keycloak du realm du locataire** (utilisateur, identité de job) ou **un jeton de run** (ADR 0029 §3) ;
  - JWT `aud=lakekeeper`, durée 10 min, `sub=<locataire>~<identifiant Keycloak>`, plus l'identifiant du run quand il y en a un ;
  - `LAKEKEEPER__OPENID_PROVIDERS__…__REQUIRE_CONNECTED_ON_STARTUP=false` : Lakekeeper ne dépend pas
    du démarrage de graal-api.
- **le realm `admin` de Keycloak**, pour trois clients techniques à secret dans Infisical :
  `trino-catalog` (le catalogue de Trino), `opa-bridge` (l'API des permissions) et
  `graal-catalog-admin` (graal-api, qui crée les namespaces et écrit les grants).

Pourquoi : un fournisseur par realm demanderait un redémarrage à chaque `POST /tenants`. Un seul
realm en panne bloquerait aussi le démarrage. Et le jeton Keycloak d'un realm expire en 5 min, la
limite que l'ADR 0029 §3 a déjà dû contourner.

**Les runs** passent ainsi :
- le jeton de run `grt1…` devient la **`credential` OAuth2** du client Iceberg ;
- `oauth2-server-uri` pointe sur `POST /iceberg/<locataire>/v1/oauth/tokens` de graal-api (`client_credentials`) ;
- cet endpoint rend un JWT Lakekeeper de 10 min **tant que le run est actif**, avec la même liste
  d'acceptation et le même plafond que l'ADR 0029 ;
- PyIceberg et Spark le renouvellent seuls.

Le jeton meurt donc toujours avec le run, et `/workspace/secrets/iceberg.json` garde sa forme
(`uri` = Lakekeeper, `credential`, `oauth2-server-uri`, `warehouse`).

### 3. Autorisation : OpenFGA est une projection du RBAC de graal

- **Le RBAC de graal reste la source.** Il fixe les affectations Catalog Reader / Contributor / Owner
  et l'identité de job.
- **graal-api est le seul à écrire les grants** dans Lakekeeper, sous `graal-catalog-admin` :
  - `select` pour Reader ;
  - `modify` et `create` pour Contributor ;
  - `ownership` pour Owner ;
  - posés sur le namespace du locataire, ou sur celui du projet (§4).
- Il les écrit à chaque changement d'affectation, avec une réconciliation périodique. Un grant
  orphelin est retiré.
- **« Managed access » est activé sur chaque namespace de locataire** : aucun propriétaire de table ne
  peut accorder plus loin que ce que graal a posé.
- L'interface de Lakekeeper n'étant pas exposée, personne d'autre n'écrit de grant.

### 4. Modèle warehouse / namespace

| Niveau Lakekeeper | graal | Pourquoi |
|---|---|---|
| Projet | **un par installation** (`LAKEKEEPER__DEFAULT_PROJECT_ID`) | un catalogue Trino désigne UN warehouse (`iceberg.rest-catalog.warehouse`) ; un projet par locataire imposerait un catalogue Trino par locataire |
| Warehouse | **un par environnement**, `graal`. Bucket `graal-iceberg` (dev) ou `graal-iceberg-prod`. Profil `s3-compat`, `sts-enabled: true`, `sts-role-arn` = rôle RGW de la plateforme, `path-style-access: true`, `remote-signing-enabled: false` au départ (§4.5), `delete-profile` **soft** | les catalogues dynamiques de Trino 483 sont « experimental only » (documentation 483) : pas de catalogue Trino par locataire (ADR 0032 option D) |
| Namespace de 1ᵉʳ niveau | **un par locataire**, `t_<locataire>`, propriété `location=s3://<bucket>/t_<locataire>/` | même nom et même préfixe qu'aujourd'hui (`TenantSchemas`) : migration sans copie, politiques S3 inchangées |
| Sous-namespace | **un par projet**, `t_<locataire>.p_<id court>` (§4.6) | héritage OpenFGA de haut en bas ; Trino `nested-namespace-enabled=true` |
| Table | inchangée | identifiants insensibles à la casse dans Lakekeeper : un doublon de casse est refusé à l'enregistrement |

#### 4.5 Données : identifiants vendus par table, signature en second

- **Mode par défaut : vended credentials STS.**
  - Lakekeeper fait `AssumeRole` sur le RGW avec une **politique de session limitée à l'emplacement de la table** (`bucket/<clé de la table>/*`, `ListBucket` conditionné au préfixe) ;
  - les actions sont `GetObject` et `GetObjectVersion` en lecture, plus `PutObject`, `AbortMultipartUpload` et `ListMultipartUploadParts` en écriture, plus `DeleteObject` si la suppression est permise ;
  - c'est le mécanisme prouvé par graal sur RGW (ADR 0029 §5), **resserré du locataire à la table**.
- **La politique du bucket reste exigée** (Deny `x-amz-copy-source`, ACL non privées, `x-amz-grant-*`,
  `PutObjectAcl`). Sous STS seul, une ACL publique sur son propre préfixe passait encore (mesuré le
  2026-10-02). graal-api continue de la poser tant qu'il garde la clé de l'entrepôt. Au retrait de la
  façade (étape 6 du §5), elle devient un geste de plateforme (§6).
- **Remote signing désactivé** jusqu'à ce que le POC remesure sur RGW 20.2.4 les sept attaques de
  `TenantS3IsolationRgwTest`. Celui-ci a été écrit contre 19.2.0, qui ne vérifiait pas les `x-amz-*`
  non signés. Aucun client retenu n'en a besoin :
  - Trino 483 ne documente que les identifiants vendus ;
  - DuckDB ne fait pas de remote signing (documentation de Lakekeeper) ;
  - Spark et PyIceberg font les deux.
- **La clé du bucket entier ne vit plus que dans Lakekeeper** : elle sort de Trino à l'étape 4 et de
  graal-api à l'étape 6. C'est un compte RGW dédié (§6).

#### 4.6 Proposition pour trancher l'ADR 0032

**Option B′ : un projet = un sous-namespace `t_<locataire>.p_<id court>`**. Le namespace parent
`t_<locataire>` est le **partagé** du locataire.

| Point | Option B de 0032 (catalogue JDBC) | B′ sur Lakekeeper |
|---|---|---|
| Nom Trino | `t_<loc>__<projet>` | `"t_<loc>.p_<court>"` (namespace imbriqué) |
| Droits | `/catalog/*` sur le projet, contrôle du plan sur un ensemble de schémas | grant OpenFGA sur le sous-namespace ; `select` sur le parent pour le partagé |
| Stockage | politique de session STS qui liste deux préfixes | **rien à faire** : les identifiants sont déjà vendus par table |
| Déplacer une table vers un projet | renommage plus **recopie** des fichiers (CTAS), parce que la politique STS suit le préfixe | renommage ou déplacement de namespace par l'API de la 0.14.0 (métadonnées seules). Les fichiers restent où ils sont : l'identifiant vendu suit l'emplacement de la table, **pas de recopie** |
| Coût | 4 à 6 j | estimé à 2 à 3 j **après** la bascule : projection des grants par projet, portée de l'entrepôt dans la console, preuve de refus croisé |

**Modification de 0032, appliquée le 2026-10-19 à l'acceptation de cette fiche** :
- statut « remplacée par 0084 §4.6 (option B′) » ;
- la recommandation « A d'ici là » reste vraie **jusqu'à l'étape 5 du §5** ;
- l'option B devient « B′ sur Lakekeeper ».

0032 porte désormais ce statut ; son texte d'options est conservé tel quel.

### 5. Plan de bascule : étapes réversibles derrière un drapeau

Drapeau de graal-api : `graal.iceberg.catalog = jdbc | rest` (défaut `jdbc`). Chart :
`lakekeeper.enabled` et `trino.catalog.type: jdbc | rest`.

| # | Étape | Retour arrière |
|---|---|---|
| 0 | **POC sur k3d** (pile A, RGW **20.2.4** en conteneur), critères ci-dessous. Aucun changement sur dev | sans objet |
| 1 | `lakekeeper.enabled: true` sur dev ; namespaces créés par graal-api ; grants projetés. Trino et les runs restent en JDBC | `enabled: false`, bases conservées |
| 2 | **Enregistrement en ombre** : pour chaque ligne de `iceberg_tables`, `register` dans Lakekeeper avec le `metadata_location` courant. **Aucune donnée copiée** : nombre d'objets du bucket inchangé, mêmes snapshots. JDBC reste maître | supprimer les enregistrements **sans purge** (`purgeRequested=false`, `delete-profile` soft) |
| 3 | **Second catalogue Trino `iceberg_rest`**, en lecture, sur Lakekeeper : OAuth2, identifiants vendus, OPA. On compare les résultats aux requêtes de `iceberg` (JDBC) | retirer le catalogue |
| 4 | **Bascule** :<br>1. gel des écritures de quelques minutes (façade en lecture seule, runs Iceberg refusés en 503 nommé) ;<br>2. ré-enregistrement des tables dont le `metadata_location` a changé depuis l'étape 2 ;<br>3. drapeau à `rest` : les runs reçoivent Lakekeeper, `iceberg` passe en `type=rest` et `TRINO_S3_*` quittent Trino.<br>La base `iceberg` est **gelée**, pas supprimée | drapeau à `jdbc`, puis **réconciliation inverse** : écrire dans `iceberg_tables` le dernier `metadata_location` de Lakekeeper pour chaque table modifiée ou créée après la bascule. Ce script est écrit et rejoué au POC **avant** l'étape 4 |
| 5 | OPA prouvé sur dev : retrait du contrôle `EXPLAIN (TYPE IO)`, devenu une défense en double ; puis B′ (§4.6) | remettre le contrôle (code conservé jusqu'à cette étape) |
| 6 | Deux semaines sans retour arrière : retrait de la façade REST (routes `/iceberg/<loc>/v1/**` sauf `oauth/tokens` et OIDC), des clés `GRAAL_ICEBERG_S3_*` et `GRAAL_ICEBERG_JDBC_*` de graal-api, de l'init-container `iceberg-catalog` ; la base `iceberg` est archivée | à partir d'ici, revenir demande une nouvelle fiche |

Prod : mêmes étapes, **après** la dérogation de quota (§6.1), synchronisées par Vincent (règle 5).

**Critères du POC (étape 0), tous mesurés, avec la commande qui les rejoue** :

1. Les trois images sont en miroir Harbor, Trivy CRITICAL 0, signées. Les pods passent PSA
   restricted, rootfs en lecture seule, sans jeton de SA. `deploy/check-charts.sh` vert, aucun Secret rendu.
2. Lakekeeper accepte le JWT de graal-api pour **deux locataires de deux realms**.
   - Il refuse un jeton Keycloak de realm de locataire présenté directement (401).
   - Il refuse le jeton du locataire A sur le namespace de B (403).
   - Un nouveau locataire créé par `POST /tenants` fonctionne **sans redémarrer** Lakekeeper.
3. Identifiants vendus sur RGW 20.2.4 :
   - `AssumeRole` passe ;
   - avec les identifiants de la table X, lire une autre table, copier depuis un autre locataire et poser une ACL publique sont refusés (403) ;
   - **un envoi multipart de 100 Mo passe**. Le RGW évalue `CreateMultipartUpload` sur l'ARN du bucket
     (mesure de graal, ADR 0029 §5), alors que la politique de session de Lakekeeper ne vise que
     `bucket/clé*` : c'est le **risque n° 1** du POC.
4. Trino 483 en `type=rest`, OAuth2 et identifiants vendus lit une table enregistrée. Avec le contrôle
   `EXPLAIN` **désactivé** :
   - un utilisateur de A ne lit pas une table de B ;
   - `SHOW SCHEMAS` est filtré.

   Le pont OPA décide sur l'utilisateur de session que graal-api impersonne : l'utilisateur réel, et
   plus `graal-query`.
5. `register` des tables de la pile A (`temperature_quotidienne`, `preuve_facade`, `preuve_sts`) :
   même nombre de lignes et même snapshot courant ; nombre d'objets du bucket inchangé.
6. Clients :
   - un run PyIceberg de `graal-run`, avec le jeton de run comme `credential`, crée, ajoute et relit, **y compris après 15 min** (renouvellement du jeton) ;
   - Spark local `spark.table("graal.t_x.t")` ;
   - Flink et DuckDB en lecture, en option.
7. Empreinte mesurée (`kubectl top`), au repos et sous 10 ajouts PyIceberg parallèles. Les limites
   du chart en découlent.
8. Retour arrière répété : une écriture après la bascule, retour à JDBC, la donnée est lisible.
9. Restauration : PITR du cluster PostgreSQL (WAL-G, `docs/runbooks/restauration-postgres.md`), puis
   `lakekeeper openfga reconcile`. Mêmes grants, mêmes tables.

Un critère rouge (2, 3 ou 4) arrête la bascule. Selon le cas, c'est un correctif amont (une PR
Lakekeeper sur la politique de session), Polaris, ou le statu quo.

### 6. Gestes hors de ce dépôt (liste ; aucun n'est fait ici)

| # | Geste | Où | Qui |
|---|---|---|---|
| 6.1 | **Dérogation de quota** du namespace `graal` en prod (11,2 / 12 CPU de limites et ~21,6 / 24 Gi au 2026-10-17). Budget prévisionnel des limites, **à remplacer par la mesure du critère 7** : Lakekeeper 0,5 CPU / 512 Mi, OpenFGA 0,5 / 512 Mi, OPA 0,25 / 256 Mi, plus le Job de migration (ponctuel). Soit **+1,25 CPU / +1,25 Gi** à une réplique, **+2,25 / +2,25 Gi** à deux. Demande proposée : **14 CPU / 27 Gi**. Dev : même calcul contre son quota | la configuration de l'exploitant (et dev) | PR infra, action de Vincent |
| 6.2 | NetworkPolicy : entrée `graal-run → graal` sur le port de Lakekeeper, sortie symétrique de `graal-run`. Si Lakekeeper écoute sur **8080** (port déjà ouvert pour graal-api), il n'y a pas de geste, mais l'ouverture reste aussi large qu'aujourd'hui. Port dédié 8181 recommandé | `values-graal-{dev,prod}.yaml` (`extraIngress`), `values-graal-run-{dev,prod}.yaml` | PR infra |
| 6.3 | RGW : un **compte dédié** `graal-lakekeeper-{dev,prod}`, propriétaire de l'accès au bucket. Le rôle `graal-iceberg-tenant[-prod]` doit lui faire confiance (`radosgw-admin role update`). À l'étape 6, la politique du bucket est posée par ce geste, et `graal-trino-*` est révoqué | Ceph de `data` | action de Vincent |
| 6.4 | Infisical (`/app`, dev puis prod) : `LAKEKEEPER_PG_ENCRYPTION_KEY`, `LAKEKEEPER_S3_ACCESS_KEY_ID` / `_SECRET_ACCESS_KEY` (compte 6.3), `ICEBERG_CATALOG_SIGNING_KEY` (ES256), `OPENFGA_PRESHARED_KEY`, secrets des trois clients techniques du realm `admin` | Infisical | action de Vincent |
| 6.5 | Aucun objet cluster-scoped, aucun ClusterRoleBinding : l'authentification Kubernetes de Lakekeeper reste éteinte | — | — |

Côté graal (hors fiche, à planifier) :
- les miroirs d'images de la CI des trois images ;
- les bases `lakekeeper` et `openfga` dans `deploy/postgres` ;
- les gabarits `deploy/graal` ;
- l'endpoint de jeton et le JWKS dans graal-api ;
- la configuration `graal` injectée par le scheduler dans Spark, Flink, PyIceberg, Dask et les notebooks.

## Conséquences

- **Une seule source de vérité technique.** Trino, les runs, et demain les outils externes, lisent le
  même catalogue au protocole standard. La synchronisation du catalogue métier `s_meta` se fait par
  **réconciliation périodique de graal-api** (liste des namespaces et des tables) en plus de la fin
  de run. Les CloudEvents de Lakekeeper exigent NATS ou Kafka, absents de la plateforme : un bus
  d'événements est une décision ultérieure, avec son coût de quota.
- **Le droit est appliqué par le moteur.** Trino décide par OPA sur les grants que graal a projetés.
  Le contrôle `EXPLAIN` maison, lié au format du plan de Trino 483, disparaît à l'étape 5.
- **La surface de la clé du bucket diminue** : elle passe de deux composants (Trino, graal-api) à un
  seul (Lakekeeper). Un run reçoit des identifiants STS d'une heure au plus
  (`sts-token-validity-seconds`), bornés à **une table**, au lieu d'un signataire borné au locataire.
  Toute l'I/O des runs cesse de passer par graal-api. **Nouveau risque** : un run garde des
  identifiants S3 valables jusqu'à leur expiration, même après la fin du run. La façade actuelle
  coupe à 20 s. Pour en réduire l'effet :
  - `sts-token-validity-seconds` est fixé à **900 s** ;
  - les identifiants restent bornés à une table, sous la politique du bucket.
- **Filtres de ligne et masques de colonne** : Trino 483 les prend en charge par OPA
  (`opa.policy.row-filters-uri`, `opa.policy.column-masking-uri`, un seul masque par colonne). Ni le
  pont de Lakekeeper ni OpenFGA ne les fournissent, et les tags de gouvernance de Lakekeeper ne pèsent
  sur l'accès qu'avec Cedar, réservé à Lakekeeper Plus. Les masques sont donc du **Rego écrit par
  graal**, servi par le même OPA, à partir de la classification de `s_meta` (lot gouvernance, hors fiche).
- **Dépendance à un logiciel pré-1.0 et à un éditeur unique** (Vakamo). Une montée de version est un
  chantier : changements cassants à la 0.14.0, politiques OPA à redéployer avec le serveur. graal
  épingle une version et rejoue les critères 2 à 6 à chaque montée.
- **Trino 484 est publié** (2026-10-15). Les propriétés `iceberg.rest-catalog.*` citées sont
  identiques dans la documentation 484, lue le 2026-10-19. La montée reste un chantier séparé (image
  dérivée, ADR 0030).
- La sauvegarde ne change pas de nature : les bases `lakekeeper` et `openfga` vivent dans le cluster
  PostgreSQL de graal, sous le même WAL-G. Un même point de restauration sert les deux, comme l'exige
  l'amont.

**Configuration Trino visée (étape 4)**, noms vérifiés dans la documentation de Trino 483 :

```properties
connector.name=iceberg
iceberg.catalog.type=rest
iceberg.rest-catalog.uri=http://graal-lakekeeper:8181/catalog
iceberg.rest-catalog.warehouse=graal
iceberg.rest-catalog.security=OAUTH2
iceberg.rest-catalog.oauth2.credential=${ENV:TRINO_CATALOG_CLIENT}
iceberg.rest-catalog.oauth2.server-uri=<keycloak>/realms/admin/protocol/openid-connect/token
iceberg.rest-catalog.oauth2.scope=lakekeeper
iceberg.rest-catalog.vended-credentials-enabled=true
iceberg.rest-catalog.nested-namespace-enabled=true
fs.s3.enabled=true
s3.endpoint=<RGW>
s3.region=us-east-1
s3.path-style-access=true
# access-control.properties
access-control.name=opa
opa.policy.uri=http://graal-opa:8181/v1/data/trino/allow
opa.policy.batched-uri=http://graal-opa:8181/v1/data/trino/batch
```

**Clients des runs** (même catalogue `graal` partout) :

| Client | Configuration |
|---|---|
| Spark | `spark.sql.catalog.graal.type=rest`, `uri`, `warehouse`, `credential`, `oauth2-server-uri`, `header.X-Iceberg-Access-Delegation=vended-credentials` |
| PyIceberg | `RestCatalog(uri=…, warehouse=…, credential=…, **{"oauth2-server-uri": …})` |
| Flink | `iceberg-flink-runtime` avec `catalog-type=rest`. L'image est en Iceberg 1.12.0, Trino en 1.11.0 : écart à suivre |
| DuckDB | extension `iceberg`, `CREATE SECRET (TYPE ICEBERG, CLIENT_ID, CLIENT_SECRET, OAUTH2_SERVER_URI)`, identifiants vendus seulement |

## Ce qui ferait changer d'avis

- **Un critère 2, 3 ou 4 du POC rouge sans correctif amont en vue** : Polaris (au prix d'un Rego
  Trino à écrire), ou le statu quo durci (façade étendue) si le besoin de catalogue externe recule.
- **Un realm Keycloak unique pour tous les locataires** (changement de modèle d'identité) : Lakekeeper
  pourrait valider directement les jetons Keycloak, et l'émetteur interne de graal-api deviendrait inutile.
- **Des catalogues dynamiques stables dans Trino**, plus un besoin de stockage par locataire (ADR 0020
  §1, « l'object storage du locataire ») : un warehouse par locataire, un catalogue Trino par
  warehouse.
- **Un bus d'événements accepté sur la plateforme** (NATS) : la réconciliation périodique céderait la
  place aux CloudEvents de Lakekeeper.
- **Une fonction indispensable passée dans l'édition Plus** (déjà le cas de Cedar et du contrôle
  d'accès par tags), ou un rythme de changements cassants intenable : Polaris.

## Mise en œuvre du lot 1 (2026-10-19) — écarts au texte et mesures

La fiche est appliquée telle quelle, sauf les points ci-dessous, tous tranchés par une mesure ou une
lecture du code de l'amont (v0.14.1). Détail, preuves et gestes : `docs/handoff/catalogue-lakekeeper.md`.

| # | Texte de la fiche | Mise en œuvre | Pourquoi |
|---|---|---|---|
| 1 | graal-api, fournisseur **nommé** avec `REQUIRE_CONNECTED_ON_STARTUP=false` (§2) | graal-api est le fournisseur **principal** (`LAKEKEEPER__OPENID_PROVIDER_URI`), donc requis au démarrage | (a) un fournisseur nommé injoignable au démarrage est SAUTÉ et jamais réessayé avant le redémarrage suivant, et si tous le sont Lakekeeper refuse de démarrer (`service/authn.rs`, `build_oidc_authenticators`) : Lakekeeper tournerait sans accepter un seul jeton ; un fournisseur requis fait redémarrer le pod jusqu'à ce que graal-api réponde — l'état qui se répare seul. (b) Le pont OPA de l'amont préfixe l'utilisateur Trino par `oidc~` (`trino/user.rego`), l'identifiant du fournisseur principal |
| 2 | Clients techniques `trino-catalog`, `opa-bridge`, `graal-catalog-admin` dans le realm `admin` (§2) | `trino-catalog` et `opa-bridge` reçoivent leur jeton de graal-api (`POST /iceberg/oidc/token`, secrets `LAKEKEEPER_TRINO_CLIENT_SECRET`, `LAKEKEEPER_OPA_CLIENT_SECRET`) ; pas de `graal-catalog-admin` : graal-api signe pour lui-même (`oidc~graal-api`, amorcé `operator`, déclaré instance admin) | Un second fournisseur requis doublerait les dépendances de démarrage (point 1). La réconciliation du realm `admin` (ADR 0034) ne crée pas un client confidentiel ajouté après le premier import : trois gestes Keycloak de moins par environnement. Aucune confiance nouvelle : qui tient la clé de graal-api peut déjà signer pour tout locataire |
| 3 | Image du pont OPA (§1, critère 1) | Image OPA copiée octet pour octet ; politiques de l'amont **dans le chart** (ConfigMap, `SHA256SUMS` rejoué par `check-charts.sh`) + une règle de graal (`ImpersonateUser` par `graal-api` vers `<locataire>~<id>` seulement) | Les trois digests sont connus avant le merge et épinglés dès ce lot ; « même version que le serveur » se lit dans le dépôt |
| 4 | Critère 2 : « refuse le jeton du locataire A sur le namespace de B (403) » | Lakekeeper rend **404** | Lakekeeper ne dit pas qu'un namespace qu'on ne voit pas existe : refus sans oracle d'existence, plus strict que 403 |
| 5 | Écriture des grants « à chaque changement d'affectation » (§3) | Écrits à l'USAGE (émission d'un jeton, requête SQL, cache 60 s) et **réconciliés** toutes les 5 min (réplique leader) : un grant dont le principal a perdu le droit est retiré | Le contexte `iam` n'émet pas d'événement d'affectation vers `system` ; le brancher touche des fichiers d'un autre périmètre. À faire : l'événement, pour ramener le délai de révocation de 5 min à zéro |
| 6 | Compte RGW dédié dès l'étape 1 (§6.3) | Possible dès l'étape 6 seulement, sinon le compte de l'entrepôt (`graal-trino-<env>`) | Un compte non propriétaire du bucket a besoin d'un `Allow` dans la politique du bucket ; or graal-api RÉÉCRIT cette politique toutes les heures (`TenantS3Isolation#ensureBucketPolicy`, `Deny` seuls) tant qu'il garde la façade |
| 7 | Dérogation de quota prod (§6.1) | Déjà faite (2026-10-19) : la plateforme hôte porte dev et prod à 24 CPU / 48 Gi de limites ; `check-quota.py` avec le catalogue armé : dev 11,05/24, prod 14,75/24 | — |
| 8 | Jobs SQL | Principal technique `<locataire>~graal-sql-jobs`, `select` sur son seul namespace | L'équivalent de `graal-query`, borné au locataire par le moteur ; le droit de lancer le job reste vérifié par graal-api |
| 9 | Pont OPA de l'amont tel quel (§1) | Une deuxième règle de graal : `SetSystemSessionProperty` permis pour `query_max_run_time` seul, aux utilisateurs de locataire | graal-api pose ce plafond sur chaque connexion ; le pont amont n'accorde aucune propriété système : **toute** requête échouait avant planification (POC k3d du 2026-10-19, journal des décisions d'OPA) |
| 10 | Enregistrement et retour arrière « par graal-api » (§5) | Aucune route : drapeaux `shadowRegister` (écrase si la façade est gelée), `reverse` (retour arrière, mode jdbc seulement), joués par la passe périodique sur la réplique leader de SA propre élection | Une route d'administration hors contrat est refusée par `RoutesOutsideContractTest` (la liste ne peut que baisser) ; le geste passe par git et ArgoCD comme tout le reste (règle 5) |

**Mesures du risque n° 1 (§5, critère 3)**, RGW en conteneur (`dev/k3d/lakekeeper/rgw.sh`), politique de
session de Lakekeeper reproduite octet pour octet (`politique-session-rgw.py`) : envoi multipart de
100 Mo **accepté sur 20.2.4** (18/18 contrôles), **refusé sur 19.2.0** (`CreateMultipartUpload` 403).
Puis de bout en bout, identifiants VENDUS par Lakekeeper sur 20.2.4 (`sonde.sh`) : 100 Mo en multipart
acceptés, liste chez un autre locataire, écriture hors de la table et ACL publique refusées (403). Le
RGW de `data` est en 20.2.4 depuis le 2026-10-02 : le risque est levé par la version. **Non mesuré** :
le RGW réel de `data` (commande prête, handoff §3).

## Revue de sécurité du lot 1 (2026-10-20) — correctifs et critère rouge

Revue de l'orchestrateur sur `feat/catalogue-lakekeeper` : 1 bloquant, 4 majeurs, 7 mineurs, 2 questions
à mesurer. Mesures sur la pile de la sonde (`dev/k3d/lakekeeper/sonde.sh --securite`, Lakekeeper
v0.14.1, OPA 1.19.1, Trino 483, RGW 20.2.4) ; preuves avec graal-api : `poc-k3d.py`.

| # | Constat | Correctif |
|---|---|---|
| B1 | OPA sur 8181 (port de Lakekeeper ouvert aux runs), API ouverte : `GET /v1/data/configuration` rendait le secret d'opa-bridge (donc un `security_admin`), `PUT /v1/policies` remplaçait les règles | OPA sur **8182**, hors de `GRAAL_RUN_NETWORK_POLICY_PLATFORM_PORTS` ; `--authentication=token --authorization=basic` + `system.authz` (`files/opa-bridge/graal/authz.rego`) : seules `POST /v1/data/trino/{allow,batch}` et `GET /health`. Sortie de `graal-run` vers `graal` : `podSelector: {app: graal-lakekeeper}` (geste G2) |
| M2 | `reverse()` recopiait tout `metadata_location` | Seulement `t_<locataire existant>` ; metadata.json, `location` et propriétés d'emplacement sous le namespace ; chaque snapshot postérieur à la bascule passe le contrôle de la façade fichier par fichier ; tout écart en échec |
| M3 | CTAS des jobs SQL écrit sous graal-api (operator) | Mode rest : sous `<locataire>~graal-sql-jobs` (`select`, `create`, `modify` sur son seul namespace) ; contrôle EXPLAIN toujours fait pour un CTAS. **Mesuré** : Trino parle à Lakekeeper sous SON identité (`trino-catalog`), jamais sous celle de la session (« `can_create_table` forbidden » sans droit) — `trino-catalog` reçoit donc `create`+`modify` sur l'entrepôt, et c'est OPA qui borne chaque session (CTAS chez un autre locataire : `Access Denied`) |
| M4 | Échange RFC 8693 des clients techniques sans fin ni secret | Refusé (client_credentials seul) ; Trino en `oauth2.token-exchange-enabled=false` : Iceberg redemande alors par client_credentials (lu dans `OAuth2Util`, iceberg 1.11) |
| M5 | Seules les affectations du namespace étaient réconciliées | **Mesuré** : Lakekeeper donne l'ownership au créateur d'une table, d'une vue, d'un sous-namespace. Réconciliés : seul un principal tenant `/catalog/delete` garde une ownership ; tout autre grant d'objet est retiré ; locataire supprimé : tous ses grants retirés |
| m6 | Échange d'un jeton de run sans borne | Refusé si `graal_run_iat` + durée de vie maximale du jeton de run est dépassé |
| m7 | 409 : retraits perdus, droits marqués frais | Relecture et rejeu de l'écart, une fois ; un second 409 remonte |
| m8 | Mode jdbc : jetons Lakekeeper et port 8181 ouverts aux runs | 501 `feature_disabled` ; port ouvert aux runs en mode rest seulement |
| m9 | HTTP d'OpenFGA sur 8080 (port de graal-api, ouvert aux runs) | HTTP coupé, sondes gRPC |
| m10 | STS sans rôle ; profil d'entrepôt figé | `fail` du chart ; écart du profil existant journalisé en ERREUR |
| m11 | Rotation de la clé de l'émetteur | `ICEBERG_CATALOG_PREVIOUS_SIGNING_KEY` publiée dans le JWKS (jamais signante) ; durée plafonnée à 1 h |
| m12 | `register` créait n'importe quel namespace | Seulement `t_<locataire existant>`, créé comme `ensureTenantNamespace` |
| Q1 | `DESCRIBE OUTPUT` passe-t-il par `SelectFromColumns` ? | **Oui, mesuré** : B → `Access Denied: Cannot select from columns […]` sur la table de A |

### Critère ROUGE : l'emplacement d'une table n'est pas borné à son namespace

**Mesuré sur v0.14.1** (sonde, 2026-10-20 et 2026-10-21) :
- un utilisateur A, `create` sur `t_A`, crée une table de `t_A` dont la `location` est sous `t_B/` → **200** ;
- il enregistre (`register`) dans `t_A` un metadata.json que Lakekeeper ne connaît pas, rangé sous `t_B/`
  → **200**, et **lit un objet de B** avec les identifiants vendus pour sa table ;
- refusés en revanche : une location égale à, ou sous, celle d'une table existante (`LocationAlreadyTaken`),
  et le metadata.json d'une table déjà enregistrée (même `table-uuid`) ;
- un entrepôt à préfixe (`key-prefix`) refuse toute location hors de lui (« not a valid sublocation of
  the storage profile ») — la frontière existe, au niveau de l'ENTREPÔT seulement.

Le `register` et la création passent par Lakekeeper directement (PyIceberg, Spark, Trino), pas par
graal-api : graal ne peut pas l'empêcher. Il le **signale** (journal ERREUR à chaque passe de
réconciliation) sans agir (supprimer la table purgerait des objets qui peuvent être ceux de B).
**Conséquence : l'étape 4 de la bascule (runs et Trino sur Lakekeeper) est BLOQUÉE**, comme le prévoit
§5 pour un critère rouge. Les étapes 1 à 3 restent sûres : en mode jdbc aucun run ni utilisateur ne
reçoit de jeton Lakekeeper (point m8), et Trino ne lit le catalogue d'ombre qu'en lecture, sous les
règles du mode jdbc. Sorties, à trancher dans une fiche : (a) une option amont qui borne l'emplacement
d'un tabulaire à celui de son namespace (à demander à Lakekeeper, avec la mesure) ; (b) un entrepôt par
locataire (`key-prefix` = `t_<locataire>`), ce qui exige un catalogue Trino par locataire ; (c) un
correctif local de Lakekeeper. Exposition résiduelle même avec (a) : aucune tant que tous les objets
sous `t_B/` appartiennent à une table enregistrée — l'étape 2 doit finir sans échec autre qu'orphelin.

Autre résidu, nommé : l'identité Trino propre de graal-api (`graal-api` → `oidc~graal-api`, operator)
peut tout ; aucun chemin de graal-api ne l'utilise en mode rest (sessions ouvertes sous l'appelant ou le
principal des jobs SQL).

## Sources (consultées le 2026-10-19)

- Lakekeeper :
  - versions : [releases GitHub](https://github.com/lakekeeper/lakekeeper/releases) (v0.14.1 du 2026-10-16, v0.14.0 du 2026-10-07, changements cassants de la 0.14.0) ;
  - licence, langage, NATS / Kafka, OPA : [README](https://github.com/lakekeeper/lakekeeper) ;
  - [authentification](https://docs.lakekeeper.io/docs/latest/authentication/) (fournisseurs multiples, Keycloak, authentification Kubernetes et `system:auth-delegator`) ;
  - [configuration](https://docs.lakekeeper.io/docs/latest/configuration/) (`LAKEKEEPER__OPENID_PROVIDERS__<IDP_ID>__*`, `LAKEKEEPER__AUTHZ_BACKEND`, NATS / Kafka, `LAKEKEEPER__DEFAULT_PROJECT_ID`, `x-project-id`) ;
  - [concepts](https://docs.lakekeeper.io/docs/latest/concepts/) (projet, warehouse, namespaces imbriqués) ;
  - [stockage](https://docs.lakekeeper.io/docs/latest/storage/) (réserve sur Ceph RGW avant 19.2.6 / 20.2.4) et [S3](https://docs.lakekeeper.io/docs/latest/storage-s3/) (`flavor`, `sts-enabled`, `sts-role-arn`, `remote-signing-enabled`, `allow-alternative-protocols` « via the register endpoint ») ;
  - code de la politique de session : [`crates/lakekeeper/src/service/storage/s3.rs`](https://github.com/lakekeeper/lakekeeper/blob/main/crates/lakekeeper/src/service/storage/s3.rs) (`get_sts_policy_string`, `permission_to_actions`, branche `main`) ;
  - [autorisation](https://docs.lakekeeper.io/docs/latest/authorization/) et [OpenFGA](https://docs.lakekeeper.io/docs/latest/authorization-openfga/) (≥ 1.11, héritage, managed access, `openfga reconcile`) ;
  - [pont OPA](https://docs.lakekeeper.io/docs/latest/opa/) ;
  - [moteurs](https://docs.lakekeeper.io/docs/latest/engines/) (propriétés Trino, Spark, PyIceberg, DuckDB ; DuckDB sans remote signing) ;
  - [production](https://docs.lakekeeper.io/docs/latest/production/) et [pièges](https://docs.lakekeeper.io/docs/latest/gotchas/) (PostgreSQL ≥ 15) ;
  - [disposition du stockage](https://docs.lakekeeper.io/docs/latest/storage-layout/) (propriété `location` de namespace) ;
  - [tags](https://docs.lakekeeper.io/docs/latest/tags/) (préversion ; sans effet sur OpenFGA) ;
  - [valeurs du chart](https://github.com/lakekeeper/lakekeeper-charts/blob/main/charts/lakekeeper/values.yaml).
- Trino :
  - [catalogue REST, documentation 483](https://trino.io/docs/483/object-storage/metastores.html) ;
  - [OPA, documentation 483](https://trino.io/docs/483/security/opa-access-control.html) ;
  - [gestion des catalogues, documentation 483](https://trino.io/docs/483/admin/properties-catalog.html) (« experimental only ») ;
  - [notes de version](https://trino.io/docs/current/release.html) (484 du 2026-10-15).
- Apache Polaris :
  - [téléchargements](https://polaris.apache.org/downloads/) (1.8.0 du 2026-09-28) ;
  - [annonce de l'ASF](https://news.apache.org/foundation/entry/the-apache-software-foundation-graduates-two-open-source-projects-from-incubator) (projet de premier niveau) ;
  - [fournisseurs d'identité, 1.7.0](https://polaris.apache.org/releases/1.7.0/managing-security/external-idp/) ;
  - [OPA, 1.7.0](https://polaris.apache.org/releases/1.7.0/managing-security/external-pdp/opa/) (préversion) ;
  - [identifiants vendus, `main`](https://github.com/apache/polaris/blob/main/site/content/in-dev/unreleased/vended-credentials.md) (« Polaris does not implement remote signing »).
- Ceph :
  - [STS](https://docs.ceph.com/en/reef/radosgw/STS/) (droits effectifs = intersection de la politique du rôle et de la politique de session) ;
  - version du RGW de `data` : la documentation de l'exploitant (Tentacle 20.2.4, mesurée le 2026-10-02) ;
  - CVE-2026-54330 (vérification SigV4 du RGW) corrigée en 19.2.6 / 20.2.4 : la documentation de l'exploitant, qui cite l'[annonce Ceph](https://ceph.io/en/news/blog/2026/v20-2-4-v19-2-6-combo-released/) (**non relue ici**).
- graal :
  - `deploy/graal/templates/trino.yaml` et `values*.yaml` (bloc `trino`) ;
  - `docs/handoff/sql-trino-iceberg.md` et `docs/handoff/gestes-vincent-iceberg.md` (STS posé sur les RGW de dev et prod le 2026-10-05) ;
  - analyse du catalogue du 2026-10-19 (session de l'orchestrateur, non versionnée) ;
  - quota prod : mémoire de l'orchestrateur, release du 2026-10-17, **à remesurer** par `deploy/check-quota.py` avant la PR infra.
