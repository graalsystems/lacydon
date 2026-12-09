# ADR 0117 — La purge des tables Iceberg est faite par graal-api, bornée, et plus jamais par Polaris

**Date** : 2026-11-12 · **Statut** : proposée · **Portée** : `backend/app` (`system.iceberg` : relais, file et
boucle des purges ; `system.sql` : sortie `replace` d'un job SQL), changelog `job-updates-2026-11-12-iceberg-table-purge`,
catalogue Polaris (`polaris.config.drop-with-purge.enabled`), métadonnée de locataire `iceberg-table-purge` ·
**Ferme** [#446](https://github.com/graalsystems/lacydon/issues/446) (lacune DP-4) · **Amende**
l'[ADR 0087](0087-catalogue-iceberg-polaris-plutot-que-lakekeeper.md) : §2 (la purge au DROP n'est plus activée sur le
catalogue) et l'usage des clés `POLARIS_S3_*` par graal-api (elles servent désormais aussi à effacer, sous une politique de
session bornée à la table).

## Contexte

Le 2026-10-29 sur dev, plusieurs `DROP TABLE … PURGE` d'un seul locataire (`retail-extraction`, ~1 300 fichiers par table)
ont mis **tous** les locataires en échec : commits Iceberg en 500 (`CommitStateUnknownException`), `DELETE` en 503
(`iceberg.polaris unreachable`, le relais de graal-api), réconciliateur en échec ; 50 connexions de Polaris vers le RGW en
`CLOSE_WAIT` ; retour à la normale par la seule recréation du pod (#446). Un agent qui pilote graal par MCP peut déclencher la
même chose (`upload_code` + `run_job` d'un script `purge_table`).

### Diagnostic, prouvé (2026-11-12)

Reproduit sur `apache/polaris:1.8.0` en `--cpus=1 --memory=1g` (la limite du chart) avec un MinIO : trois tables de 1 300
fichiers purgées par pyiceberg pendant qu'un autre locataire commite. Lu dans les sources de Polaris 1.8.0, d'Iceberg 1.11.0 et
d'httpcore 4.4.16 (les versions de l'image), et confirmé par un vidage des fils (`jcmd 1 Thread.dump_to_file -format=json`).

1. **Le pool** : celui du client HTTP **Apache** du SDK AWS v2 qu'utilise le `S3FileIO` de Polaris, **50 connexions** par
   défaut, délai d'acquisition 10 s. Iceberg 1.11 le **partage** entre TOUS les `S3FileIO` du processus de même configuration
   HTTP (`HttpClientCache`, clé = paramètres HTTP, ni le locataire, ni la table, ni les identifiants). C'est donc **un seul
   pool pour tout Polaris** : les tâches de nettoyage ET l'écriture des `metadata.json` de chaque commit, de chaque locataire.
2. **Pourquoi une purge l'épuise** : `ManifestFileCleanupTaskHandler` lance **un fil virtuel par fichier** du manifeste
   (`Executors.newVirtualThreadPerTaskExecutor()`, sans borne). Au-delà de 50 suppressions en vol, un fil qui attend une
   connexion s'endort dans `AbstractConnPool$2.get` d'httpcore 4.4.16, **à l'intérieur d'un `synchronized`** : sur le JDK 21 de
   l'image, il **épingle** son porteur (`VirtualThread.parkOnCarrierThread`). Avec un CPU, les porteurs (2 mesurés) sont tous
   épinglés par des fils qui attendent ; les 50 fils qui **tiennent** une connexion (réponse reçue, en attente de reprise) ne
   sont jamais reprogrammés et ne la rendent jamais ; le stockage ferme la connexion inactive : `CLOSE_WAIT`. Chaque attente
   dure 10 s, puis la suivante épingle à nouveau : avec 3 874 fils en file, l'épuisement est quasi permanent.
   Vidage mesuré : 3 874 fils virtuels dans l'exécuteur de suppression, **2 porteurs épinglés** dans `AbstractConnPool`,
   **50 fils tenant une connexion** parqués en lecture de socket, 3 782 jamais démarrés ; **50 connexions en `CLOSE_WAIT`** vers
   le port S3 — exactement le relevé de dev.
3. **Pourquoi c'est global** : un commit de n'importe quel locataire (fil de travail Quarkus, pas virtuel) attend une connexion
   du même pool, échoue au bout de 10 s (`SdkClientException: Timeout waiting for connection from pool` →
   `CommitStateUnknownException`, 500) ; le relais de graal-api, lui, attend Polaris jusqu'à 2 min puis rend 503. Le banc a vu
   le locataire B **bloqué plus de deux minutes** dès la purge de A.
4. Le pool de graal-api (relais, 64 connexions) n'est pas la cause : il subit l'attente de Polaris.

Ce que Polaris 1.8.0 laisse régler ne suffit pas : `polaris.tasks.max-concurrent-tasks` borne les tâches, pas l'éventail d'UN
manifeste (1 300 fils pour un seul) ; agrandir le pool (`http-client.apache.max-connections`) recule le seuil sans le
supprimer, et le pool resterait partagé ; le JDK 24 (JEP 491, plus d'épinglage sur `synchronized`) n'est pas dans l'image UBI de
l'amont et laisserait de toute façon la purge d'un locataire occuper le pool de tous. Corriger Polaris, c'est un fork (l'image
dérivée de l'ADR 0087 ne change que `ca-certificates`).

## Options étudiées

| Option | Isole les locataires ? | Coût | Ce qui reste |
|---|---|---|---|
| A. Régler Polaris (tâches, pool, JDK) | Non (voir ci-dessus) | faible | le pool partagé, l'éventail par manifeste |
| B. Corriger Polaris (exécuteur borné) dans l'image dérivée | Oui pour la purge, pas pour le pool partagé | un fork Java à maintenir à chaque version | à proposer à l'amont (ticket rédigé plus bas) |
| C. Interdire toute purge | Oui | faible | fichiers orphelins pour toujours ; `DROP TABLE` des Trino cassé (Trino 483 purge TOUJOURS au DROP sur un catalogue REST, `TrinoRestCatalog#dropTable`, relu au `javap`) |
| **D. graal-api purge à la place de Polaris** (retenue) | **Oui** : Polaris ne purge plus jamais ; la purge a son propre client, sans pool partagé | ~1 j, une table, une boucle | les fichiers référencés hors de l'emplacement de la table restent (comme avec la purge bornée de Polaris) |

## Décision

1. **Polaris ne purge plus.** Le catalogue `graal` porte `polaris.config.drop-with-purge.enabled=false`
   (`PolarisCatalog.DROP_WITH_PURGE_VALUE`) ; la réconciliation le remet si quelqu'un le change. Polaris répond **403** à toute
   demande de purge, quel que soit le client (relais coupé, `runRelay: false`, Trino de la plateforme) : plus aucun chemin ne
   crée de tâche de nettoyage.
2. **Le relais réécrit la purge** (`IcebergPolarisRelay`) : un `DELETE …/tables/<t>?purgeRequested=true` (pyiceberg
   `purge_table`, Spark `DROP TABLE … PURGE`, `DROP TABLE` d'un Trino dédié) part chez Polaris en `purgeRequested=false`, sous
   le jeton du client (Polaris juge `TABLE_DROP`). La table est relue AVANT, sous le compte d'administration de graal-api
   (`metadata-location`, `location`) ; si Polaris accepte le DROP, la purge est mise en file, sinon rien.
3. **La sortie `replace` d'un job SQL sur le Trino de la plateforme** (seul DROP que graal-api compose chez un Trino qui parle
   à Polaris en direct) passe par graal-api en mode `rest` : DROP sans purge par l'API de Polaris, purge en file, APRÈS le
   contrôle de lecture (`IcebergTableDropAdapter`).
4. **La file** : `s_system.iceberg_table_purge` (une ligne par table, `done`/`failed` gardées). **La boucle**
   (`IcebergPurgeWorker`, chaque réplique) : au plus une purge par pas (`interval` PT5S), prise sous bail renouvelé à chaque lot
   (`FOR UPDATE SKIP LOCKED`), **une seule purge en cours par locataire** toutes répliques confondues ; échec → reprise à 1, 2,
   4… min (≤ 1 h), au-delà de `max-attempts` (5) ou sur refus → `failed`, journal ERREUR, fichiers laissés.
5. **La purge** (`IcebergTablePurger`) : un client S3 **propre à la purge** (`UrlConnectionHttpClient`, aucun pool partagé avec
   Polaris ni avec le reste de graal-api), **une requête à la fois**, `DeleteObjects` par lots de 500 clés, **500 objets/s au
   plus** par réplique (`graal.iceberg.purge.*`) ; ordre d'Iceberg (`CatalogUtil#dropTableData`) : données (si `gc.enabled`),
   manifestes, listes, métadonnées précédentes, statistiques, et le `metadata.json` courant **en dernier** (une reprise relit ce
   qui reste ; absent = déjà fait). **Rien hors de la table** : l'emplacement doit être strictement sous
   `[<préfixe>/]t_<locataire>/`, toute clé hors de `<table>/`, d'un autre bucket ou à segment `.`/`..` est comptée et laissée.
   Avec le STS (dev, prod), la politique de SESSION le dit aussi au stockage : `s3:GetObject` sous le locataire,
   `s3:DeleteObject` sous la table, rien d'autre. Si le RGW refuse `DeleteObjects` sous cette politique (il peut l'évaluer
   contre l'ARN du bucket), la purge passe d'elle-même à la suppression objet par objet.
6. **La règle du locataire** : métadonnée `iceberg-table-purge` (posée par l'administrateur de la PLATEFORME, comme toute
   métadonnée de locataire), sinon `graal.iceberg.purge.default-policy` (`allowed`) :
   - `allowed` : qui peut supprimer la table (`/catalog/delete`, `TABLE_DROP` chez Polaris) peut la purger ;
   - `admins` : la purge demandée par un run dont l'identité n'a pas `/tenant/admin` (jugée par le RBAC de graal, groupes
     compris, sous l'identité du run) reçoit **403 avant tout appel à Polaris** ; un DROP sans purge reste permis ;
   - valeur inconnue : `admins` (on ferme, journal AVERTISSEMENT).
   Le moteur d'un entrepôt dédié n'y est pas soumis : son DROP est la sortie `replace` que graal-api compose après avoir vérifié
   `/catalog/delete` du lanceur.
7. **MCP** : le serveur n'a **aucun outil** qui supprime ou purge une table (relevé le 2026-11-12, `web/apps/mcp/src/tools`). Le
   seul chemin d'un agent est un run (`upload_code` + `run_job`), qui passe par le relais : même file bornée, même règle
   `admins`. `run_job` et `upload_code` restent ce qu'ils sont ; rien n'est ajouté au catalogue d'outils.

## Conséquences

- **Sémantique d'Iceberg conservée** : la purge de Polaris était déjà asynchrone (tâche) ; le client reçoit le même 204.
- **Ce qui n'est pas effacé** : un fichier référencé hors de l'emplacement de la table (`write.data.path` ailleurs, manifeste
  forgé) reste — c'était déjà le cas de la purge de Polaris, bornée à l'emplacement par ses identifiants STS. Un commit qui se
  glisse entre la relecture et le DROP laisse ses fichiers (orphelins, jamais ceux d'un autre).
- **graal-api efface** avec le compte RGW de Polaris (`POLARIS_S3_*`), sous une politique de session bornée à la table : écart
  assumé à l'ADR 0087 (« pour LIRE, jamais pour écrire »). Le rôle STS du bucket doit permettre `s3:DeleteObject`, ce qu'il fait
  déjà pour Polaris.
- **Un client qui joint Polaris sans le relais** (`runRelay: false`) reçoit 403 sur une purge : il peut faire un DROP simple,
  ses fichiers restent. C'est voulu : aucune purge ne doit atteindre le pool de Polaris.
- **Débit** : 1 300 fichiers ≈ 3 s ; 1 million ≈ 35 min par réplique (bail renouvelé à chaque lot). Les fichiers d'une table
  supprimée restent visibles dans le bucket jusque-là (pas lisibles par le catalogue).
- **Observabilité** : journaux (`Purge Iceberg : …` en INFO, ERREUR pour un abandon) et la table elle-même (`status`,
  `deleted_objects`, `last_error`). Pas encore de métrique.
- **Ticket amont** (rédigé, non déposé — geste de Vincent) : « Polaris 1.8.0 : `ManifestFileCleanupTaskHandler` lance un fil
  virtuel par fichier contre le pool HTTP S3 partagé (Iceberg `HttpClientCache`, 50) ; sur JDK 21, les fils qui attendent une
  connexion s'épinglent dans `AbstractConnPool$2.get` (httpcore 4.4.16, `synchronized`) et affament ceux qui la tiennent :
  pool épuisé pour tout le processus, connexions en `CLOSE_WAIT`. Reproduction : purge de 3 tables × 1 300 fichiers avec
  `--cpus=1`. Proposition : exécuteur borné (configurable) pour les suppressions, ou suppression par lots
  (`SupportsBulkOperations`). »

## Preuves

| # | Preuve | Statut |
|---|---|---|
| 1 | Reproduction sur Polaris 1.8.0 `--cpus=1` : 50 `CLOSE_WAIT`, vidage des fils (2 porteurs épinglés, 50 fils tenant une connexion, 3 874 fils) | fait (2026-11-12, banc pyiceberg jetable) |
| 2 | `IcebergPurgeIsolationLiveTest` (`dev/verrou.sh lourd 40m -- dev/smoke/purge-isolee.sh`) : avant / après, tableau ci-dessous | fait (2026-11-12, 257 s, vert) |
| 3 | `IcebergTablePurgerMinioTest` (vraie table Iceberg, vrai MinIO, STS) · `IcebergPolarisRelayPurgeTest` · `IcebergPurgeWorkerOnPostgresTest` · `PolarisCatalogTest` | fait |
| 4 | `cd backend && ./mvnw -T1C verify` (2026-11-12, 43 min) | gardes 486/0, intégration 94/0, unitaires 3 445 dont 3 rouges, tous `HttpConnectionProbeOAuthTest` (« API unreachable » : la sonde vise l'adresse IPv4 du poste, injoignable ici ; même rouge le même jour dans un autre worktree, sans rapport avec ce chantier) |
| 5 | Sur dev : une purge réelle d'un run, `drop-with-purge=false` relu dans Polaris, ligne `done` | à faire (après fusion et synchronisation, action de Vincent) |
| 6 | RGW de `data` : `DeleteObjects` sous la politique de session (sinon repli objet par objet, à lire au journal) | à faire |

### Avant / après, mesuré (2026-11-12, `IcebergPurgeIsolationLiveTest`)

Polaris 1.8.0 `--cpus=1 --memory=1g`, MinIO ; A supprime avec purge 3 tables de 1 300 fichiers (3 912 objets) ; B fait un
chargement + un ajout toutes les 200 ms, 15 s au plus par opération ; 10 s de référence, puis 75 s d'observation.

| | B avant la purge | B pendant et après (75 s) | p95 de B | `CLOSE_WAIT` Polaris → S3 | « Timeout waiting for connection from pool » | objets de A restants |
|---|---|---|---|---|---|---|
| **avant** (Polaris purge, `drop-with-purge=true`) | 24 ok / 0 échec | **3 ok / 5 échecs** (délai de 15 s dépassé) | 799 ms | **50** | 8 | 3 852 |
| **après** (graal-api purge, Polaris en `false`) | 23 ok / 0 échec | **193 ok / 0 échec** | 285 ms | 1 | 0 | **0** |

Un premier passage (même jour) avait donné 2 ok / 5 échecs avant et 195 ok / 0 échec après, et avait trouvé un défaut de la
boucle (place libérée après le signal de fin : un pas enchaîné aussitôt la trouvait prise), corrigé avant ce passage.

## Ce qui ferait changer d'avis

- **Polaris borne ses suppressions** (exécuteur borné, ou lots) et tourne sur un JDK ≥ 24 : la purge pourrait revenir à Polaris
  — la file de graal-api resterait utile pour la règle `admins` et le débit plafonné par locataire.
- **Le RGW refuse aussi la suppression unitaire** sous la politique de session : élargir la politique au préfixe du locataire
  (la borne de graal-api reste), ou supprimer avec le compte sans session.
- **Un besoin de purge synchrone** (conformité : « les données sont effacées quand la réponse arrive ») : attendre la ligne
  `done` côté client, pas changer la file.
