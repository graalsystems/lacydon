# ADR 0104 — Plus de Trino de la plateforme : un Trino est dédié, instancié par le client

**Date** : 2026-11-04 · **Statut** : acceptée sur le principe (Vincent, 2026-11-04 : « On avait dit que Trino
n'était plus partagé par toute la plateforme, mais instancié au choix par le client. ») ; lots 1 à 4 à faire ·
**Amende** : D-O12 ([ADR 0021](0021-decisions-de-conception-du-27-09.md)), [ADR 0020](0020-iceberg-catalogue-jdbc.md) §3,
[ADR 0100](0100-entrepots-geres-dans-le-namespace-du-client.md) lot 2 (« sans `infrastructure_id`, schéma du Trino de
la plateforme »), D1 de `docs/revue/2026-09-28.md` (« Iceberg + Trino SQL » : le SQL reste en v1, par un Trino du
client), `docs/strategie/perimetre-v1.md` (ligne « Entrepôt Trino : composant du chart ») · **Ne touche pas** :
ADR 0087 (Polaris maître), comptes RGW du lac.

## Contexte

Un entrepôt `trino` sans infrastructure est aujourd'hui un schéma `iceberg.t_<locataire>` du Trino déployé par le
chart (`graal-trino-coordinator`, dev et prod), partagé par tous les locataires. L'isolation entre locataires y tient
à un contrôle de graal-api (EXPLAIN de type IO), Trino lisant Polaris sous un principal de plateforme
(`trino-catalog`, `CATALOG_MANAGE_CONTENT`). Depuis l'ADR 0100 (lot 2), un `trino` AVEC infrastructure est un Trino
DÉDIÉ dans le namespace d'une infrastructure fiable du client, mais il ne sert que `tpch` : le lac du client ne lui
est pas ouvert. Relevé le 2026-11-04 : deux schémas de la plateforme existent (dev `entrepot-dev`, locataire Énergie
démo ; prod `dwh-prod`, locataire Admin tenant, un job SQL).

## Décision

1. **Il n'y a plus de Trino de la plateforme.** Un entrepôt `trino` géré exige `infrastructure_id` : c'est un Trino
   dédié (ADR 0100, lot 2), instancié par le client sur son infrastructure fiable et privée, à ses frais de
   ressources. Sans `infrastructure_id` : **501 `feature_disabled`** (`datawarehouse.trino-platform`), jamais un 404,
   jamais un schéma. Contrat inchangé (le 501 de `createDataWarehouse` est déjà déclaré).
2. **Le Trino dédié lit le lac de SON locataire** : catalogue `iceberg` par le relais Polaris de graal-api, sous un
   principal propre à l'entrepôt qui ne reçoit que les droits graal (`/catalog/read`, `/edit`) sur `t_<locataire>`,
   et des identifiants STS vendus par table, bornés au préfixe du namespace. L'isolation tient à Polaris et au STS ;
   le contrôle EXPLAIN de graal-api reste en défense en profondeur. Aucun accès à `CATALOG_MANAGE_CONTENT`, aucune
   vue REST. Sortie réseau du moteur : graal-api (relais) et le RGW en `ipBlock` /32, rien d'autre.
3. **« Le Trino du locataire »** remplace « l'entrepôt Trino de la plateforme » partout : éditeur SQL, sortie `table`
   des jobs SQL (second compte d'écriture, limité à `t_<locataire>`), aperçu du catalogue, assistant IA, MCP
   `query_sql`. S'il y en a plusieurs, le plus ancien en marche ; s'il n'y en a aucun :
   - éditeur SQL : les entrepôts JDBC du locataire restent interrogeables ; le lac affiche « aucun moteur SQL sur le
     lac : instanciez un Trino » (501 `datawarehouse.trino-platform`, sans rouge) ;
   - catalogue : liste, schémas, instantanés et statistiques inchangés (Polaris) ; aperçu et bornes min/max en 501
     `catalog.preview` (comportement existant) ;
   - job SQL `output=table` : 400 nommé ; `output=file` sur un entrepôt JDBC inchangé ;
   - MCP et assistant : erreur nommée invitant à créer un Trino.
4. **Coût pour le client** : au minimum un coordinateur seul (`number_workers: 0`) d'un type d'au moins 1 vCPU /
   2 Gio, garanti (requests égales aux limits), sans volume ; avec un worker, 2 vCPU / 4 Gio (mesure du
   dimensionnement de `graal-client360`). Compté dans `runs.cpu.max` / `runs.memory.max` en marche, libéré par
   `stop` ; facturé comme un moteur dédié (`UsagePeriods`). La plateforme libère 250m / 1 Gi de requests et 1 CPU /
   2 Gi de limites par environnement.
5. **Hors périmètre** : les utilisateurs RGW `graal-trino-dev` / `graal-trino-prod` sont le compte du LAC (AssumeRole
   de Polaris, façade Iceberg, confiance des rôles `graal-iceberg-tenant*`) et l'exception Lua du RGW sert la
   politique de la façade : ni l'un ni l'autre ne sont retirés. Leur renommage en `graal-iceberg-*` va au backlog
   v1.1.

## Migration en lots

| Lot | Contenu | Condition de sortie |
|---|---|---|
| 1 | Création d'un `trino` sans infrastructure en 501 ; console sans « Trino (plateforme) » ; schémas existants lisibles | `mvnw verify`, `OpenApiContractCoverageTest`, test du 501 |
| 2 | Trino dédié branché sur Polaris (décision 2) et « Trino du locataire » (décision 3) ; formulaire Trino dédié dans la console ; PR d'infrastructure de l'exploitant : Role moteur, quota et sorties pour `graal-demo` (dev) et un namespace prod | sur **dev** : lecture d'une table du locataire OK, d'un autre namespace refusée, aperçu, `query_sql`, CREATE TABLE AS |
| 3 | Par schéma : Trino dédié créé, jobs repointés, ancienne ligne supprimée (aucun DROP : les données restent dans Polaris) | démo sas-energie rejouée sur dev ; `dwh-prod` migré ou supprimé (Vincent) |
| 4 | Retrait : `deploy/graal/templates/trino.yaml`, bloc `trino:` des values, `graal.datawarehouse.trino.*`, `TrinoTokens`, branche plateforme de `JdbcDataWarehouseSqlAdapter`, client Polaris `trino-catalog`, couche 11 de `check-charts.sh`, Trino de `dev/k3d` ; init du catalogue JDBC déplacée hors de l'init-container de Trino ; clés Infisical `TRINO_JWT_KEY`, `TRINO_SHARED_SECRET`, `POLARIS_TRINO_CLIENT_SECRET` retirées, `TRINO_S3_*` gardées | `check-charts.sh` vert ; plus aucun pod `graal-trino-*` sur dev puis prod (sync par Vincent) |

## Conséquences

- Un locataire sans Trino n'a plus de SQL sur son lac : c'est un choix du client, pas une panne.
- Le site et le registre des écarts : F5.2 « SQL fédéré Trino » devient « prouvé sur le Trino de la plateforme
  (dev, prod) ; Trino dédié prouvé sur k3d » jusqu'à la preuve du lot 2 sur dev.
- Le lot 4 ne part qu'après la démo de vente rejouée sur dev : une preuve sur k3d ne suffit pas.
