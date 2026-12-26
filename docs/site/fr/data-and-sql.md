---
title: Données et SQL
description: 'Buckets, catalogue en couches, tables Apache Iceberg sur votre S3, entrepôt SQL avec Trino et magasins gérés : graphe, vecteurs, recherche.'
---

Le principe tient en une phrase : **vos fichiers restent sur votre stockage objet**. graal Data Platform les catalogue et les rend interrogeables ; elle ne les héberge pas et ne les
recopie pas ailleurs.

## Buckets et explorateur

Chaque projet dispose de buckets sur le stockage compatible S3 que vous fournissez. L'explorateur
sert aux deux gestes de tous les jours : déposer un jeu de données, et regarder ce qu'un run vient
de produire.

Les jobs y écrivent en **Parquet** par défaut. C'est un format ouvert, lisible par Spark, Pandas,
DuckDB et Trino sans conversion.

## Catalogue : couches, bases, tables, champs

Le catalogue est organisé en quatre niveaux :

1. **couche** — l'étage de raffinage (brut, nettoyé, exposé, selon votre convention) ;
2. **base** — le regroupement logique à l'intérieur d'une couche ;
3. **table** — le jeu de données lui-même, adossé à des fichiers du bucket ;
4. **champ** — les colonnes, leur type et leur description.

Ce n'est pas seulement un annuaire : c'est ce qui permet de savoir **ce qu'on a** et **qui y a
droit**, projet par projet. La connaissance des données ne reste pas dans la tête de la personne qui
les a déposées.

Les droits se posent par couche, par base et par table, avec les mêmes rôles et affectations que
le reste de la plateforme (voir [rôles et permissions](/docs/data-platform/roles-and-permissions) et les
[droits dans le catalogue](/docs/data-platform/catalog)). Les jobs et les notebooks font exception : ils
lisent tout le lac ou rien, avec le droit de lecture du catalogue sur l'organisation.

## Tables Apache Iceberg

Les tables sont au format **Apache Iceberg**, sur votre stockage objet : transactions, évolution
de schéma et voyage dans le temps, dans un format que tout l'écosystème lit.

Le catalogue Iceberg est un **catalogue REST standard**, adossé à la base PostgreSQL de la
Data Platform, avec un espace de noms par locataire. Trino, Spark, Flink, Dask et PyIceberg le
lisent tous, par le nom de la table. Quand un job écrit une table, ses champs apparaissent au
catalogue sans saisie. Le détail est dans [Le catalogue de données](/docs/data-platform/catalog).

### Lire et écrire une table par son nom depuis un job

Un job reçoit le catalogue Iceberg `graal` de son locataire sans rien configurer : ni chemin S3, ni
clé, ni adresse de catalogue. Le run porte un jeton qui ne vaut que pour lui, et les accès au
stockage sont signés par la plateforme. Le schéma par défaut est celui du locataire.

```python
# Spark (job spark, PySpark)
df = spark.table("ventes")
df.groupBy("region").count().writeTo("ventes_par_region").append()
```

```python
# Python, notebook, Ray : le module graal est fourni au run
import graal
df = graal.read_table("ventes")                  # pandas
graal.write_table(df, "ventes_nettoyees")         # crée la table au premier appel

# Dask : une partition par fichier, lue par les workers
ddf = graal.read_table_dask("ventes")
```

```java
// Flink : le catalogue est fourni au run en SQL
tEnv.executeSql(Files.readString(Path.of(System.getenv("GRAAL_FLINK_CATALOG_SQL"))));
tEnv.useCatalog("graal");
tEnv.executeSql("SELECT count(*) FROM ventes").print();
```

## Entrepôt SQL : Trino

L'entrepôt interroge vos tables en SQL avec **Trino** : un moteur **dédié à votre organisation**,
que vous instanciez sur une de vos infrastructures (un entrepôt de type `trino`, `POST /datawarehouses`
avec un `infrastructure_id` ; sans lui, `501 feature_disabled`). Une table du catalogue devient interrogeable sans copie ni chargement
préalable, et Trino joint vos tables Iceberg à vos bases existantes.

La page de l'entrepôt, dans la console, permet d'arrêter le moteur, de le démarrer à nouveau et de le
redémarrer ; un redémarrage coupe les requêtes en cours.

Les requêtes se lancent depuis l'éditeur SQL de la console, depuis un notebook, ou depuis votre
outil BI par l'accès **JDBC** standard de Trino. Les tables Parquet ou ORC existantes au format
Hive se lisent sur le même catalogue.

### Une requête, par l'API

```bash
curl -s -X POST "$GRAAL_API/datawarehouses/$WAREHOUSE_ID/queries" \
  -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT" \
  -H 'Content-Type: application/vnd.graal.systems.v1.query+json' \
  -d '{"sql":"SELECT region, count(*) AS n FROM ventes GROUP BY region","limit":100}'
# → {"columns":[{"name":"region","type":"varchar"},{"name":"n","type":"bigint"}],
#    "rows":[["Bretagne",2],…],"truncated":false,"page":0,…}
```

