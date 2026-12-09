---
title: Un job Spark ou PySpark, avec ses dépendances
description: "Guide pas à pas : une application PySpark découpée en script et paquet, lancée en mode local puis distribuée, qui lit et écrit des tables Iceberg par leur nom."
---

**Objectif** : exécuter une application PySpark qui importe son propre paquet Python, lit une table du
catalogue et en écrit une autre ; puis passer du mode local (un pod) au mode distribué (un master et
des workers créés pour le run).

Le guide reprend l'exemple
[`pyspark-examples`](https://github.com/graalsystems/examples/tree/main/pyspark-examples) du dépôt
d'exemples.

## Prérequis

- `graalctl` connecté, un projet (`PROJECT_ID`) et une identité (`IDENTITY_ID`) ;
- pour lire et écrire des tables : le rôle `Catalog Contributor` de l'identité sur le locataire
  (voir [le guide CSV](/docs/data-platform/guides/csv-to-sql), étape 1) ;
- Python 3.11 et `zip` sur votre poste.

Le type `spark` est un type de base : il tourne dans l'image `spark-py` (Apache Spark 3.5) sur toute
installation.

## 1. Organiser le code : un point d'entrée et un paquet

```text
pyspark-examples/
  spark_submit.py      point d'entrée, lancé par spark-submit
  tools/
    __init__.py
    processing.py      votre logique, importée par le point d'entrée
```

Le paquet voyage sous forme d'archive, et le point d'entrée l'enregistre auprès de Spark pour que le
driver et les exécuteurs puissent l'importer :

```python
# spark_submit.py (extrait)
from pathlib import Path
from pyspark.sql import SparkSession

spark = SparkSession.builder.appName("ventes").getOrCreate()
archive = Path(__file__).resolve().parent / "tools.zip"
if archive.is_file():
    spark.sparkContext.addPyFile(str(archive))

from tools.processing import run  # importable une fois l'archive enregistrée
```

Construisez l'archive :

```bash
cd examples/pyspark-examples
make package          # crée tools.zip
```

## 2. Lire et écrire des tables par leur nom

Un job Spark reçoit le catalogue Iceberg `graal` de votre organisation, déjà configuré : ni chemin
S3, ni clé, ni adresse de catalogue dans le code.

```python
ventes = spark.table("ventes")
(ventes.groupBy("region")
       .sum("chiffre_affaires")
       .writeTo("ventes_par_region")
       .createOrReplace())
```

## 3. Envoyer le code et créer le job

```bash
SCRIPT_KEY=$(graalctl libraries upload spark_submit.py)
ZIP_KEY=$(graalctl libraries upload tools.zip)

cat > job.json <<JSON
{
  "name": "spark-ventes",
  "identity_id": "$IDENTITY_ID",
  "timeout_seconds": 1800,
  "max_retries": 1,
  "parameters": ["--table", "ventes"],
  "libraries": [
    { "type": "file", "key": "$SCRIPT_KEY" },
    { "type": "file", "key": "$ZIP_KEY" }
  ],
  "options": {
    "type": "spark",
    "main_library": { "type": "file", "key": "$SCRIPT_KEY" },
    "instance_type": "Standard_Development_D1_v1",
    "conf": { "spark.sql.shuffle.partitions": "8" }
  }
}
JSON
JOB_ID=$(graalctl jobs create --project "$PROJECT_ID" -f job.json -o id)
graalctl jobs run "$JOB_ID" --follow
```

- `main_library` désigne le fichier que lance `spark-submit` ; les autres bibliothèques sont copiées à
  côté, dans `/workspace`.
- `parameters` (ceux du job, puis ceux du run) sont passés à votre programme comme arguments.
- `conf` passe en `--conf`. Le journal du run nomme les clés écartées, parce qu'elles n'ont pas de sens
  dans ce mode ou parce qu'elles sont réservées à la plateforme (authentification, ports, mémoire et
  cœurs des exécuteurs).
- À la place de `addPyFile`, `options.py_files` (une liste de bibliothèques) les passe à
  `spark-submit --py-files`.

## 4. Mode local : un pod

Sans `number_executors`, le job tourne en **mode local** : un seul pod, `spark-submit --master local[N]`,
où `N` est le nombre de cœurs du type d'instance. La mémoire du driver est calculée depuis celle de
l'instance, en laissant de la place aux processus Python de PySpark.

C'est le bon mode jusqu'à quelques dizaines de gigaoctets : pas de réseau entre exécuteurs, un seul
journal.

## 5. Mode distribué : un master et des workers pour le run

Avec `number_executors` à 2 ou plus, graal crée pour ce run un cluster Spark *standalone* : un master,
`number_executors` workers (16 au plus) à la taille de `executor_instance_type`, et le driver dans le
pod du run, à la taille de `instance_type`.

```bash
cat > distribue.json <<'JSON'
[
  { "op": "add", "path": "/options/number_executors", "value": 4 },
  { "op": "add", "path": "/options/executor_instance_type", "value": "Standard_Development_D2_v1" }
]
JSON
graalctl jobs patch "$JOB_ID" -f distribue.json
graalctl jobs run "$JOB_ID" --follow
```

Les échanges sont authentifiés par un secret tiré au hasard pour chaque run, et la politique réseau du
run n'admet que ses propres pods. À la fin du driver, master et workers sont supprimés ; un worker qui
échoue fait échouer le run. Le journal du run rassemble ceux de tous ses pods.

Vérifiez les types d'instance disponibles avec `graalctl instance-types list` : le type
`Standard_Development_D2_v1` de l'exemple est à remplacer par l'un des vôtres.

## 6. Changer la taille pour un seul run

```bash
graalctl api /jobs/$JOB_ID/runs -k jobrun \
  -d "{\"infrastructure_id\": \"$INFRA_ID\", \"instance_type\": \"Standard_Development_D2_v1\"}"
```

`instance_type` au lancement remplace, pour ce run seulement, celui du job et de ses membres.

## Variantes

- **Une application Spark en Java ou Scala** : `main_library` est le jar et `main_class_name` sa classe
  principale (exemple [`spark-examples`](https://github.com/graalsystems/examples/tree/main/spark-examples)).
- **Des scripts HiveQL** : le type `hive` les exécute avec Spark SQL sur le même catalogue (voir
  [Compatibilité HiveQL](/docs/data-platform/hiveql)).
- **Planifier** : `graalctl jobs schedule "$JOB_ID" "0 2 * * *"`, ou une étape d'un
  [workflow](/docs/data-platform/guides/scheduled-pipeline).

## Pièges

| Symptôme                                                 | Cause                                                                                                 |
| -------------------------------------------------------- | ----------------------------------------------------------------------------------------------------- |
| `ModuleNotFoundError: tools`                             | L'archive n'est pas dans `libraries`, ou l'import a lieu avant `addPyFile`                            |
| Le pod finit `OOMKilled`                                 | Le type d'instance est trop petit pour les données ; montez-le, ou passez en mode distribué           |
| Une clé de `conf` n'a pas d'effet                        | Elle est écartée en mode local ou réservée : le journal du run la nomme                               |
| `number_executors: 1` ne distribue pas                   | Le mode distribué commence à 2 exécuteurs                                                             |
| `Table or view not found`                                 | L'identité n'a pas de droit sur le catalogue, ou la table est dans un autre espace de noms            |

## Aller plus loin

- [Données et SQL](/docs/data-platform/data-and-sql) : le catalogue `graal`, Trino, Iceberg
- [Images de runtime](/docs/data-platform/runtime-images)
- [Comprendre un run en échec](/docs/data-platform/guides/debug-failed-run)
