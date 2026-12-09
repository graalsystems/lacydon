# ADR 0032 — Un schéma Iceberg par projet : options pour sortir de « un entrepôt = tout le locataire »

**Date** : 2026-10-03 · **Statut** : **remplacée par [0084](0084-catalogue-iceberg-rest-lakekeeper.md) §4.6 (option B′)** le 2026-10-19 (décision de Vincent) ; la recommandation « A d'ici là » reste vraie **jusqu'à l'étape 5 du §5 de 0084** ; l'option B devient « B′ sur Lakekeeper » (un sous-namespace `t_<locataire>.p_<id court>` par projet) · **Portée** : `backend/app`
(`system.sql`, `system.iceberg`, RBAC du catalogue), gabarit `pull-secrets-and-files`, `deploy/graal`
(règles Trino), console (écran SQL) · **Amende, si retenue** : [ADR 0029](0029-facade-rest-iceberg-dans-graal-api.md) §4 et §7 ·
**Ferme, si retenue** : dette 42 de `backend/CLAUDE.md`

## Contexte

L'ADR 0029 §7 acte pour la v1 qu'**un entrepôt `trino` couvre tout le locataire** : un seul schéma
Iceberg `t_<locataire>` porte toutes les tables, quel que soit le projet qui les écrit. Conséquences
mesurées au 2026-10-03 :

- **SQL** : qui peut requêter l'entrepôt (`/datawarehouse/read`) lit toutes les tables du locataire ;
  l'écran SQL l'affiche (`data.sql.scopeTenant`).