L'opération n'accepte qu'**une instruction de lecture** (`SELECT`, `WITH`, `VALUES`, `SHOW`,
`DESCRIBE`, `EXPLAIN` sans `ANALYZE`) ; `limit` est la taille de page, `page` commence à 0 et
`truncated` dit qu'il reste des lignes. Avec des droits sur quelques bases ou tables seulement, une requête
s'exécute quand vous pouvez lire toutes les tables qu'elle nomme, écrites `iceberg.schema.table` ; un refus dit laquelle l'a arrêtée. Le parcours complet, du fichier CSV à la requête, est dans le
guide [Ingérer un CSV et l'interroger en SQL](/docs/data-platform/guides/csv-to-sql).

## Bases externes : le chiffrement

Un entrepôt SQL ou une connexion de données peut désigner une base que vous exploitez déjà :
PostgreSQL, MySQL, MariaDB, SQL Server ou Oracle. `ssl_mode` dit comment graal-api lui parle :
`disable` (en clair), `require` (chiffré, le certificat n'est pas vérifié) ou `verify` (chiffré, et le
certificat et le nom du serveur sont vérifiés).

**Migrations de base.** Un job `database-migration` suit `ssl_mode` pour PostgreSQL, MySQL, MariaDB,
Synapse, DB2 et Oracle ; sans lui, il se connecte comme avant. Un job avec `require` ou `verify` face à
un serveur sans TLS fonctionnait jusqu'ici, en clair : il échoue désormais.

L'image Liquibase de la plateforme embarque les pilotes PostgreSQL et MariaDB (ce dernier sert aussi
MySQL), et aucun autre. Pour Oracle, Synapse ou DB2, désignez une image à vous qui embarque le pilote, par
exemple construite à partir de celle de la plateforme avec le jar du pilote ajouté dans
`/opt/liquibase/lib` : le réglage est `api.runtimeImages.liquibase` dans les valeurs Helm
(`GRAAL_RUNTIME_IMAGE_LIQUIBASE`). SQL Server n'a pas du tout de migration de base.

**Oracle.** Sans `ssl_mode`, la connexion est en clair. Avec `require` ou `verify`, elle va vers un
port TCPS de votre écouteur, souvent 2484 : indiquez ce port, le défaut reste 1521. Si TLS n'est pas
possible, la connexion échoue : elle ne repasse jamais en clair. Le champ base est le nom de service.

Un flux low-code en Pandas qui disait `require` ou `verify` face à un port en clair fonctionnait
jusqu'ici, en clair. Il échoue désormais : indiquez-lui le port TCPS.

Ce que cela ne fait pas :

- Aucun champ pour une autorité de certification privée. `verify` utilise le magasin de confiance de
  l'environnement Java de graal-api.
- Ni certificat client, ni wallet Oracle.
- Un job (Sqoop, migration de base, job lié à la connexion) vérifie le certificat avec son propre
  magasin de confiance, même quand la connexion dit `require` : un job ne peut pas sauter cette
  vérification. Avec un certificat auto-signé, il échoue.
- Un flux low-code diffère : en PySpark, `require` vérifie quand même le certificat, et en Pandas,
  `verify` demande un nom d'hôte, pas une adresse IP.
- Un job qui reçoit la connexion en variables doit les utiliser : `_JDBC_URL` dit `tcps`, et
  `_SSLMODE` dit ce qui est attendu. Avec TLS, `_URL` commence par `tcps://` et non `oracle://`, pour
  qu'un client qui se connecterait en clair ne puisse pas l'utiliser tel quel.

## Bases ajoutées par un module

Un module complémentaire peut déclarer un type de base de données. Ce type apparaît alors dans les choix d'une
nouvelle connexion de données et, s'il le permet, d'un nouvel entrepôt SQL externe.

- Le **pilote JDBC** n'est pas forcément fourni avec la plateforme. Placez le jar dans le répertoire désigné par
  `GRAAL_DATAWAREHOUSE_DRIVERS_DIR` (par défaut `/opt/graal/drivers`) puis redémarrez. La console signale un pilote
  absent. La licence du pilote vous lie à son éditeur.
- Les règles de destination, les secrets et les permissions sont ceux des autres bases. Une règle réseau peut aussi
  être nécessaire pour atteindre le port de la base.
- Un type peut être marqué **non vérifié** : il n'a jamais été essayé sur un système réel.
- Une **exécution** qui référence une telle connexion reçoit son adresse JDBC, l'utilisateur et le mot de passe, pas
  le pilote : le traitement apporte le pilote (son image, ou une bibliothèque et le réglage de classpath de Spark ou
  de Java).
- L'**éditeur low-code** ne propose pas ces connexions.
- Les requêtes sont envoyées en lecture seule, mais certains pilotes n'y voient qu'une indication : ne donnez au
  compte que des droits de lecture.
