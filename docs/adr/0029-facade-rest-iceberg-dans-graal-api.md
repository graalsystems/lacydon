# ADR 0029 — La façade REST Iceberg de graal-api : `/iceberg/<locataire>/v1/**`, hors contrat, signature S3 déportée

**Date** : 2026-10-02 · **Statut** : acceptée · **Portée** : `backend/app` (`graal.systems.system.iceberg`,
`GraalSecurityConfig` pour le jeton de run),
gabarit `pull-secrets-and-files`, `deploy/graal` (bloc `trino`), `dev/` · **Met en œuvre** : [ADR 0021](0021-decisions-de-conception-du-27-09.md) D-O1
(amendement A-3 de l'[ADR 0020](0020-iceberg-catalogue-jdbc.md) §2)

## Contexte

L'ADR 0020 met le catalogue Iceberg dans PostgreSQL (catalogue JDBC, base `iceberg` du cluster de
graal), lu par le Trino du chart. La D-O1 de l'ADR 0021 tranche l'accès des runs (PyIceberg, Spark) :
**une façade REST dans graal-api**, pour qu'aucun run ne joigne jamais `graal:5432`. Un run exécute du
code d'utilisateur (règle 9 de `backend/CLAUDE.md`) : lui donner l'adresse et le rôle PostgreSQL du
catalogue, ou les clés S3 de l'entrepôt, lui donnerait les tables de **tous** les locataires.

Restait à fixer : où vivent les routes, qui s'authentifie avec quoi, ce que la façade sert, et comment
un run lit et écrit des fichiers S3 sans clé.

## Décision

1. **Routes `/iceberg/<locataire>/v1/**`, hors du contrat `/api/v1`** (`merged.yaml` inchangé), comme
   `/mlflow/**` et `/push`. Le préfixe suit la spécification Iceberg REST (le client ajoute `/v1/...` à
   l'`uri` qu'on lui donne) ; le locataire est dans le **chemin**, copié en `X-Tenant` par
   `IcebergTenantHeaderFilter` avant la chaîne de sécurité (même patron que `MlflowTenantHeaderFilter`) :
   un client Iceberg ne sait pas poser d'en-tête arbitraire.
2. **Interne seulement.** Aucun VirtualServer ne route `/iceberg` : la façade se joint par le Service
   `graal-api` depuis `graal-run` (`GRAAL_API_INTERNAL_URL`). L'ouvrir à l'extérieur demande une
   nouvelle décision.
