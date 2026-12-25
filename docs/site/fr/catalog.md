---
title: Le catalogue de données
description: Catalogue Iceberg adressé par son nom dans Spark, Flink, Dask et Python, fiche de table, gouvernance, glossaire et outils MCP pour les agents.
---

Le catalogue de la Data Platform dit **quelles données existent, à qui elles appartiennent et qui peut
les lire**. Il s'appuie sur les tables Apache Iceberg de votre stockage objet : une table créée par un
job, par Trino ou par un autre outil apparaît au catalogue, et le catalogue ne copie aucune donnée.
Les buckets, le SQL et Iceberg sont décrits dans [Données et SQL](/docs/data-platform/data-and-sql).

## Une table, un nom, tous les moteurs

Chaque job reçoit un catalogue Iceberg nommé **`graal`**, déjà configuré, dont l'espace de noms est celui de
votre organisation. Une table s'y désigne par son nom, sans adresse, sans jeton ni clé de stockage dans le
code :

| Moteur                     | Lire une table                                              |
| -------------------------- | ----------------------------------------------------------- |
| Spark, local ou distribué  | `spark.table("ventes")`                                     |
| Python, jobs notebook, dbt | `graal.read_table("ventes")`                                |
| Dask                       | `graal.read_table_dask("ventes")` (lecture par les workers) |
| Flink                      | catalogue `graal` déclaré par un fichier SQL fourni au job  |
| Ray                        | `graal.load_table("ventes").scan().to_ray()`                |

Le jeton du run, qui n'existe que le temps de l'exécution, ouvre le catalogue ; aucune clé de stockage n'est
placée dans les pods du run. Trino lit les mêmes tables : ce que Spark écrit, Trino le relit, et réciproquement.

## Le catalogue suit Iceberg

Le catalogue se synchronise avec les tables Iceberg réelles :

- à la fin de chaque run, à la demande (bouton « Resynchroniser » de la console ou
  `synchronize_catalog` côté agent) et en tâche périodique ;
- une table créée hors d'un job, par exemple par une requête Trino, rejoint le catalogue ;
- une table supprimée du moteur est marquée **supprimée** et garde sa description, son propriétaire et ses
  étiquettes si elle revient ;
- les colonnes, leurs types (y compris imbriqués) et le nom utilisable dans Trino sont tenus à jour ; la
  description, le propriétaire, les étiquettes, le glossaire et la certification saisis par vos équipes ne sont
  jamais écrasés.

**Renommages.** Une table ou une colonne Iceberg renommée garde sa gouvernance : la description, le
propriétaire, les étiquettes, les termes du glossaire, la classification et les droits donnés sur la table
suivent le nouveau nom. Une table est reconnue à son identifiant Iceberg, une colonne à son identifiant de
champ, y compris quand seule la casse du nom change.

Quand l'ancien nom est réutilisé, comme lorsqu'une table est remplacée par renommage (dbt le fait à chaque
run), la gouvernance reste avec le nom, et la table ou la colonne renommée garde ses classifications. Cela
vaut pour un nom que le catalogue a encore, et pendant 24 heures après un renommage ; au-delà, le nom est
neuf et vide. Quel que soit le moment où passe la synchronisation, un renommage ne retire pas une
classification.

Les limites :

- le catalogue apprend un nouveau nom à la synchronisation suivante (fin d'un run, demande manuelle, toutes
  les 15 minutes par défaut) ; d'ici là il ne le connaît pas ;
- une copie (`CREATE TABLE AS`) est une autre table et n'hérite de rien ;
- une table enregistrée sous deux noms, et les tables publiées depuis un Hive metastore, sont rapprochées
  par leur nom ;
- le lignage déjà enregistré garde l'ancien nom.

## La fiche de table

La fiche d'une table se lit en huit onglets :

| Onglet         | Ce qu'il montre                                                                                                 |
| -------------- | --------------------------------------------------------------------------------------------------------------- |
| Vue d'ensemble | description, propriétaire, référents, étiquettes, certification, qualité                                        |
| Schéma         | colonnes, types, classification et étiquettes de chaque colonne                                                 |
| Aperçu         | quelques lignes réelles, lues par Trino **sous vos droits**                                                     |
| Statistiques   | lignes, fichiers, taille, partitionnement ; par colonne, valeurs nulles, minimum, maximum et valeurs distinctes |
| Historique     | les versions (snapshots) de la table : date, opération, volume modifié                                          |
| Lignage        | d'où vient la table, jusqu'à la colonne                                                                         |
| Usages         | qui interroge la table                                                                                          |
| Définition     | emplacement, format, propriétés Iceberg                                                                         |