- **Façade Iceberg** : un run lit et écrit tout `t_<locataire>` avec l'identité de son job ; le droit
  est `/catalog/read|edit` **sur le locataire** (rôle Catalog Reader/Contributor explicite depuis la
  revue du 2026-10-02 : le Tenant Member ne l'a plus).
- **Stockage** : la politique de session STS (ADR 0029 §5) borne un run à `t_<locataire>/`, pas à
  un projet.

Pour une ETI ou une collectivité, deux projets d'un même locataire (RH et finances, par exemple) ne
doivent pas se lire. C'est la dette 42. Cette fiche pose les options. Vincent tranche.

Ce qui est fixé et que les options respectent : un locataire ne lit jamais un autre locataire
(contrôle du plan, refus uniforme, ADR 0029) ; aucune clé S3 ne part vers un run (STS + politique du
bucket) ; le contrat REST n'évolue que de façon additive ; Trino n'a qu'un niveau de schéma.

## Options

### A — Statu quo : un schéma par locataire (v1 actuelle)

Rien ne change ; l'isolation entre projets passe par des locataires distincts.

- **Coût** : nul.
- **Migration** : aucune.
- **Façade Iceberg** : inchangée.
- **Limite** : un client qui veut cloisonner deux équipes doit créer deux locataires (deux realms,
  deux facturations, deux catalogues). Acceptable pour un pilote, pas pour une ETI multi-directions.

### B — Un schéma par projet, plus un schéma partagé par locataire

Chaque projet reçoit son schéma `t_<locataire>__<projet>` ; `t_<locataire>` reste le schéma
**partagé** du locataire (référentiels, données de démonstration).

- **Nom** : `t_` + identifiant du locataire + `__` + identifiant court du projet, réduit à
  `[a-z0-9_]`, 63 caractères au plus. Les identifiants de projet sont des UUID : il faut un
  identifiant court et stable (8 premiers caractères de l'UUID + contrôle de collision à la
  création), sinon le nom déborde. `TenantSchemas` devient `Schemas.of(tenant, project)`.
- **Entrepôt `trino`** : il porte une **portée** (`tenant` ou `project:<id>`). Le contrôle du plan et
  celui de l'origine des colonnes admettent l'ensemble {schéma du projet, schéma partagé en lecture
  seule}. Écrire reste interdit par le SQL (lecture seule).
- **RBAC** : `/catalog/read|edit` sur le **projet** (Catalog Reader/Contributor posés sur le projet) ;
  sur le locataire, il ne donne plus que le schéma partagé.
- **Façade Iceberg** : le namespace admis dépend du **run** : le jeton de run porte déjà le job,
  donc le projet ; le run écrit `t_<loc>__<projet>` et lit `t_<loc>`. `config` rend les deux
  namespaces ; `guardNamespace` admet ces deux-là seulement.
- **Stockage** : préfixe `t_<loc>__<projet>/` ; la politique de session STS liste le préfixe du
  projet (lecture et écriture) et celui du partagé (lecture seule : `s3:GetObject` et `ListBucket`).
  Les gardes d'emplacement au commit suivent le préfixe du projet.
- **Coût** : M à L, de l'ordre de 4 à 6 jours :
  - SQL et contrôle du plan : 1 j ;
  - façade, STS, gardes : 1,5 j ;
  - RBAC et seed : 1 j ;
  - console (choix de la portée de l'entrepôt, libellé) : 0,5 j ;
  - preuves k3d (deux projets, refus croisé SQL et run) et RGW : 1 j.
- **Migration** : les tables existantes restent dans `t_<locataire>`, qui devient le partagé.
  Déplacer une table vers un projet est un `renameTable` du catalogue JDBC (métadonnées seules),
  mais ses fichiers restent sous `t_<locataire>/`. Il faut donc soit les recopier (CTAS sous le
  nouveau schéma, puis suppression), soit admettre l'ancien préfixe en lecture pour cette table : on
  préfère la recopie, explicite et datée, par un outil d'administration et non au fil de l'eau. Aucune
  migration automatique.
- **Contrat** : additif. Il faut une option `scope` sur l'entrepôt, et `project_id` dans la réponse
  de lecture.

### C — Un schéma par locataire, ACL par table

Un seul schéma ; chaque table porte son projet propriétaire (métadonnée de graal), et un droit par
table est vérifié par le contrôle du plan, la façade et les règles Trino.

- **Coût** : L, de l'ordre de 6 à 8 jours.
  - Il faut tenir un registre table → projet, synchronisé avec le catalogue Iceberg : une table
    créée par Trino ou par la façade doit y entrer à la création, d'où des crochets aux deux
    endroits.
  - Il faut générer des règles Trino (`rules.json`) par table, rechargées à chaque création.
- **Migration** : rattacher chaque table existante à un projet (manuel).
- **Façade Iceberg** : chaque `loadTable`/`commit` consulte le registre ; la liste des tables est
  filtrée.
- **Stockage** : la politique de session STS ne peut pas suivre une ACL par table sans lister chaque
  préfixe de table ; elle devient longue et change à chaque création. C'est fragile.
- **Limite** : la frontière n'est pas un objet du moteur, et un oubli de synchronisation laisse
  fuir une table. C'est le contraire de la règle « décision pérenne et fiable ».

### D — Un catalogue Trino par locataire, schémas par projet

Catalogues dynamiques de Trino (un catalogue `iceberg_<locataire>` par locataire), avec des schémas
par projet dedans.

- **Coût** : L à XL. Il faut des catalogues dynamiques (expérimentaux dans Trino 483), une
  configuration par locataire, et des redémarrages ou un rechargement à chaque création de locataire.
- **Intérêt** : il ouvrirait aussi « l'object storage du locataire » de l'ADR 0020 §1 (un compte S3
  par locataire), aujourd'hui écarté.
- **Limite** : il dépend d'une fonction expérimentale de Trino. À ne pas retenir avant qu'elle soit
  stable.

## Recommandation (pour la décision de Vincent)

> **Tranchée le 2026-10-19 par l'[ADR 0084](0084-catalogue-iceberg-rest-lakekeeper.md) §4.6** : B devient
> **B′ sur Lakekeeper** (sous-namespace par projet, grant OpenFGA, pas de recopie de fichiers). A reste la
> règle jusqu'à l'étape 5 du plan de bascule de 0084. Le texte ci-dessous est celui du 2026-10-03.

**B**, quand un client demandera le cloisonnement entre projets d'un même locataire, et pas avant.
D'ici là, **A** reste la règle, affichée dans l'écran SQL.

B s'appuie sur des frontières que le moteur et le stockage savent appliquer seuls : schéma Trino,
namespace Iceberg, préfixe S3 sous politique de session STS. Elle réutilise tout ce qui est prouvé
le 2026-10-02 (contrôle du plan sur un ensemble de schémas, refus uniforme, STS sur un vrai RGW). C
fait reposer l'isolation sur un registre applicatif à garder synchronisé ; D sur une fonction
expérimentale.

## Ce qui ferait changer d'avis

- Un client qui exige le cloisonnement **par table** au sein d'un même projet : C, ou mieux des vues
  sécurisées par projet sur B.
- Des catalogues dynamiques stables dans Trino, plus un besoin de comptes S3 par locataire : D.
- Une limite de longueur des noms de schéma qui casserait la convention de B pour des identifiants
  réels : passer à une table de correspondance projet → schéma, tenue par graal.
