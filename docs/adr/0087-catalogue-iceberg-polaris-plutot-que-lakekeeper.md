# ADR 0087 — Le catalogue Iceberg REST de graal est Apache Polaris, pas Lakekeeper : le critère rouge de l'ADR 0084 est fermé par l'amont, mesuré

**Date** : 2026-10-23 · **Statut** : **acceptée** le 2026-10-23 (Vincent : « ok, go, fais tout, suis tes recos »).
Lakekeeper, OpenFGA et le pont OPA sont **retirés** dans le lot Polaris, une fois le POC k3d avec graal-api vert ;
jusque-là ils restent dans le code, désarmés (`enabled: false` partout). Si le POC est rouge sur un point bloquant,
le repli est l'option B (relais devant Lakekeeper) ·
**Portée** : `deploy/graal` (composant `polaris` à la place de `lakekeeper`, `openfga` et `opa` ; bloc `trino`),
`deploy/postgres` (une base au lieu de deux), `backend/app` (`system.iceberg` : client, projection, réconciliation) ·
**Amende** : [ADR 0084](0084-catalogue-iceberg-rest-lakekeeper.md). Si cette fiche est acceptée, elle remplace son
choix de produit (§1, §3 et la partie Trino de §5). Le reste de 0084 tient : le but, les invariants, l'émetteur
graal-api (§2), le modèle de namespaces (§4, option B′ de l'ADR 0032), la bascule réversible derrière `graal.iceberg.catalog`.

## Contexte

La revue de sécurité du lot 1 (ADR 0084, « Critère ROUGE », 2026-10-20 et 2026-10-21) a établi ceci sur
Lakekeeper v0.14.1 :
- Un utilisateur du locataire A crée dans `t_A` une table dont la `location` est sous `t_B/`. Lakekeeper répond 200.
- Il peut aussi enregistrer (`register`) un metadata.json rangé sous `t_B/`, puis **lire un objet de B** avec les
  identifiants vendus pour sa propre table.
- Lakekeeper ne borne l'emplacement qu'à l'**entrepôt**. Le code de v0.14.1 le confirme :
  - `require_allowed_location` (`service/storage/mod.rs` l.1341) est appelé à six endroits : création (`server/tabular.rs` l.308), register (`server/tables.rs` l.388 et 426), commit (l.1759), namespace (`server/namespace.rs` l.1166) et vue (`server/views/commit.rs` l.244) ;
  - aucun de ces appels ne compare l'emplacement à celui du namespace.
- Depuis la v0.14, la disposition par défaut est **plate** (`docs/docs/storage-layout.md`). La borne au namespace
  est étrangère au modèle de l'amont, et aucun correctif n'est visible sur `main` au 2026-10-23.

L'étape 4 de la bascule (runs et Trino sur le catalogue REST) est bloquée depuis le 2026-10-20.

## Options étudiées

Deux études ont été menées en parallèle le 2026-10-23 :
- une étude de marché, par lecture du code de douze candidats à leur dernier tag ;
- un chiffrage des options maison, par lecture du code de graal.

Les **mesures** ci-dessous viennent ensuite d'une même sonde rejouable :
- banc : `dev/k3d/catalogue-alternatives/sonde.sh` ;
- stockage : le RGW 20.2.4 avec STS de la sonde Lakekeeper (`dev/k3d/lakekeeper/rgw.sh`), c'est-à-dire la version du RGW de `data` ;
- attaque : celle de `dev/k3d/lakekeeper/sonde/securite.py`.

### Le critère rouge, mesuré (2026-10-23)

| # | A, dans `t_a`, tente… | Lakekeeper v0.14.1 (2026-10-21) | **Polaris 1.8.0** (défauts) | Gravitino 1.3.0 (serveur REST) |
|---|---|---|---|---|
| 1 | création, `location` sous `t_b/` | 200 | **403** « not in the list of allowed locations: [.../t_a] » | 200 ; A **lit** l'objet de B avec les identifiants vendus |
| 2 | `register` d'un metadata.json forgé sous `t_b/` | 200 ; A **lit** l'objet de B | **403** | 500 (backend mémoire de la sonde : fichier introuvable, non concluant) |
| 3 | commit `set-location` vers `t_b/` | refusé (`SetLocationNotAllowed`, `commit_tables.rs` l.136-149 : lecture du code, non mesuré) | **403** | 200 |
| 4 | sous-namespace de `t_a` à `location` sous `t_b/` | 200 | **400** « custom location, which is not enabled » | 200 |
| 5 | table à la location EXACTE d'une table de B | refusé (`LocationAlreadyTaken`) | **403** | 200 |
| 6 | Trino 483 : `CREATE TABLE`, puis CTAS `WITH (location sous t_b/)` | non mesuré | **refusés** (`ForbiddenException: Invalid locations`), y compris pour le principal de Trino, qui a `CATALOG_MANAGE_CONTENT` sur tout le catalogue | — |
| 7 | remontée `t_a/../t_b/x` (aussi `%2e%2e`, `./..`) | non mesuré | **acceptée** (comparaison de chaînes), **sans effet** : le RGW traite la clé littéralement. GET → `NoSuchKey`, PUT → nouvel objet à la clé littérale ; l'objet de B reste intact | — |

Polaris borne par **défaut** (`FeatureConfiguration` de 1.8.0) :

| Option | Défaut | Effet |
|---|---|---|
| `ALLOW_UNSTRUCTURED_TABLE_LOCATION` | `false` | confine une table ou une vue au namespace parent |
| `ALLOW_TABLE_LOCATION_OVERLAP` | `false` | interdit le recouvrement entre tables |
| `ALLOW_NAMESPACE_LOCATION_OVERLAP` | `false` | interdit le recouvrement entre namespaces |
| `ALLOW_EXTERNAL_METADATA_FILE_LOCATION` | `false` | interdit un metadata.json hors du répertoire de la table, au register comme ailleurs |
| `ALLOW_NAMESPACE_CUSTOM_LOCATION` | `false` | interdit un emplacement de namespace choisi par le client |

Son modèle de menace (`SECURITY-THREAT-MODEL.md`) classe tout contournement de ces bornes comme une
vulnérabilité. Trois avis de 2026 portent sur cette surface (CVE-2026-42812, CVE-2026-64640 et
CVE-2026-97395) : tous sont corrigés **avant** la 1.8.0.

### Le reste du besoin, mesuré sur Polaris 1.8.0

| # | Besoin (ADR 0084) | Résultat |
|---|---|---|
| 1 | Identifiants vendus par STS `AssumeRole` sur RGW 20.2.4, bornés à la table | **Oui**. Clé de session vendue ; lecture d'un objet de B refusée (`AccessDenied`) ; écriture hors de la table refusée. Il faut **`kmsUnavailable: true`** dans le profil : sans ce réglage, Polaris place `kms:DescribeKey` dans certaines politiques de session, que le STS du RGW rejette (400, mesuré au `set-location`) |
| 2 | Écriture réelle | **Oui**. PyIceberg 0.10 sous le principal de A : append puis relecture ; **envoi multipart de 100 Mo** accepté. C'était le risque n° 1 de l'ADR 0084, levé ici sans `AbortMultipartUpload` dans la politique |
| 3 | Émetteur unique graal-api, un locataire créé à chaud | **Oui**, sans redémarrage, en authentification EXTERNE seule (`POLARIS_AUTHENTICATION_TYPE=external`, jeton interne refusé : 501) ; graal-api administre sous `root` avec SON jeton (sonde `polaris-prod`) ; `QUARKUS_OIDC_*` vers l'émetteur. Le sujet `<locataire>~<id>` est accepté comme nom de principal. Un locataire créé après le démarrage travaille aussitôt |
| 4 | Pas de droit sans projection | **Oui** : principal inconnu → 401 ; jeton qui réclame un rôle non accordé → 401 ; jeton sans rôle → 403. Le principal **doit exister** dans Polaris : graal-api le crée dans sa projection, comme il crée aujourd'hui les tuples OpenFGA |
| 5 | Trino 483 en `type=rest`, OAuth2, identifiants vendus, sans clé statique | **Oui** : `SHOW SCHEMAS`, `CREATE`, `INSERT`, `SELECT`, CTAS, `$snapshots`, `DROP`. Le `DROP` purge, ce que Polaris refuse par défaut : il faut `polaris.config.drop-with-purge.enabled=true` sur le catalogue |
| 6 | Empreinte au repos | Polaris environ **660 Mo**, sans autre composant. Lakekeeper demandait trois composants : Lakekeeper, OpenFGA et OPA |
| 7 | Isolation logique | A sur le namespace de B → 403 `LIST_TABLES` |

### Les options

| Option | Critère rouge | Coût | Ce qui reste |
|---|---|---|---|
| **A. Polaris 1.8.0** (proposée) | **Fermé par l'amont, pour tous les clients** (runs, Trino, BI externe), sur les cinq chemins | **8 à 12 j** (estimation), voir « Conséquences » | pas de pont OPA pour Trino ; JVM ; un réglage `kmsUnavailable` et un réglage `drop-with-purge` |
| B. Lakekeeper + relais validant dans graal-api (M1) | Fermé pour les clients de `graal-run` seulement. Trino et la plateforme restent en direct | 5 à 7 j | le défaut reste chez l'amont ; un amont pré-1.0 (5 changements cassants en 0.14.0) ; un éditeur unique ; ≈ 6 routes de plus hors contrat |
| C. Lakekeeper + correctif Rust local (M2) | Fermé pour tous | 7 à 9 j, puis 0,5 à 1 j **par version** | un fork Rust nightly à maintenir (Rust est hors des compétences de l'équipe), une image construite au lieu d'une copie signée, à contre-courant de la disposition plate de l'amont |
| D. Façade graal étendue en catalogue complet (M3) | Fermé | 30 à 40 j, puis 2 à 4 j par mois | graal devient éditeur de catalogue (déjà écarté par 0084) |
| E. Gravitino 1.3 | **Non borné du tout**, pire que Lakekeeper (mesures 1, 3, 4 et 5) | — | gouvernance riche (tags, lignage, politiques), mais un seul metalake par serveur REST, et contrôle d'accès du serveur REST en mode auxiliaire seulement |

Les candidats éliminés par lecture du code au dernier tag :

| Candidat | Raison de l'élimination |
|---|---|
| Nessie 0.109 | non borné ; fusion annoncée dans Polaris |
| Unity Catalog OSS 0.7 | pas d'endpoint S3 ni STS configurable, donc pas de Ceph ; ni register ni transactions |
| Hive Metastore 4.2.1 REST | non borné ; ne vend aucun identifiant |
| DataHub 1.8 | non borné ; catalogue en bêta, « AWS S3 only » |
| Amoro 0.8.1 | API sans authentification |
| OpenHouse | n'expose pas l'API REST Iceberg |
| Altinity ice, Pangolin, Rustberg | expérimentaux, ou un seul contributeur |
| Offres gérées (Glue, S3 Tables, Open Catalog, R2, BigLake) | non auto-hébergeables |

## Décision proposée

1. **Polaris 1.8.0** (version épinglée **≥ 1.8.0**) remplace Lakekeeper, OpenFGA et le pont OPA de 0084 §1.
   - Image : copie Harbor signée de `apache/polaris`, par digest (miroir comme les miroirs d'images de la CI).
   - Persistance : PostgreSQL (`relational-jdbc`, schéma `public` de la base `polaris`, dont le rôle est propriétaire : aucun geste de DBA). Le realm est amorcé par l'outil d'administration de Polaris, en initContainer idempotent (mesuré : la seconde passe dit « already bootstrapped; skipping »). Cela remplace les bases `lakekeeper` et `openfga`.
2. **Un catalogue `graal` de type `INTERNAL` par environnement**, avec ce profil :
   - `default-base-location` à la racine du bucket : les namespaces retombent sur `t_<locataire>/` ;
   - `allowedLocations` limité au bucket ;
   - S3 avec STS du RGW, `kmsUnavailable: true`, `pathStyleAccess` ;
   - `endpoint` pour les clients et `endpointInternal` pour Polaris s'ils diffèrent ;
   - `polaris.config.drop-with-purge.enabled=true`.

   Interdits, et contrôlés par la réconciliation de graal-api :
   - aucune surcharge `polaris.config.allow.unstructured.table.location` ;
   - aucun droit `CATALOG_MANAGE_METADATA` donné à un locataire.
3. **Identité** : on garde 0084 §2. graal-api est l'émetteur unique (`IcebergOidcIssuer`). Polaris tourne en authentification externe SEULE ; graal-api l'administre sous `root` (le principal que l'amorce crée, son secret interne est tiré puis jeté) ;
   le principal est le sujet `<locataire>~<id>`, et les rôles sont portés par le jeton (`PRINCIPAL_ROLE:<rôle>`),
   chacun vérifié contre les grants de Polaris.
4. **Autorisation** : le RBAC de graal est **projeté** dans le RBAC de Polaris. La projection remplace celle vers OpenFGA :

   | Objet graal | Objet Polaris |
   |---|---|
   | un locataire | un rôle de principal plus un rôle de catalogue sur `t_<locataire>` |
   | un projet (B′) | un rôle de catalogue sur `t_<locataire>.p_<id>` |
   | une permission | des privilèges `NAMESPACE_*` et `TABLE_*` |

   Les principaux sont créés À L'USAGE (émission d'un jeton de run) ; la réconciliation périodique retire les rôles d'un droit perdu.
5. **Trino** : principal de plateforme `trino`, avec `CATALOG_MANAGE_CONTENT`. La borne des emplacements vaut aussi pour lui
   (mesure 6). Pour l'autorisation **par utilisateur** dans Trino, Polaris n'a pas de pont :
   - **jusqu'à l'étape 5**, le contrôle `EXPLAIN` de graal-api reste en place (`JdbcDataWarehouseSqlAdapter#checkPlan`) ;
   - **ensuite**, graal-api sert lui-même le protocole OPA de Trino (`opa.policy.uri`) à partir de son RBAC. C'est une petite pièce maison (estimée à 3 ou 4 j) qui remplace le Rego de l'amont de Lakekeeper.
6. **Défense en double** : la politique du bucket posée par graal-api (`TenantS3Isolation#bucketPolicy`) refuse
   `PutObject` sur les clés contenant `/../` ou `/./`. Le test 7 montre que ces clés n'ont pas d'effet ; on les rend
   simplement inutilisables. Le défaut de normalisation est signalé à Polaris en privé.
7. **Bascule** : les six étapes de 0084 §5, inchangées dans leur forme, avec Polaris à la place de Lakekeeper.
   - Les étapes 1 à 3 (catalogue d'ombre en `jdbc`) se rejouent sur Polaris.
   - L'étape 4 n'est plus bloquée par le critère rouge. Il lui faut la preuve du POC (ci-dessous).

## Conséquences

- **Le code du lot 1 qui se garde** :
  - l'émetteur (`IcebergOidcIssuer`, 348 lignes) ;
  - le drapeau `graal.iceberg.catalog` ;
  - le modèle de namespaces ;
  - la réconciliation par passes (`LakekeeperReconciler`, 118 lignes, à renommer) ;
  - la sonde (`dev/k3d/lakekeeper/rgw.sh`).
- **Ce qui se réécrit** :
  - `LakekeeperClient` (446 lignes) et la partie projection de `LakekeeperCatalog` (1 033 lignes) : l'API de gestion de Polaris remplace celle d'OpenFGA ;
  - le chart : `polaris.yaml` remplace `lakekeeper.yaml` et `opa.yaml` ;
  - le bloc Trino : `/api/catalog`, `oauth2.server-uri` et `scope` changent ;
  - la sonde de sécurité : elle est déjà écrite pour Polaris (`polaris.py`).
- **Estimation : 8 à 12 j.** Elle se répartit ainsi :

  | Lot | Durée |
  |---|---|
  | client et projection | 4 à 5 j |
  | chart et migration | 1,5 j |
  | Trino | 0,5 j |
  | POC k3d avec graal-api | 1,5 j |
  | revue de sécurité | 1 j |
  | pont OPA de Trino servi par graal-api (étape 5 seulement) | 3 à 4 j |

  Ce n'est pas mesuré : c'est un chiffrage à partir de la taille du code du lot 1.
- **Gestes hors dépôt** : ceux de 0084 §6 sont repris tels quels.
  - G2 devient « les runs joignent Polaris (8181) ».
  - Le quota (G5) baisse : un composant au lieu de trois.
  - Infisical : `POLARIS_S3_ACCESS_KEY_ID` et `POLARIS_S3_SECRET_ACCESS_KEY` (le compte RGW de l'AssumeRole) et `POLARIS_TRINO_CLIENT_SECRET` remplacent les six clés `LAKEKEEPER_*` et `OPENFGA_PRESHARED_KEY` ; aucun secret de Polaris (amorce jetable, authentification externe).
- **Ce qu'on perd** :
  - le pont OPA de l'amont, qui comprenait le filtre de colonnes de Lakekeeper (à refaire, point 5) ;
  - les CloudEvents de Lakekeeper (graal réconcilie de toute façon par passes) ;
  - le remote signing (Polaris ne l'implémente pas ; 0084 §4.5 le laissait désactivé).
- **Rythme de l'amont** : environ une version par mois, chacune avec une section « Breaking changes ». C'est le même ordre que
  Lakekeeper, sous la gouvernance de l'ASF au lieu d'un éditeur unique.

## Preuves exigées avant l'étape 4

| # | Preuve | Statut |
|---|---|---|
| 1 | `dev/k3d/catalogue-alternatives/sonde.sh polaris`, `polaris-oidc` et `polaris-trino` verts | **fait** (2026-10-23, rapports dans `dev/data/catalogue-alternatives/`, gitignoré) |
| 2 | Le POC k3d **avec graal-api** : projection, jeton de run comme `credential` PyIceberg, un run de plus de 960 s, Trino par graal-api, register des tables de la pile A | **fait** (2026-10-24, `dev/k3d/polaris/`, **15/15**, run `complete` en 984 s, critère rouge refusé dans le run ; handoff `catalogue-polaris.md` §3 B). Spark n'est pas couvert par ce POC |
| 3 | `cd backend && ./mvnw -T1C verify` vert, avec la projection et le client couverts | **fait** (2026-10-23, 2196 + 354 + 92 tests) |
| 4 | Le risque n° 1 rejoué sur le vrai RGW de `data` (geste G4 de 0084) avec la politique de session de Polaris | action de Vincent |
| 5 | Un run réel sur dev en mode `rest`, `complete` | à faire |

## Ce qui ferait changer d'avis

- **Un défaut de Polaris au POC k3d** sur la projection ou sur les runs : option B (relais devant Lakekeeper), la moins chère.
- **Une option amont chez Lakekeeper** qui borne au namespace, avant la fin du POC : rester sur Lakekeeper.
  On garderait alors le pont OPA, et seul le travail de la sonde serait perdu.
- **Un besoin de gouvernance du catalogue lui-même** (tags, lignage, politiques côté catalogue) : Gravitino **au-dessus**
  de Polaris, en catalogue fédéré. Il ne remplace pas Polaris, puisqu'il ne borne rien.

## Précision du 2026-11-11 — écart au §1 : l'image du serveur est DÉRIVÉE, plus copiée telle quelle

**Décision de Vincent (2026-11-11)** : image dérivée qui ne fait que mettre à jour `ca-certificates` ; écart
assumé au point 1 de la décision (« copie Harbor signée de `apache/polaris`, par digest »).

- **Motif** : `apache/polaris:1.8.0` (base Red Hat UBI 9, `ubi9/openjdk-21-runtime` 1.24) porte
  `ca-certificates` 2025.2.80, vulnérable à **CVE-2026-114406** (CRITICAL : intermédiaires eMudhra
  compromis, même affaire que CVE-2026-114820, openjdk.org/emudhra). Red Hat publie le correctif
  (2026.2.92) dans les dépôts UBI que l'image déclare ; Apache Polaris n'a publié aucune version
  après 1.8.0. L'exception de `.trivyignore.yaml` couvrait le serveur, armé en dev et en prod, depuis
  le 2026-10-25.
- **Ce qui change** : `runtime-images/polaris/Dockerfile`, `FROM` la copie `graal/polaris:1.8.0` au
  MÊME digest (les miroirs d'images de la CI reste la source, son `VALUES` pointe désormais le
  Dockerfile, comme pour `trino`) ; passage root ; `ca-certificates-2026.2.92_v9.0.319-90.3.el9_8`
  seul ; retrait des ancres eMudhra/emSign restantes par liste de blocage Red Hat + `update-ca-trust`
  (le paquet corrigé en garde cinq, dont « emSign Root CA - G1 » dans le bundle TLS et le cacerts du
  JRE) ; garde de build ; retour à `10000:10001`. Construit, scanné, signé et publié par la chaîne des
  images de runtime (`graal-runtime/polaris:<SHA>`). Identité, commande, configuration et
  comportement inchangés. Détail et mesures : `runtime-images/README.md`, section « polaris ».
- **Mesuré le 2026-11-11** (hors cluster) : build Docker et Kaniko verts ; Trivy 0.75.0 sans
  exception, 0 CRITICAL (l'amont : 1, CVE-2026-114406) ; eMudhra = 0 dans le magasin système, les
  bundles PEM et le cacerts du JRE ; démarrage forme du chart (PostgreSQL, amorce deux fois,
  authentification externe, rootfs en lecture seule) : santé 200, API 401 sans jeton.
- **Ce qui ne change pas** : l'outil d'administration (`polaris-admin-tool`, initContainer d'amorce)
  reste une copie directe ; l'exception CVE-2026-114406 est restreinte à son paquet exact (purl),
  échéance 2026-12-07.
- **Condition de retour à l'image amont** : une version de Polaris **> 1.8.0** dont la base porte
  `ca-certificates` ≥ 2026.2.92 (et aucune ancre eMudhra — à mesurer, la garde du Dockerfile le dit) :
  monter `polaris.env` et `polaris-admin-tool.env`, supprimer `runtime-images/polaris` et son Trigger,
  remettre `VALUES=deploy/graal/values.yaml:polaris.image`, repointer `polaris.image` sur la copie.
- **Pas encore fait** : le premier build en CI, puis le repointage de `polaris.image` dans
  `deploy/graal/values.yaml` (orchestrateur) et la sync de prod (Vincent).
- **Complément du 2026-11-12** ([ADR 0116](0116-images-derivees-pour-la-confiance-tls.md), décision de Vincent
  « continue ») : l'outil d'administration passe lui aussi en image dérivée, même Dockerfile
  (`runtime-images/polaris-admin-tool`, base la copie `graal/polaris-admin-tool:1.8.0` au même digest ;
  `polaris-admin-tool.env` pointe ce Dockerfile). Mesuré hors cluster le 2026-11-12 : Trivy 0.75.0 sans
  exception 0 CRITICAL, eMudhra = 0 partout, amorce deux fois contre PostgreSQL 17 en rootfs lecture seule.
  L'exception CVE-2026-114406 reste pour les deux COPIES (scannées par le pipeline de copie) ; repointer
  `polaris.adminToolImage` après le premier build vert en CI (orchestrateur).

## Sources (consultées le 2026-10-23)

- Code aux tags `apache-polaris-1.8.0`, `v1.3.1` (Gravitino), `v0.14.1` (Lakekeeper), `nessie-0.109.0`, `v0.7.0`
  (Unity Catalog), `rel/release-4.2.1` (Hive), `v1.8.0` (DataHub), `v0.8.1-incubating` (Amoro). En particulier :
  - Polaris : `polaris-core/.../config/FeatureConfiguration.java`, `PolarisStorageConfigurationInfo.forEntityPath`, `SECURITY-THREAT-MODEL.md` ;
  - Lakekeeper : `crates/lakekeeper/src/server/tabular.rs` l.295-310, `tables.rs` l.388-426 et l.1759.
- Polaris :
  - [téléchargements](https://polaris.apache.org/downloads/) ;
  - [passage en projet de premier niveau de l'ASF](https://polaris.apache.org/blog/2026/02/19/apache-polaris-graduates-to-top-level-project/) ;
  - [fournisseurs d'identité externes](https://polaris.apache.org/in-dev/unreleased/managing-security/external-idp/) ;
  - avis : [CVE-2026-64640](https://seclists.org/oss-sec/2026/q3/461), [CVE-2026-42812](https://feedly.com/cve/CVE-2026-42812), [CVE-2026-97395](https://mend.io/vulnerability-database/CVE-2026-97395/).
- Gravitino : [notes de version 1.3.0](https://gravitino.apache.org/blog/gravitino-1-3-0-release-notes).
- Trino 483 : [métastores](https://trino.io/docs/483/object-storage/metastores.html).
- Images mesurées :

  | Image | Digest |
  |---|---|
  | `apache/polaris` | `sha256:347615e7…` (1.8.0) |
  | `apache/gravitino-iceberg-rest` | `sha256:80136ae7…` (1.3.0) |
  | `quay.io/ceph/ceph:v20.2.4` | `sha256:6bb1c8a4…` |
