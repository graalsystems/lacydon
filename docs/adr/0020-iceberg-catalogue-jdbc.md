# ADR 0020 — Les tables sont en Iceberg, avec un catalogue JDBC dans le PostgreSQL de graal

**Date** : 2026-09-27 · **Statut** : acceptée (décision de Vincent) · **Portée** : entrepôt (Trino, gabarits `dwh.*`),
catalogue (`meta`), images `spark-py`, `python` et `jupyter`, chart `deploy/graal`

## Contexte

L'entrepôt est cassé de deux façons (revue du 27/09, §1 « Entrepôt / catalogue ») :
- son code attend un métastore Hive **Thrift** qui n'existe pas (gabarits `dwh.*`, `metastore.proxy.*`) ;
- le site promet un métastore **« fichier »**, un mode que Trino 483 ne documente pas.

Le catalogue de graal (couches, bases, tables, champs) est de son côté un CRUD manuel, sans lien avec
les données. Il n'y a **aucune** opération de requête SQL au contrat.

Or le marché de 2026 s'est aligné sur un format de table ouvert :
- OVHcloud Data Platform, IOMETE et Cloudera sont sur Iceberg ;
- c'est aussi l'argument de réversibilité du Data Act.

## Décision

1. **Les tables sont en Apache Iceberg**, sur l'object storage du locataire.
2. **Le catalogue Iceberg est un catalogue JDBC** qui vit dans le PostgreSQL de graal : un schéma
   dédié, par locataire. Il n'ajoute aucun service à héberger. Trino (connecteur `iceberg`,
   `iceberg.catalog.type=jdbc`), Spark (`iceberg-spark-runtime`) et PyIceberg le lisent tous.
3. **Trino est un composant du chart `graal`**, dans le namespace `graal`, et non une charge de `graal-run` :
   - image Harbor ;
   - PSA restricted ;
   - sans Ingress ;
   - joint par graal-api et par les runs, à travers la NetworkPolicy de run ([ADR 0019](0019-une-networkpolicy-par-run.md)).
4. **Le catalogue de graal se synchronise sur le catalogue Iceberg** en fin de run. Les champs d'une
   table écrite par un job apparaissent sans saisie. Le RBAC par ressource s'applique, avec les rôles
   `Catalog *` déjà seedés.
5. **Addition de contrat** : `POST /datawarehouses/{id}/queries`, en lecture seule, avec `LIMIT` et
   délai imposés. Elle s'accompagne d'un outil MCP `query_sql`. Cette évolution est additive (règle 2
   du `CLAUDE.md`).
6. Les formats Hive existants (tables Parquet ou ORC externes) sont lus par le connecteur `hive` de
   Trino, sur le même catalogue, **en lecture**. La migration Hive → Iceberg est une procédure
   documentée, pas une fonction de v1. Le bridge Hadoop la réutilise.

## Conséquences

- On supprime les gabarits `metastore.proxy.*`, les chemins Thrift de `dwh.*` et la dépendance au
  `metastore-endpoint`. La garde anti-NPE de `HiveMetastoreKubernetesJobEnricher` doit passer
  **avant** le premier run Spark.
- Les images `spark-py`, `python` et `jupyter` embarquent le runtime Iceberg et PyIceberg, avec des
  versions épinglées, compatibles entre elles et avec Trino.
- Test d'acceptation :
  - un job Spark écrit une table Iceberg ;
  - Trino la lit ;
  - le catalogue graal affiche ses champs sans appel manuel ;
  - la requête de l'acte 5 de la démo répond en moins de 5 s sur la stack seedée.
- Trino signale que le catalogue JDBC est moins éprouvé que REST en écritures concurrentes : la
  concurrence d'écriture sur une même table est couverte par un test.

## Ce qui ferait changer d'avis

- Des écritures concurrentes intensives, ou une gouvernance fine au niveau du catalogue (credential
  vending). On passerait alors à un catalogue **REST** (Lakekeeper, Polaris) derrière la même API ;
  la bascule est un changement de configuration des moteurs, pas des données.
- Un client dont l'existant est un métastore Hive qu'il ne peut pas quitter : on le lirait en
  fédération, jamais en le réhébergeant.