- Si le module est retiré, ses connexions et ses entrepôts peuvent encore être listés, lus et supprimés, pas utilisés.

## Magasins gérés : graphe, vecteurs, recherche

À côté du lakehouse, la plateforme déploie des **magasins non SQL gérés**, rattachés à un projet :
**Neo4j** (graphe), **Qdrant** et **Milvus** (vecteurs), **OpenSearch** et **Ecphoria** (recherche). Un magasin est
créé sur une infrastructure privée du locataire, avec une réplication bornée par la politique que fixe
l'administrateur de la plateforme ; le projet reçoit une **connexion gérée**, sans secret à copier, et
les jobs low-code y lisent et y écrivent. Un magasin s'arrête et redémarre sur ses volumes, et se
pilote aussi par les outils MCP `list_datastores`, `create_datastore`, `scale_datastore`,
`start_datastore` et `stop_datastore`.

### Ecphoria : une mémoire documentaire à recherche hybride

**Ecphoria** est un index documentaire (recherche lexicale et vectorielle) dont chaque lecture est filtrée par les permissions
du document. Un client externe, qui interroge pour le compte de ses utilisateurs, y lit par une clé de rôle `service`. Le
moteur se crée comme les autres, avec ces **options** :

| Option | Rôle | Après la création |
|---|---|---|
| `embedding` (`provider` : `none`, `ollama`, `openai_compatible` ou `local` ; `model`, `dimension`, `url`) | qui calcule les vecteurs ; `none` : recherche lexicale seule | **fixe** |
| `lexical_profile` (`default` ou `multilingual`) | découpage des termes | **fixe** |
| `client_keys` (`name`, `role`, `sha256`) | clés d'API de vos clients, **déclarées par leur empreinte** | modifiable (PATCH) |
| `external_clients` (`namespace`, `pod_labels`) | pods d'un autre espace de noms admis par la NetworkPolicy du magasin ; les étiquettes de pods sont obligatoires | modifiable (PATCH) |

Le client tire sa clé lui-même et déclare seulement son empreinte (`printf %s "$CLE" | sha256sum`) : **la plateforme ne
détient jamais le secret d'un client externe**. Rôles acceptés : `reader`, `writer`, `service`, `admin`. Changer
`embedding` ou `lexical_profile` rendrait l'index incohérent : la plateforme répond 400
`DATASTORE_OPTIONS_IMMUTABLE` ; créez alors un autre magasin et réimportez. Un PATCH de clés ou de clients redémarre les pods
une fois, seulement si les clés changent. Réplication : jusqu'à 5 répliques selon la politique (2 est refusé : pas de quorum),
sans montée en charge après la création.

**Liaison à un job.** Une connexion de type `ecphoria`, créée avec le magasin, se lie à un job du même projet
(`connection_bindings`). Le **rôle** de la liaison est le mode d'accès : `source` remet la clé de lecture seule (droit
`/datastore/read` de l'identité du job), `destination` la clé d'écriture (`/datastore/edit`) ; la clé d'administration n'est
jamais remise. Le run reçoit `<PRÉFIXE>_BASE_URL`, `<PRÉFIXE>_TENANT` (`default`), `<PRÉFIXE>_API_KEY` et, seulement si
l'adresse est en https, `<PRÉFIXE>_SSLROOTCERT`.

**À savoir.** Le moteur reste **indisponible** (création refusée en 501, `available: false` dans la liste des moteurs) tant
que l'opérateur n'a pas renseigné son image. L'adresse du magasin est en **http clair** par défaut, protégée par la
NetworkPolicy et les clés ; l'opérateur peut activer le TLS, prouvé par rendu de gabarit et par trois nœuds lancés hors cluster. Le magasin
a tourné sur un cluster, à une puis trois répliques, écrit par un job lié en `destination` et lu par un job lié en `source` ;
le TLS n'y a pas encore été activé. Le pipeline qui l'alimente depuis Confluence et SharePoint est décrit dans le guide
[Un corpus documentaire dans un magasin Ecphoria](/docs/data-platform/guides/document-corpus).

## Lignage

Le catalogue dit d'où vient chaque table : le lignage se suit **au niveau colonne**, du job qui
l'a produite jusqu'aux sources qu'il a lues. La page [Lakehouse et SQL](/platform/lakehouse) du
site présente aussi la documentation des jeux de données générée par IA.

## Pour aller plus loin

- [Ingérer un CSV et l'interroger en SQL](/docs/data-platform/guides/csv-to-sql) — le guide pas à pas
- [Un job Spark ou PySpark](/docs/data-platform/guides/spark-job)
- [Un corpus documentaire dans un magasin Ecphoria](/docs/data-platform/guides/document-corpus)
- [Vue d'ensemble des capacités](/docs/data-platform/scope)
- [Jobs et workflows](/docs/data-platform/jobs-and-workflows)
- [Machine learning](/docs/data-platform/ml)
