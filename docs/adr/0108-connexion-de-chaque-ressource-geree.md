# ADR 0108 — Chaque ressource de données gérée a sa connexion, et une connexion désigne la ressource gérée qu'elle joint

**Date** : 2026-11-04 · **Statut** : proposée (retour de Vincent du 2026-11-04 sur la prod, locataire `exemple`,
projet client360) · **Complète** : [ADR 0071](0071-connexions-de-donnees-d-un-projet.md) (connexions de données d'un projet),
[ADR 0100](0100-entrepots-geres-dans-le-namespace-du-client.md) (entrepôts gérés, TLS épinglé),
[ADR 0096](0096-droits-des-ressources-de-donnees.md) (droits des ressources de données) · **Ne touche pas** : la garde
anti-SSRF de graal-api (`DestinationPolicy`, `graal.connections.allowed-cidrs`), la NetworkPolicy d'egress.

## Contexte

Deux constats du 2026-11-04 sur `app.graal.systems` :

1. **(bug)** La connexion `client360-base` (postgresql, hôte `dw-4c69…adb.graal-client360.svc:5432`, base `analytics`,
   utilisateur `dbt`) vise l'entrepôt GÉRÉ `client360-analytics-graal` du même locataire. Son onglet Explorer répond
   « host is not allowed (graal-api refuses private, loopback and cluster addresses unless the operator opens them:
   graal.connections.allowed-cidrs) », et son résumé dit « Sans chiffrement » alors que l'entrepôt sert du TLS épinglé.
   Une connexion ne connaissait que son hôte : `*.svc` est refusé par la règle des destinations utilisateur, et
   l'ouvrir par `allowed-cidrs` ouvrirait tout le cluster.
2. **(fonction)** « Toute création de bucket, stream, entrepôt… doit créer une connexion et y être liée. »

## Décision

1. **Une connexion DÉSIGNE la ressource gérée qu'elle joint, par son identifiant** — jamais par son nom d'hôte, jamais
   par une liste blanche `*.svc`. Champs additifs (`NON_EMPTY`) de `DataConnection` : `data_warehouse_id`
   (postgresql, mysql, mariadb, trino), `stream_id` (kafka, pulsar) ; `bucket_id` (s3) existait. L'entrepôt est lu
   dans le locataire de l'APPEL et sous le droit de l'appelant de le lire (`/datawarehouse/read`), à la création et à
   CHAQUE test ou inspection. L'hôte et le port sont ceux de l'entrepôt (posés par le serveur, ceux du corps sont
   remplacés) ; graal-api le joint par la politique de l'entrepôt géré (`DestinationPolicy.managed` : exactement
   `dw-<sig40 de CET id>.<namespace>.svc`, namespace ni de la plateforme, ni des runs, ni `kube-*`) et en
   **verify-full épinglé sur le certificat de l'entrepôt** (`ExternalJdbc.pinned`), quel que soit `ssl_mode`. Une base
   gérée d'avant TLS (sans certificat) garde le `ssl_mode` de la connexion jusqu'à son prochain `start`.
   - Refusés, garde entière : le MÊME hôte sans `data_warehouse_id` (« host is not allowed ») ; l'identifiant d'un
     entrepôt d'un AUTRE locataire (400 `DATAWAREHOUSE_NOT_FOUND`, comme un `bucket_id` inconnu) ; un entrepôt externe
     ou un schéma du Trino de la plateforme (400 : ce n'est pas une ressource gérée) ; un autre moteur ; un hôte
     d'entrepôt stocké qui viserait un autre service ou un namespace interdit.
   - `client360-base` se répare par un PATCH (`add /data_warehouse_id`) ; elle garde son utilisateur `dbt` et son secret.
2. **Chaque ressource de données GÉRÉE rattachée à un projet a UNE connexion de la plateforme** (`managed: true`) dans
   ce projet, liée dans les deux sens : la connexion porte l'identifiant de la ressource, la ressource rend
   `connection_id` (détail, création, modification ; pas la liste, pour ne pas ajouter une requête par ligne).

   | Ressource                               | Connexion                                                          | Identifiants                                 |
   | --------------------------------------- | ------------------------------------------------------------------ | -------------------------------------------- |
   | Base gérée PostgreSQL / MySQL / MariaDB | même type, hôte du Service, base de l'entrepôt, `ssl_mode=require` | compte en LECTURE SEULE `graal_ro`           |
   | Trino dédié, Starburst                  | `trino`, hôte et port du coordinateur                              | compte en lecture seule `graal_ro`           |
   | Flux Kafka / Pulsar géré                | `kafka` / `pulsar`, adresse d'amorçage du Service                  | aucun (le moteur n'a pas d'authentification) |
   | Bucket géré (`ManagedS3Uri`)            | `s3` + `bucket_id`                                                 | aucun (le bucket porte ses clés)             |

   Le mot de passe en lecture seule est **recopié** dans un secret de la connexion, créé comme système, scellé par le
   coffre ([ADR 0015](0015-les-secrets-d-un-locataire-sont-chiffres-en-base.md)) et lié au projet et à la destination
   (`graal.systems/project`, `lowcode-host`, `graal.systems/connection`) comme tout secret de connexion. Aucune réponse
   ne porte de valeur (pas même à la création : `secret_id` seulement), aucun journal non plus (classes d'erreur et
   comptes). Le superutilisateur ne sort jamais du namespace du client. Le secret de la connexion de la plateforme
   s'ouvre comme système (comme le mot de passe d'un entrepôt) : le droit qui compte est celui sur la ressource.
   Les types `trino`, `kafka`, `pulsar` ne se déclarent pas à la main (400) : graal les crée. Test et inspection
   d'une connexion `trino` passent par le chemin SQL de l'entrepôt (`queryDataWarehouse`, politique et certificat de
   l'entrepôt, droit de le lire) ; d'un flux, le test lit l'état du moteur et l'inspection répond **501**
   `connection.kafka.inspect` / `connection.pulsar.inspect` (lister les sujets n'est pas servi).

3. **Cycle de vie.** Création de la ressource : la connexion est créée APRÈS le commit de la ressource (hors de sa
   transaction) ; un échec ne défait pas une ressource déjà déployée, il est journalisé et rattrapé (point 4).
   Modification : rattachée, la connexion apparaît ; détachée, elle part ; changée de projet, elle suit. **Ressource
   sans projet : pas de connexion** — une connexion est l'objet d'un projet, il n'y a pas de projet où la ranger.
   **Suppression : la connexion et son secret partent avec la ressource** (choix contre l'« orpheline nommée » : une
   connexion de la plateforme sans ressource ne joint plus rien, et la garder ferait vivre un secret recopié sans
   objet). Une connexion d'UTILISATEUR qui désigne la ressource reste, et son test répond alors 400
   `DATAWAREHOUSE_NOT_FOUND` — jamais un repli sur la règle ordinaire. La connexion de la plateforme ne change que de
   nom, de description, de schéma et de chemin (400 nommé sinon) et ne se supprime pas à la main tant que sa
   ressource existe (400) ; une ligne restée orpheline, si. Unicité par la base : index partiels uniques
   `(tenant_id, data_warehouse_id|stream_id|bucket_id) where managed`.
4. **Rattrapage des ressources existantes** (dont `client360-analytics-graal` en dev et en prod) : au démarrage, sur la
   réplique LEADER, une fois par processus (`ManagedConnectionsReconciliation`, `graal.connections.managed.reconcile-on-startup`,
   vrai par défaut, borné par `…reconcile-timeout`, PT10M). Idempotent ; journal de comptes. Pas de route
   d'administration (elle aurait ajouté une opération au contrat) ; pas de SQL à la main.

## Conséquences

- Contrat additif : `DataConnection.{data_warehouse_id, stream_id, managed}`, `type` +`trino`/`kafka`/`pulsar`,
  `connection_id` en lecture seule sur `DataWarehouse`, `Stream`, `Bucket`. Aucune opération ajoutée.
- Changelog `db.changelog-job-updates-2026-11-04-connection-resource.xml` (colonnes additives, index uniques).
- Chaque connexion de base gérée consomme un secret du quota `secrets.max` du locataire.
- **Non couvert** : un RUN qui emploie la connexion d'une base gérée chiffre (`ssl_mode=require`) sans épingler le
  certificat (Sqoop et le low-code vérifieraient contre le magasin public, que le certificat auto-signé ne passe
  pas) ; l'épingle dans les runs est une suite. La connexion de la plateforme d'un flux n'est employée par aucun
  type de run aujourd'hui.
- Tests : `JdbcConnectionProbeManagedTest` (politique, épingle, refus), `ManagedConnectionsTest` (création, unicité,
  projet, suppression, rattrapage), `ManagedConnectionContextTest` (vrai contexte : liaison dans les deux sens,
  même hôte sans référence refusé, autre locataire refusé).

## Ce qui ferait changer d'avis

- Un besoin de connexion à un entrepôt géré d'un AUTRE locataire (partage entre locataires) : il passerait par une
  délégation explicite, jamais par l'hôte.
- Des runs qui épinglent le certificat de l'entrepôt : `ssl_mode` de la connexion de la plateforme passerait à `verify`.
- Un coût de quota de secrets jugé gênant : la connexion pourrait désigner le secret de l'entrepôt lui-même au lieu
  d'une copie, au prix d'une règle de liaison spéciale côté runs.