3. **Un jeton DE RUN, pas le jeton Keycloak de l'identité.** L'init-container `pull-secrets-and-files`,
   avec le jeton `client_credentials` de l'identité du job (ADR 0025), appelle
   `POST /iceberg/<locataire>/run-token` `{"job_id", "run_id"}` et écrit la réponse dans
   `/workspace/secrets/iceberg.json` (`umask 077`) : `{"uri", "namespace", "token"}`. Le run passe
   `uri` et `token` à `RestCatalog` (Spark : `token` du catalogue `rest`). Le jeton de run :
   - `grt1.<charge>.<HMAC-SHA256>` ; la charge nomme le locataire, le job, le run et l'identité. Clé :
     **dédiée**, `ICEBERG_RUN_TOKEN_KEY` d'Infisical (`graal.iceberg.run-token-key`), montée dans graal-api
     SEUL, au moins 32 octets (plus courte : graal-api refuse de démarrer ; absente : aucun jeton, les
     runs n'ont pas de catalogue). La dérivation depuis la clé S3 de l'entrepôt n'est qu'un repli de la
     boucle locale, permis explicitement (`run-token-key-derivation-allowed`, faux par défaut) ;
   - **valable tant que le run est ACTIF** : chaque usage relit l'état du run (cache de 20 s) contre une
     **liste d'acceptation** (`unknown` — statut de création —, `created`, `pending`, `scheduled`,
     `queued`, `starting`, `started`, `running`) ; tout autre statut, terminal ou inconnu, révoque.
     `unknown` — que le watcher rend aussi quand le Job est absent ou l'API en erreur — n'est accepté que
     **15 min** après la création du run. Jamais au-delà du **timeout du job** (+ 10 min) depuis
     l'émission. Plafond `graal.iceberg.run-token-max-lifetime` : **24 h** ;
   - émis seulement à l'**identité du job** du run (jeton CLIENT Keycloak dont `azp` = `job.identity_id`,
     droit `/catalog/read`), jamais à un utilisateur, jamais en échange d'un autre jeton de run ;
   - accepté **seulement sous `/iceberg/`** (convertisseur ET résolveur de `GraalSecurityConfig`) ;
     ailleurs la requête est anonyme (401). Le chemin BRUT doit être `/iceberg/<locataire>/v1/...`, sans
     segment `.`/`..`, barre double, `;`, ni encodage de `.`, `/`, `\`, `%` ou NUL. L'appel est fait sous l'identité du job, avec SES
     affectations : le jeton ne donne aucun droit que l'identité n'a pas.

   **Pourquoi pas le secret de l'identité dans le run** (`credential` + `oauth2-server-uri`, que
   PyIceberg sait renouveler) : l'ADR 0025 interdit au conteneur utilisateur le Secret du run. Le
   secret survivrait au run et donnerait l'identité partout, sur toute l'API, jusqu'à sa rotation. Le
   jeton de run, lui, meurt avec le run et ne sert que la façade. **Pourquoi pas le jeton Keycloak** :
   il expire en 5 minutes (durée du realm) ; un run Spark ou dbt plus long perdait le catalogue en
   cours de route (constaté sur la première version de cette fiche).

   Le RBAC est celui du catalogue : `/catalog/read` pour lire, `/catalog/edit` pour écrire, sur le
   **locataire** (rôles `Catalog Reader` / `Catalog Contributor` / `Catalog Owner`, `0049`/`0048`/`0047`).
   Le **Tenant Member n'a plus `/catalog/read`** (changeset `updates-0.9-tenant-member-without-catalog-read`,
   2026-10-02) : lire le catalogue demande un rôle Catalog Reader explicite.
4. **Un locataire, un namespace : `t_<locataire>`** — le même schéma que Trino
   (`TenantSchemas`, partagé avec l'adaptateur SQL). Tout autre namespace est refusé (403), y compris
   un sous-namespace. Sous-ensemble servi (ce dont PyIceberg et Spark ont besoin pour lire, créer,
   ajouter, relire) : `config`, namespaces (liste, création du sien, lecture, existence), tables
   (liste, création, lecture, existence, commit, suppression), `metrics`. Le reste n'a pas de route.
5. **Aucune clé S3 ne part vers un run : signature déportée.** `config`/`loadTable` rendent
   `s3.signer=S3V4RestSigner`, `s3.signer.uri=<api>/iceberg/<locataire>` et
   `s3.remote-signing-enabled=true`, jamais de clé. Le client envoie chaque requête S3 à
   `POST /iceberg/<locataire>/v1/aws/s3/sign` ; graal-api la signe en SigV4 (`UNSIGNED-PAYLOAD`) avec
   les clés de l'entrepôt **après** avoir vérifié qu'elle vise le bucket de l'entrepôt sous
   `t_<locataire>/` (style chemin ou hôte virtuel, sans `..`), et, au niveau du bucket, seulement une
   **liste** bornée à ce préfixe. Le multi-delete (`POST ?delete`) est refusé : son corps nommerait des
   clés que la signature ne voit pas. Listes blanches (revue sécurité du 2026-10-02) : méthodes `GET`,
   `HEAD`, `PUT`, `DELETE`, et `POST` seulement pour `?uploads` / `?uploadId=` ; paramètres d'objet
   `versionId`, `partNumber`, `uploadId`, `uploads`, paramètres de liste `list-type`, `prefix`,
   `delimiter`, `max-keys`, `continuation-token`, `start-after`, `encoding-type`, `marker` — tout autre,
   dont les sous-ressources `acl`, `policy`, `tagging`, `retention`, `legal-hold`, est refusé (403), un
   paramètre en double aussi (400). En-têtes refusés (403) : `x-amz-copy-source*` (copie de la clé d'un
   autre locataire), `x-amz-acl`, `x-amz-grant-*` (objet public), `x-amz-website-*`, `x-amz-tagging`,
   `x-amz-object-lock-*`, `x-amz-bypass-governance-retention`. Seuls `host`, `range`, `content-type`,
   `content-md5`, `x-amz-checksum-*`, `x-amz-sdk-checksum-algorithm` et les deux en-têtes que graal-api
   pose entrent dans une signature.

   **Mais le run envoie lui-même la requête finale, et peut y AJOUTER des en-têtes non signés.**
   Mesuré le 2026-10-02 sur un vrai Ceph RGW 19.2.0 (Squid, `quay.io/ceph/demo:latest-squid`) : RGW
   ne vérifie pas que les `x-amz-*` présents sont signés. Signée avec la clé de l'entrepôt entier, une
   requête `PUT …/t_a/x` + `x-amz-copy-source: graal-iceberg/t_b/secret` (non signé) rendait
   `200 CopyObjectResult` avec les données de B ; `UploadPartCopy`, `x-amz-acl: public-read`,
   `x-amz-grant-read` et `?acl` passaient aussi. D'où l'**isolation S3 par locataire**, deux couches,
   parce qu'aucune ne suffit seule (mesuré) :
   - **identifiants STS par locataire** (`TenantS3Isolation`) : chaque signature est faite avec des
     identifiants d'`AssumeRole` sur le rôle `graal.iceberg.sts-role-arn`, dont la **politique de
     session** borne tout à `t_<locataire>/` (plus `s3:PutObject` sur l'ARN du bucket : RGW évalue
     `CreateMultipartUpload` sur le bucket). Copie depuis un autre préfixe (PUT et UploadPartCopy),
     lecture, écriture, suppression, liste hors préfixe : 403. Cache jusqu'à 5 min avant expiration
     (1 h), `x-amz-security-token` signé ;
   - **politique du bucket** (posée par graal-api, revérifiée toutes les heures) : `Deny` sur
     `s3:x-amz-copy-source`, les ACL prédéfinies non privées, chaque `s3:x-amz-grant-*` (une déclaration
     par clé), `PutObjectAcl`. Sous STS seul, une ACL publique sur son propre préfixe passait encore.
     Formes vérifiées : `StringLike "*"` ; `Null: false` et `StringNotEquals "private"` refusent AUSSI
     les PUT normales sur RGW.
   Preuve avec le code de production : `TenantS3IsolationRgwTest` (sauté sans RGW de test), 7 attaques
   à 403, PUT/GET/UploadPart normaux à 200. **Échec fermé** : rôle absent ⇒ `/aws/s3/sign` répond 501
   (`iceberg.tenant-isolation`), STS ou politique en panne ⇒ 503 ; jamais la clé de l'entrepôt entier,
   sauf `graal.iceberg.tenant-isolation-required=false`, réservé à la boucle locale (SeaweedFS n'a pas
   de STS) et écrit au démarrage. Prérequis RGW : `rgw_s3_auth_use_sts=true`, `rgw_sts_key`, le rôle
   (`docs/handoff/sql-trino-iceberg.md`).
6. **Gardes au commit.** L'emplacement du namespace, un emplacement de table, un `write.*.path`, les
   fichiers de manifeste et de données d'un `AddSnapshot` et les fichiers de statistiques
   (`SetStatistics`, `SetPartitionStatistics`) doivent rester sous `s3://<bucket>/t_<locataire>/` : sans
   quoi un locataire ferait relire à Trino (qui lit tout l'entrepôt) les fichiers d'un autre.
7. **Un entrepôt `trino` = tout le locataire (v1, décision de l'orchestrateur du 2026-10-02).** Le schéma
   `t_<locataire>` porte toutes les tables Iceberg du locataire, sans découpage par projet : qui peut
   requêter l'entrepôt lit toutes ces tables. L'écran SQL l'affiche. Le schéma par projet est une
   dette datée (`backend/CLAUDE.md`, dette 42).
8. **Interne, vraiment.** graal-api répond 404 à toute requête `/iceberg/**` passée par un ingress
   (`X-Real-IP`, `X-Forwarded-For` ou `Forwarded` présents), avant toute authentification ; le
   VirtualServer des espaces de travail (hôte joker `*.ws.<domaine>`, qui relaie tout le reste vers
   graal-api) rend 404 sur `/iceberg`. Un run joint le Service directement.

## Conséquences

- Preuve sur k3d (2026-10-02, `dev/seed/iceberg_run.py`) : un run python de `graal-run` crée
  `t_energie_demo.preuve_facade`, y ajoute trois lignes, relit la table, relit
  `temperature_quotidienne` écrite par Trino, se voit refuser le namespace d'un autre locataire ; il ne
  joint ni PostgreSQL ni aucun port 5432, et n'a aucune clé S3 dans son environnement. Trino relit
  ensuite `preuve_facade` par `POST /datawarehouses/{id}/queries`.
- Preuve du jeton de run sur k3d (2026-10-02, `dev/seed/iceberg_run.py --attente 660`) : run
  `0be2a1e3…` `complete` en 682 s ; le MÊME client PyIceberg, avec le jeton lu au démarrage, écrit encore
  après 660 s d'attente (9 → 12 lignes), là où le jeton Keycloak de 5 min tombait. Le run court
  (`b7aca77b…`, 26 s) reste vert. Les refus (run terminé, autre locataire, autre identité, jeton hors
  `/iceberg/`, jeton falsifié) sont couverts par `RunTokensTest` et `RunTokenChainTest`, pas en live.
- graal-api porte désormais les clés S3 de l'entrepôt (`GRAAL_ICEBERG_S3_*`, les mêmes que Trino) et le
  rôle PostgreSQL `trino` du catalogue (`GRAAL_ICEBERG_JDBC_*`, Secret de l'opérateur Zalando). Sans
  `GRAAL_ICEBERG_JDBC_URL`, la façade répond 501 `feature_disabled` (`iceberg`).
- Iceberg Java 1.11.0 (la version du Trino 483) entre dans le jar : `iceberg-core`, `iceberg-aws`,
  client HTTP `url-connection` du SDK AWS.
- Le RBAC du catalogue devient porteur : les permissions `/catalog/*` du seed visaient les rôles
  Experience ; `iam-updates-0.9` les rebranche, par identifiant puis par contenu.

**Limites, assumées** :
- un jeton de run reste valable jusqu'à 20 s après la fin de son run (cache de l'état), et tant que le
  run garde un statut actif : un run dont le watcher ne voit pas la fin garde la façade jusqu'au
  plafond (24 h) ;
- quiconque lit `/workspace/secrets/iceberg.json` pendant le run (le code de l'utilisateur, par
  construction) agit sur le catalogue sous l'identité du job : c'est le but, borné au run et à la façade ;
- la boucle locale (SeaweedFS) signe avec la clé de l'entrepôt entier : l'isolation par locataire n'y
  est pas exercée, seulement par `TenantS3IsolationRgwTest` contre un RGW ;
- PyIceberg avec des identifiants STS est **prouvé de bout en bout** le 2026-10-02 : RGW 19.2 sur le
  réseau k3d (STS activé, rôle créé par les commandes de `docs/handoff/sql-trino-iceberg.md` §1bis),
  façade de la pile locale pointée dessus avec l'isolation EXIGÉE, run python `23700a0b…` `complete`
  en 16 s, `t_energie_demo.preuve_sts` 0 → 3 lignes, 5 objets sous `t_energie_demo/preuve_sts/`, la
  politique du bucket (8 refus) posée par graal-api
  (`dev/seed/iceberg_run.py --table preuve_sts --sans-trino`, `GRAAL_API_EXTRA_ENV` vers le RGW) ;
- l'image de runtime python publiée doit embarquer `pyiceberg` (fait dans `runtime-images/python`,
  republication à faire) ;
- Spark (`S3FileIO` avec `s3.remote-signing-enabled`) n'est **pas prouvé** : seul PyIceberg l'est.

## Ce qui ferait changer d'avis

- Un STS sur le RGW (jetons S3 temporaires bornés à `t_<locataire>/`) : la signature déportée
  deviendrait inutile, au prix d'une dépendance à la plateforme.
- Un catalogue REST tiers (Polaris, Lakekeeper) accepté sur la plateforme et qui sache déléguer
  l'authentification à Keycloak par locataire.
- Un besoin d'accès externe (poste d'analyste, outil BI hors cluster) : il faudrait router `/iceberg`,
  donc une nouvelle décision sur l'exposition et le débit.
