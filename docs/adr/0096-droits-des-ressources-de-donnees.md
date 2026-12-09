# ADR 0096 — Un seul modèle de droits pour les ressources de données instanciables : créer sur le locataire, déclarer aussi sur le projet, posséder ce qu'on crée

**Date** : 2026-10-27 · **Statut** : proposée (demande de Vincent, 2026-10-27, sur le droit `/stream/create` :
« il faut que ça ait une logique et une cohérence avec les warehouses/lakehouse que l'on peut instancier dans
l'app ») · **Précise** : [ADR 0028](0028-espaces-de-travail-servis-par-graal-api.md) §9 (portée par ressource),
[ADR 0071](0071-connexions-de-donnees-d-un-projet.md) (connexions d'un projet),
[ADR 0087](0087-catalogue-iceberg-polaris-plutot-que-lakekeeper.md) (droits du catalogue projetés sur Polaris) ·
**Livré** : branche `feat/droits-ressources-donnees` · **Preuve** : `DataResourceRightsContextTest` (vrai contexte,
locataire ordinaire), `e2e/droits-ressources.spec.ts`.

## Contexte

Un locataire instancie ou déclare cinq sortes de ressources de données : des **flux** (Kafka/Pulsar géré, ou flux
externe), des **entrepôts** (schéma du Trino de la plateforme, ou base externe), des **buckets** (géré sur une
infrastructure baremetal, ou S3 existant), les **couches du catalogue** (et, par elles, le lakehouse Iceberg servi
par Polaris), et les **connexions** d'un projet. Les espaces de travail suivent déjà une règle écrite (ADR 0028).

État mesuré dans le code le 2026-10-27 (`origin/main` @ `83fb87dba`), catalogue seedé rejoué changelog par
changelog :

| Ressource | Créer : droit et cible | Qui le porte (graine) | Lire / modifier / supprimer |
|---|---|---|---|
| Flux | `/stream/create` sur le locataire (`StreamManager`) | **Tenant Administrator seul** (`/*`) | Stream Owner (créateur) ; aucun rôle de locataire |
| Entrepôt | `/datawarehouse/create` sur le locataire | Tenant Administrator, **Tenant Privileged** (`/datawarehouse/*`) | DW Owner ; Tenant Privileged tout ; **Tenant Member lit TOUS les entrepôts** (`/datawarehouse/read` sur le locataire) |
| Bucket | **`/bucket/edit`** sur le locataire (`BucketManager`) : il n'existait pas de `/bucket/create` | Tenant Administrator seul | Bucket Owner ; aucun rôle de locataire |
| Couche du catalogue | `/catalog/create` sur le locataire (`MetaManager`) ; bases, tables, champs : `/catalog/edit` sur la couche | Tenant Administrator, Tenant Privileged (`/catalog/*`) | Catalog Owner ; Tenant Privileged tout ; Polaris projette `/catalog/read`, `/edit`, `/delete` du LOCATAIRE |
| Connexion | `/project/edit` sur le projet (`DataConnectionManager`) | Project Owner, Project Contributor, Tenant Privileged (`/project/*`) | `/project/read` |
| Espace de travail | `/workspace/create` sur le locataire, `/project/edit` s'il est rattaché | Tenant Administrator, Tenant Privileged, Tenant Developer | Workspace Owner, ou le projet rattaché |

Incohérences relevées :

1. **claire (Tenant Privileged d'energie-demo) instancie un entrepôt et une couche, mais ni un flux ni un bucket** :
   ces deux droits n'étaient portés par aucun rôle hors Tenant Administrator.
2. **Créer un bucket exigeait `/bucket/edit` sur le locataire**, c'est-à-dire le droit d'écrire dans TOUS les buckets
   du locataire. Aucun rôle ne pouvait créer sans tout ouvrir.
3. **Une exigence cachée** : flux, entrepôts et buckets scellent leurs identifiants dans un secret créé sous
   l'identité de l'APPELANT, donc avec `/secret/create` sur le locataire. Un rôle qui n'aurait que le droit de créer
   la ressource était refusé au milieu de la création.
4. **Aucun rattachement au projet** pour un flux, un entrepôt ou un bucket : déclarer une ressource externe pour son
   projet exigeait un droit sur tout le locataire. Le bucket portait seul un label `graal.systems/project` (clés du
   low-code), vérifié par `/project/edit` ; le contrat ne décrivait pas les `labels` d'un flux.
5. **La console ne gardait pas comme le backend** : « Nouveau bucket » sous `/bucket/edit` (à corriger avec le
   backend), « Nouvelle couche » sous `/catalog/edit` sur le locataire alors que le backend exige `/catalog/create`,
   et les niveaux base/table/champ sous le locataire alors que le backend vérifie la COUCHE (un Catalog Owner voyait
   le bouton grisé). Le mock MSW donnait `/datawarehouse/create` et `/stream/create` au membre ordinaire.
6. Le registre `ecritures-sans-droit.tsv` annonçait `/stream/create` et `/datawarehouse/create` « sur le projet » :
   le backend les vérifiait sur le locataire.
7. **Déclarer un flux externe sortait en 500** : `s_system.stream` exigeait `infrastructure_id`, `options`,
   `username` et `password` (NOT NULL depuis `job-updates-1.0`), et le dépôt les liait sans `fromOrEmpty` — le
   « flux externe sans mot de passe » soigné le 2026-10-19 n'avait jamais atteint la base. Mesuré par
   `DataResourceRightsContextTest` ; corrigé ici comme l'entrepôt trino (`job-updates-1.2-datawarehouse`) par
   `job-updates-2026-10-27-flux-externe` (contraintes relâchées, additif).
8. Le serveur MCP n'a **aucun outil de création** de flux, d'entrepôt, de bucket ni de couche (`create_workspace` et
   `create_connection` seulement) : rien à aligner, les refus viennent du backend.

## Décision

**Un vocabulaire, une cible, un propriétaire** pour les ressources de données instanciables
(`r` ∈ `stream`, `datawarehouse`, `bucket`, `catalog`) :

1. **Créer = `/<r>/create`.** Le bucket reçoit `/bucket/create` (`CommonActions.BUCKET_CREATE`).
2. **Instancier une ressource GÉRÉE** — flux déployé, schéma du Trino de la plateforme, bucket créé sur
   l'infrastructure, couche du catalogue (le lakehouse du locataire) — consomme le calcul ou le stockage de la
   plateforme et passe par les quotas (`streams.max`, `datawarehouses.max`, `buckets.max`) : **`/<r>/create` sur le
   LOCATAIRE, et rien d'autre**.
3. **Déclarer une ressource EXTERNE** — flux existant, base externe, bucket S3 existant — : `/<r>/create` sur le
   locataire, **ou** sur le projet que nomme le label `graal.systems/project` de la ressource. Les quotas
   s'appliquent de même (la déclaration compte).
4. **Rattacher** une ressource à un projet (poser ou changer ce label, à la création comme à la modification) exige
   `/project/edit` sur le projet visé — la règle que le bucket et les secrets appliquaient déjà, généralisée
   (`DataResourceRights`). Retirer le label n'exige rien de plus que le droit sur la ressource.
5. **Le créateur devient propriétaire** (rôle Owner sur la ressource : 0020, 0026, 0038, 0047). Lire, utiliser,
   modifier, supprimer se décident ensuite **sur la ressource, par affectation** (Owner, Contributor, Reader), ou
   par un rôle de locataire. Le rattachement ne donne PAS la lecture aux membres du projet : le propriétaire partage
   par `/<r>/grant`, comme pour un secret.
6. **Pas de `/<r>/use` pour une ressource de données.** Utiliser un entrepôt, c'est lire ses données (requête SQL
   sous `/datawarehouse/read`) ; utiliser un bucket dans un run, c'est le lire ou y écrire (`/bucket/read`,
   `/bucket/edit` sur l'identité du job, `LowCodeS3Credentials`). Un droit d'usage sans lecture n'aurait pas de sens
   ici ; `/identity/use` reste propre aux identités (agir SOUS elles sans les lire).
7. **Les secrets compagnons** (mot de passe d'un flux ou d'une base, clés d'un bucket) sont créés **par la plateforme**
   (`SystemAuthentications.runAsSystem`), comme ils étaient déjà supprimés avec leur bucket : le droit de créer la
   ressource suffit. Ils restent comptés par `secrets.max` et ne se lisent qu'avec un droit sur eux.

8. **Un flux porte une identité** (`identity_id`, colonne obligatoire) : la créer ou la changer exige toujours
   `/identity/use` sur elle (`IdentityUse`, revue du 2026-10-02), comme pour un job. Un Data Engineer ou un Project
   Owner reçoit donc aussi le rôle Identity User (`0051`) sur l'identité qu'il fera porter à ses flux ; le Tenant
   Privileged l'a déjà (`/identity/*`). Mesuré par `DataResourceRightsContextTest` : sans identité, l'insertion est
   refusée par la base.

Rôles seedés (`iam-updates-1.9-ressources-donnees`, contexte `graal`, additif) :

| Rôle | Ajouté |
|---|---|
| **Data Engineer** (nouveau, `0000-0000-0000-0052`) | `/stream/create`, `/datawarehouse/create`, `/bucket/create`, `/catalog/create` — instancier et déclarer, sans lire les ressources des autres |
| Tenant Privileged | `/stream/*`, `/bucket/*` — comme il a déjà `/datawarehouse/*` et `/catalog/*` |
| Project Owner, Project Contributor | `/stream/create`, `/datawarehouse/create`, `/bucket/create` — effectifs pour une ressource externe rattachée à LEUR projet |

**Migration sans perte** : chaque rôle (livré ou créé par un locataire) qui porte exactement `/bucket/edit` reçoit
`/bucket/create` ; une affectation de ce rôle sur le locataire garde donc la création (changeset
`update-1.9-bucket-create-depuis-bucket-edit`, idempotent). Aucune affectation n'est modifiée ni retirée.

Tableau ressource × action × rôle, **après** (✓ = accordé ; « projet » = sur une ressource externe rattachée à un
projet dont il est Owner/Contributor ; « la sienne » = celle qu'il a créée) :

| Ressource | Action | Tenant Admin | Tenant Privileged | Data Engineer | Tenant Developer | Tenant Member | Project Owner / Contributor |
|---|---|---|---|---|---|---|---|
| Flux | créer géré | ✓ | ✓ (avant : ✗) | ✓ | ✗ | ✗ | ✗ |
| Flux | déclarer externe | ✓ | ✓ (avant : ✗) | ✓ | ✗ | ✗ | projet (avant : ✗) |
| Flux | lire / modifier / supprimer | ✓ | ✓ (avant : ✗) | le sien | ✗ (sauf partage) | ✗ | le sien |
| Entrepôt | créer géré (Trino) | ✓ | ✓ | ✓ | ✗ | ✗ | ✗ |
| Entrepôt | déclarer externe | ✓ | ✓ | ✓ | ✗ | ✗ | projet (avant : ✗) |
| Entrepôt | lire (requêter) | ✓ | ✓ | la sienne | ✗ | **✓ tous** (inchangé) | la sienne |
| Bucket | créer géré | ✓ | ✓ (avant : ✗) | ✓ | ✗ | ✗ | ✗ |
| Bucket | déclarer S3 existant | ✓ | ✓ (avant : ✗) | ✓ | ✗ | ✗ | projet (avant : ✗) |
| Bucket | lire / écrire / supprimer | ✓ | ✓ (avant : ✗) | le sien | ✗ | ✗ | le sien |
| Couche du catalogue | créer | ✓ | ✓ | ✓ | ✗ | ✗ | ✗ |
| Couche | bases, tables, champs | ✓ | ✓ | la sienne | ✗ | ✗ | ✗ |
| Connexion | créer / tester | ✓ | ✓ | ✗ | ✗ | ✗ | ✓ (inchangé, `/project/edit`) |
| Espace de travail | créer | ✓ | ✓ | ✗ | ✓ | ✗ | ✗ (inchangé, ADR 0028) |

## Conséquences

- claire (Tenant Privileged) crée flux et buckets dès la migration jouée, sans geste sur son affectation.
- Un administrateur de locataire peut confier l'instanciation des ressources de données à un **Data Engineer**
  sans lui ouvrir les données des autres ni les secrets du locataire.
- Un développeur déclare la base ou le flux externe de SON projet sans droit sur le locataire.
- La console garde chaque bouton de création par le droit et la cible du backend (`Can`) ; le membre ordinaire du
  mock n'a plus aucun `/<r>/create`.
- Le contrat est **additif** : descriptions des droits sur `createStream`, `createDataWarehouse`, `createBucket`,
  `createLayer`, et `labels` du schéma `Stream` (que l'API acceptait et rendait déjà).
- **Tranché par Vincent le 2026-10-28 : le Tenant Member GARDE la lecture (et la requête) de TOUS les entrepôts** du
  locataire (`/datawarehouse/read` sur le locataire, `iam-updates-0.9`), bien que la lecture du catalogue lui ait été
  retirée le 2026-10-02 : rien ne change dans les droits. Le resserrer redeviendrait une décision (perte de droit).
- **Écarts laissés ouverts** : la console
  n'offre pas encore le rattachement d'un flux à un projet (le label se pose par l'API et par les étiquettes des
  formulaires d'entrepôt et de bucket) ; un `Can` posé sur un lien (« Nouveau … ») ne grise pas le lien
  visuellement (piège connu du pattern, `apps/console/CLAUDE.md`).

## Ce qui ferait changer d'avis

- Un besoin de rattacher la LECTURE au projet (tous les membres d'un projet lisent ses ressources, comme pour un
  espace de travail) : il faudrait alors une affectation par projet, pas un label, pour qu'un retrait de membre
  coupe la lecture.
- Un quota par projet des ressources de données : la cible « projet » de la création servirait alors aussi au
  décompte.
- Un usage d'une ressource sans lecture de ses données (un flux qu'un job publie sans pouvoir le consommer) : on
  introduirait alors `/<r>/use` sur le modèle de `/identity/use`.
