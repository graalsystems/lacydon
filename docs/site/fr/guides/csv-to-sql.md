---
title: Ingérer un fichier CSV et l'interroger en SQL
description: "Guide pas à pas : d'un fichier CSV sur votre poste à une table Apache Iceberg du catalogue, interrogée en SQL avec Trino — par graalctl et par l'API."
---

**Objectif** : partir d'un fichier CSV posé sur votre poste, en faire une table Apache Iceberg du
catalogue de votre organisation, puis l'interroger en SQL. Comptez vingt minutes la première fois.

Le chemin le plus court passe par un **job Python** : le CSV et le script arrivent dans le run comme
bibliothèques, le script lit le CSV avec pandas et écrit la table par son nom avec le module `graal`.
Aucun chemin S3, aucune clé de stockage n'apparaît dans le code.

## Prérequis

- `graalctl` installé et connecté à votre locataire (voir
  [Ligne de commande et Terraform](/docs/data-platform/cli-and-terraform)) ;
- un projet (`PROJECT_ID`) et une identité d'exécution (`IDENTITY_ID`) : `graalctl projects list`,
  `graalctl identities list` ;
- **le droit d'écrire au catalogue pour cette identité** : le rôle `Catalog Contributor` sur le
  locataire (étape 1) ;
- pour l'étape SQL : un **Trino du locataire** (étape 6).

## 1. Donner à l'identité le droit d'écrire des tables

Un run n'ouvre le catalogue Iceberg que si son identité a le droit `/catalog/read` sur le
locataire ; pour **créer** une table, il lui faut aussi l'écriture. Le rôle `Catalog Contributor`
porte les deux. Un administrateur du locataire pose l'affectation :

```bash
ROLE_ID=$(graalctl api /roles -q size=200 -o json \
  | jq -r '(.content? // .)[] | select(.name == "Catalog Contributor") | .id')
TENANT=$(graalctl whoami -o json | jq -r .tenant)

cat > assignment.json <<JSON
{ "role_id": "$ROLE_ID", "principal_type": "client", "principal_id": "$IDENTITY_ID",
  "resource_type": "tenant", "resource_id": "$TENANT" }
JSON
graalctl api /assignments -k assignment -d @assignment.json
```

`principal_type` vaut `client` pour une identité ou une application, `user` pour une personne,
`group` pour un groupe.

:::caution[Une affectation se pose avec un compte de personne]
L'API refuse qu'une **application** (un jeton machine) pose une affectation : seule une personne
qui a le droit d'octroyer sur la ressource le fait. Lancez cette étape connecté avec votre compte
(`graalctl login`), pas avec les identifiants d'une application.
:::

## 2. Préparer le CSV et le script

```bash
cat > ventes.csv <<'CSV'
region,ville,mois,produit,quantite,prix_unitaire
Bretagne,Rennes,2026-01,pomme,120,1.25
Bretagne,Brest,2026-01,poire,80,2.10
Normandie,Caen,2026-01,pomme,95,1.30
Normandie,Rouen,2026-02,poire,60,2.05
Occitanie,Toulouse,2026-02,pomme,150,1.20
CSV

cat > charger_ventes.py <<'PY'
import json
import pandas as pd
import graal  # le catalogue Iceberg du locataire, fourni au run

ventes = pd.read_csv("/workspace/ventes.csv")
ventes["chiffre_affaires"] = ventes["quantite"] * ventes["prix_unitaire"]
graal.write_table(ventes, "ventes", mode="overwrite")  # crée la table au premier appel

resume = {"lignes": len(ventes), "regions": ventes["region"].nunique()}
print(ventes.groupby("region")["chiffre_affaires"].sum().round(2).to_string())
print("GRAAL_RUN_RESULTS " + json.dumps(resume))
PY
```

Deux conventions de la plateforme servent ici :

- tout fichier envoyé comme **bibliothèque** est copié dans `/workspace` avant le démarrage, sous son
  nom d'origine ;
- une ligne de journal qui commence par `GRAAL_RUN_RESULTS` suivie d'un objet JSON devient le
  **résultat** du run, affiché par la console à côté de son statut.

## 3. Envoyer les fichiers et créer le job

```bash
CSV_KEY=$(graalctl libraries upload ventes.csv)
SCRIPT_KEY=$(graalctl libraries upload charger_ventes.py)

cat > job.json <<JSON
{
  "name": "charger-ventes",
  "identity_id": "$IDENTITY_ID",
  "timeout_seconds": 900,
  "max_retries": 0,
  "libraries": [
    { "type": "file", "key": "$SCRIPT_KEY" },
    { "type": "file", "key": "$CSV_KEY" }
  ],
  "options": {
    "type": "python",
    "file": "charger_ventes.py",
    "instance_type": "Standard_Development_D1_v1"
  }
}
JSON
JOB_ID=$(graalctl jobs create --project "$PROJECT_ID" -f job.json -o id)
```

Le type d'instance de l'exemple existe sur une installation par défaut ; la liste de la vôtre est
rendue par `graalctl instance-types list`.

## 4. Lancer le run et suivre ses logs

```bash
graalctl jobs run "$JOB_ID" --follow
```

Sortie attendue, en fin de journal :

```text
region
Bretagne     318.0
Normandie    246.5
Occitanie    180.0
GRAAL_RUN_RESULTS {"lignes": 5, "regions": 3}
```