Depuis la fiche, la console propose d'ouvrir la table dans l'éditeur SQL ou dans un notebook, et d'en
copier l'extrait de code pour Trino, Spark, Python, Dask, DuckDB ou JDBC.

## Gouvernance

- **Propriétaire et référents** : une personne ou un groupe de votre annuaire.
- **Étiquettes** sur les tables et les colonnes.
- **Certification** : une table est certifiée ou déclarée obsolète ; l'auteur et la date sont enregistrés par
  la plateforme.
- **Classification** des colonnes : publique, interne, confidentielle, sensible ou données personnelles.
- **Glossaire** : des termes métier, qu'on rattache à des tables et à des colonnes, et dont on retrouve les
  actifs liés.
- **Recherche à facettes** : par couche, format, étiquette, propriétaire, certification, qualité,
  classification ou nom de colonne. Les résultats respectent vos droits : une table que vous ne pouvez pas lire
  n'apparaît ni dans la liste ni dans les compteurs.

## Droits par couche, base et table

Les droits du catalogue se donnent avec les rôles de la plateforme (voir
[rôles et permissions](/docs/data-platform/roles-and-permissions)) sur toute l'organisation, sur une couche,
sur une base ou sur une seule table. Le droit sur une table est la réunion de ces quatre niveaux ; rien ne
retire un droit.

- Les listes et les recherches montrent ce que vous pouvez lire. Une couche ou une base apparaît dès que vous
  pouvez la lire, elle ou un élément qu'elle contient.
- Modifier ou supprimer une table demande le droit de modification sur la table ou plus haut ; créer une table
  demande le droit sur sa base ou plus haut.
- Le propriétaire d'une couche peut partager la couche, l'une de ses bases ou l'une de ses tables.
- En SQL, sur l'entrepôt dédié de votre organisation, une requête s'exécute quand vous pouvez lire **toutes**
  les tables qu'elle nomme. Sans droit sur toute l'organisation, écrivez les tables sous la forme
  `iceberg.schema.table` : `SHOW TABLES` donne les trois parties.
- Les jobs, `CREATE TABLE AS`, Spark, Python, les notebooks et les pipelines low-code lisent tout le lac ou
  rien : ils demandent le droit de lecture du catalogue sur l'organisation.

Chaque modification est tracée au journal d'audit.

La recherche se fait aussi par l'API, avec les mêmes facettes (`search`, `layer`, `format`, `tag`,
`owner`, `certification`, `quality`, `classification`, `column`) :

```bash
# les tables qui portent une colonne classée « données personnelles », dans la couche « expose »
curl -s "$GRAAL_API/tables?classification=pii&layer=expose&limit=50" \
  -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT"
```

Valeurs de classification : `public`, `internal`, `confidential`, `sensitive`, `pii` (données personnelles).

## Pour les agents : le serveur MCP

Les agents disposent de dix outils de plus pour le catalogue, en plus de `list_catalog`,
`get_table`, `search_catalog` et `set_table_description` : l'aperçu, les statistiques, l'historique des
versions, le glossaire, et les écritures de gouvernance (propriétaire, étiquettes, classification,
certification, synchronisation). Le chemin d'un agent va de la recherche à la requête : `search_catalog`,
`get_table`, `preview_table`, puis `query_sql` avec le nom qualifié de la table. Voir
[Agents IA (MCP)](/docs/data-platform/mcp).

## Un catalogue Iceberg REST standard

Le catalogue Iceberg est un **catalogue REST standard**, [Apache Polaris](https://polaris.apache.org/),
adossé à la base PostgreSQL de la plateforme. Il fournit à chaque requête des **identifiants de stockage limités
à la table** visée : aucune clé de stockage n'est partagée entre organisations. Les droits par base et par table
sont vérifiés par la plateforme : dans les pages du catalogue, l'API et les requêtes SQL de l'entrepôt dédié. Un moteur compatible avec le protocole REST d'Iceberg s'y branche avec les mêmes
noms de tables.

## Pour aller plus loin

- [Ingérer un CSV et l'interroger en SQL](/docs/data-platform/guides/csv-to-sql) — une table créée par un job, retrouvée au catalogue
- [Données et SQL](/docs/data-platform/data-and-sql)
- [Agents IA (MCP)](/docs/data-platform/mcp)
- [Sécurité et gouvernance](/docs/data-platform/security)
