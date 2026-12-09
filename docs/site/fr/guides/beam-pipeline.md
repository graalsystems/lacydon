---
title: Un pipeline Apache Beam, en Java ou en Python
description: "Guide pas à pas : un pipeline Beam en Java exécuté par le DirectRunner, puis sur un cluster Flink créé pour le run ; la variante Python et ses dépendances."
---

**Objectif** : exécuter un pipeline Apache Beam sans maintenir de cluster. Le même jar tourne dans
le pod du run (DirectRunner) ou sur un cluster Flink que graal crée pour ce run et supprime après
(FlinkRunner). La variante Python suit le même chemin.

Le guide reprend l'exemple
[`beam-example`](https://github.com/graalsystems/examples/tree/main/beam-example) du dépôt d'exemples :
un comptage de mots vérifié contre les métriques de Beam.

## Prérequis

- `graalctl` connecté, un projet (`PROJECT_ID`), une identité (`IDENTITY_ID`) ;
- Java 17 et Maven 3.9 sur votre poste (variante Java) ;
- le type `beam` activé sur votre installation. C'est un type **spécialisé** : sans son image
  d'exécution (Beam 2.76.0 sur Java 17), l'API répond `501 feature_disabled`.

## 1. Construire le jar

```bash
cd examples/beam-example
mvn -q package -DskipTests
# → target/beam-example-1.0.0-SNAPSHOT.jar
```

Le SDK Beam est une dépendance `provided` : l'image d'exécution met Beam et ses runners sur le
classpath, le jar ne contient que vos classes. Alignez `-Dbeam.version=…` sur la version de l'image.

## 2. Créer le job (DirectRunner)

```bash
JAR_KEY=$(graalctl libraries upload target/beam-example-1.0.0-SNAPSHOT.jar)

cat > job.json <<JSON
{
  "name": "beam-word-count",
  "identity_id": "$IDENTITY_ID",
  "timeout_seconds": 1800,
  "max_retries": 0,
  "parameters": ["--top=8"],
  "libraries": [{ "type": "file", "key": "$JAR_KEY" }],
  "options": {
    "type": "beam",
    "runner": "direct",
    "main_library": { "type": "file", "key": "$JAR_KEY" },
    "main_class_name": "graal.systems.examples.beam.WordCount",
    "instance_type": "Standard_Development_D1_v1"
  }
}
JSON
JOB_ID=$(graalctl jobs create --project "$PROJECT_ID" -f job.json -o id)
graalctl jobs run "$JOB_ID" --follow
```

graal ajoute `--runner=DirectRunner --targetParallelism=<cœurs>` avant les `parameters` du job, qui
sont les options de votre pipeline. `main_class_name` vide : la classe `Main-Class` du manifeste du
jar.

Fin de journal attendue :

```text
Top 8 words:
  the           11
  it            10
  of            10
  was           10
  we             4
  age            2
  all            2
  before         2
Counted 85 words, 34 distinct (expected 85 and 34)
Word count OK
Exit with status 0
```

Si un compte ne correspond pas, le programme sort avec un code non nul et le run échoue.

## 3. Passer sur Flink sans changer le code

```bash
cat > flink.json <<'JSON'
[
  { "op": "replace", "path": "/options/runner", "value": "flink" },
  { "op": "add", "path": "/options/job_manager_instance_type", "value": "Standard_Development_D1_v1" },
  { "op": "add", "path": "/options/task_manager_instance_type", "value": "Standard_Development_D1_v1" },
  { "op": "add", "path": "/options/number_task_managers", "value": 2 }
]
JSON
graalctl jobs patch "$JOB_ID" -f flink.json
graalctl jobs run "$JOB_ID" --follow
```

Le run crée un JobManager et `number_task_managers` TaskManagers, soumet le pipeline par le
FlinkRunner, puis supprime le cluster. Les sorties écrites par le code du pipeline (ici, les mots les
plus fréquents) sont imprimées par un TaskManager : elles figurent dans le journal du run, qui
rassemble ceux de tous ses pods.

## 4. La variante Python

Un pipeline Beam en Python se déclare avec `"language": "python"` et le fichier à lancer, relatif à
`/workspace` :

```json
{
  "name": "beam-python-comptage",
  "identity_id": "<IDENTITY_ID>",
  "parameters": ["--input", "/workspace/texte.txt"],
  "libraries": [
    { "type": "file", "key": "<CLE_DU_PIPELINE>" },
    { "type": "file", "key": "<CLE_DU_TEXTE>" }
  ],
  "options": {
    "type": "beam",
    "language": "python",
    "file": "comptage.py",
    "runner": "flink",
    "job_manager_instance_type": "Standard_Development_D1_v1",
    "task_manager_instance_type": "Standard_Development_D1_v1",
    "number_task_managers": 2,
    "instance_type": "Standard_Development_D1_v1"
  }
}
```

- `module` remplace `file` pour un pipeline lancé par `python3 -m <module>` ;
- `main_library`, `main_class_name` et `properties` sont refusés en Python ;
- l'image tourne Python 3.11 avec `apache-beam` 2.76.0.

**Les dépendances** : envoyez-les comme bibliothèques, en roues (`.whl`) de préférence. Elles sont
installées pour le pilote **et** envoyées aux TaskManagers, qui n'ont pas d'accès réseau. Un
`requirements.txt` sert au pilote ; sur les TaskManagers, seuls comptent l'image et les paquets
déposés. Le journal du run dit combien de paquets ont été envoyés.

## Variantes

- **Enchaîner avec d'autres traitements** : le pipeline Beam devient une étape d'un
  [workflow](/docs/data-platform/guides/scheduled-pipeline), avant ou après des jobs Python ou Spark.
- **Flink seul** : le type `flink` exécute un job Flink (DataStream ou SQL) et reçoit le catalogue
  `graal` par un fichier SQL (`GRAAL_FLINK_CATALOG_SQL`, voir [Données et SQL](/docs/data-platform/data-and-sql)).

## Pièges

| Symptôme                                   | Cause                                                                                   |
| ------------------------------------------ | --------------------------------------------------------------------------------------- |
| `501 feature_disabled` à la création       | Le type `beam` n'a pas d'image sur votre installation                                   |
| `NoSuchMethodError` au démarrage          | La version de Beam du jar diffère de celle de l'image : alignez `beam.version`          |
| `ModuleNotFoundError` sur un TaskManager   | La dépendance n'a été envoyée qu'en `requirements.txt` : envoyez la roue               |
| La sortie du pipeline manque au journal    | Avec Flink, elle est dans le journal d'un TaskManager, rassemblé dans celui du run     |

## Aller plus loin

- [Jobs et workflows](/docs/data-platform/jobs-and-workflows) : les types de job
- [Images de runtime](/docs/data-platform/runtime-images)
- [Un job Spark ou PySpark](/docs/data-platform/guides/spark-job)