Le code de sortie de `graalctl` suit le run : `0` s'il réussit, `1` s'il échoue. Avec plusieurs
infrastructures, nommez la vôtre : `--infrastructure <id>` (`graalctl infrastructures list`).

## 5. Retrouver la table au catalogue

La table `ventes` est créée dans l'espace de noms de votre organisation. À la fin du run, le
catalogue se synchronise : ses colonnes et leurs types apparaissent sans saisie.

```bash
graalctl api /tables -q search=ventes
```

Cette recherche du catalogue ne rend que les tables que vous avez le droit de lire.

Dans la console : **Données → Catalogue**, puis la fiche de la table (schéma, aperçu, statistiques,
historique des versions).

## 6. Interroger la table en SQL

Le SQL sur le lac passe par **le Trino du locataire** : un moteur dédié à votre organisation, que
vous instanciez sur une de vos infrastructures. Il n'y en a pas par défaut. Pour en créer un
(une fois, par un administrateur du locataire) :

```bash
cat > trino.json <<JSON
{
  "name": "trino-analytique",
  "type": "managed",
  "infrastructure_id": "$INFRA_ID",
  "options": { "type": "trino", "instance_type": "Standard_Development_D1_v1" }
}
JSON
WAREHOUSE_ID=$(graalctl api /datawarehouses -k datawarehouse -d @trino.json -o json | jq -r .id)
```

Sans `infrastructure_id`, l'API répond `501 feature_disabled` (`datawarehouse.trino-platform`) :
il n'y a pas de Trino partagé par toute la plateforme. Une fois le moteur démarré, une requête de
lecture :

```bash
cat > requete.json <<'JSON'
{ "sql": "SELECT region, sum(chiffre_affaires) AS ca FROM ventes GROUP BY region ORDER BY ca DESC", "limit": 100 }
JSON
graalctl api /datawarehouses/$WAREHOUSE_ID/queries -k query -d @requete.json
```

Réponse attendue (abrégée) :

```json
{
  "columns": [{ "name": "region", "type": "varchar" }, { "name": "ca", "type": "double" }],
  "rows": [["Bretagne", 318.0], ["Normandie", 246.5], ["Occitanie", 180.0]],
  "truncated": false,
  "page": 0
}
```

La même requête se lance depuis la console (**Données → Entrepôt SQL**), depuis un notebook, ou
depuis votre outil BI par l'accès JDBC standard de Trino. L'opération n'accepte qu'**une instruction
de lecture** (`SELECT`, `WITH`, `SHOW`, `DESCRIBE`, `EXPLAIN`).

## Variantes

- **Sans écrire de code** : le type de job `lowcode` lit un CSV envoyé comme bibliothèque, agrège,
  contrôle et écrit le résultat. L'exemple
  [`lowcode_example`](https://github.com/graalsystems/examples/tree/main/lowcode_example) du dépôt
  d'exemples le montre, avec ses contrôles qualité.
- **Un fichier déjà sur le stockage objet** : déposez-le dans un bucket du projet
  (console **Données → Buckets**, ou `POST /buckets/{id}/data`), puis lisez-le depuis le job avec
  les identifiants de stockage rangés en [secrets](/docs/data-platform/secrets-and-libraries).
- **Ajouter des lignes au lieu de remplacer** : `graal.write_table(df, "ventes")` ajoute
  (`mode="append"`, le défaut).
- **Lire la table depuis un autre job** : `graal.read_table("ventes")` rend un DataFrame pandas ;
  `spark.table("ventes")` dans un job Spark.

## Pièges

| Symptôme                                                    | Cause                                                                                                    |
| ----------------------------------------------------------- | -------------------------------------------------------------------------------------------------------- |
| `CatalogUnavailable : … iceberg.json absent` dans le journal | L'identité du job n'a pas `/catalog/read` sur le locataire : étape 1                                     |
| `FileNotFoundError: /workspace/ventes.csv`                  | Le CSV n'est pas dans `libraries` du job, ou n'a pas ce nom à l'envoi                                     |
| `501 feature_disabled` sur `POST /datawarehouses`           | Pas d'`infrastructure_id` : le Trino est toujours dédié à votre organisation                             |
| `400 DATAWAREHOUSE_QUERY_FORBIDDEN`                          | La requête lit une table hors de l'entrepôt, ou ce n'est pas une instruction de lecture                  |
| `403 DATAWAREHOUSE_TABLE_FORBIDDEN`                          | Vous ne pouvez pas lire l'une des tables de la requête, ou elle n'existe pas                             |
| `409 DATAWAREHOUSE_STOPPED`                                  | L'entrepôt est arrêté : démarrez-le depuis sa page, puis relancez la requête                             |
| Les types de colonnes ne sont pas ceux attendus             | pandas devine les types du CSV : précisez `dtype=` dans `read_csv`, ou convertissez avant `write_table` |

## Aller plus loin

- [Données et SQL](/docs/data-platform/data-and-sql) et [le catalogue](/docs/data-platform/catalog)
- [Un pipeline planifié](/docs/data-platform/guides/scheduled-pipeline) : charger ce CSV chaque
  matin, puis contrôler le résultat
- [Déclencher sur l'arrivée d'un fichier](/docs/data-platform/guides/event-triggers-and-backfills)
- [Secrets et bibliothèques](/docs/data-platform/secrets-and-libraries)
