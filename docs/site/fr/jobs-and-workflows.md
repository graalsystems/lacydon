---
title: Jobs et workflows
description: Les types de job, les runs et leurs logs, les workflows en graphe, la planification cron et les déclencheurs sur événement.
---

Un job s'exécute sans que personne soit devant l'écran : il se planifie, se déclenche sur un
événement et se suit après coup. Cette page décrit les types de job, les runs et les workflows de graal
Data Platform.

## Les types de job

Chaque job a un **type**, qui décide de ce qu'il exécute et de l'image dans laquelle il tourne.

| Type      | Ce qu'il exécute                                                        | Image                                                                             |
| --------- | ----------------------------------------------------------------------- | --------------------------------------------------------------------------------- |
| `python`  | un script ou un paquet Python, dépendances installées au démarrage      | `python`                                                                          |
| `bash`    | une commande shell, pour les tâches d'exploitation                      | `toolbox`                                                                         |
| `spark`   | un traitement Spark (`spark-submit`), dimensionné par type d'instance   | `spark-py`                                                                        |
| `lowcode` | un graphe de l'[éditeur low-code](/platform/pipelines), traduit en code | `python` ou `spark-py`, selon la traduction ; le code arrive par l'init `lowcode` |

Le contrat porte aussi des types spécialisés, chacun servi par sa propre image d'exécution :
`docker`, `dbt`, `dask`, `ray` et `flink` ; pour l'apprentissage automatique, `tensorflow`,
`pytorch`, `xgboost` et `mxnet` ; `knime` et `airflow` ; `sql` et `notebook` ; `dlt` et `dbmate` ; la
famille Hadoop (`hive`, `apachesqoop`, `apachehadoop`, `apachemapreduce`) et celle de la sortie
d'Hadoop (`hadoop-assess`, `hdfs-copy`, `iceberg-migration`, `compare`) ; le flux et la JVM (`beam`,
`pulsar`, `kafka-mirror`, `spring-batch`, `spring-cloud-data-flow`, `akka-data-pipeline`) ; et `sas`,
des programmes SAS exécutés par un interpréteur qui ne demande pas de licence SAS. Un type dont l'image n'est pas configurée sur votre
installation répond `501 feature_disabled` (voir [images de runtime](/docs/data-platform/runtime-images)).

La création d'un job, pas à pas et en commandes, est dans le
[démarrage rapide](/docs/data-platform/quickstart).

## Un run, et ce qu'on en voit

Un job lancé produit un **run**. Pendant son exécution, quatre choses sont lisibles :

- **les logs**, paginés par curseur — la console les suit en direct, un client d'API les rejoue
  depuis n'importe quel point ;
- **les événements**, horodatés : mise en file, démarrage, étape, fin ;
- **les métriques** du conteneur ;
- **les fichiers** produits, dans le bucket du projet.

Un run porte un statut (`en file`, `en attente`, `en cours`, `réussi`, `échec`, `annulé`,
`nouvelle tentative`, `ignoré`) et une durée. C'est ce que montre la liste des jobs. L'API rend le
statut de fin d'un run sous la forme `complete`, `failed` ou `killed` ; la console l'affiche
« réussi », « échec » ou « annulé ». Pour annuler un run par l'API, mettez son statut à `killed` :
l'API refuse toute autre valeur. Quand le cluster du run ne répond pas, ou refuse de l'arrêter, l'annulation échoue
avec la raison et le run garde son statut : son programme tourne peut-être encore. L'annulation d'un run de workflow
aboutit quand même : une étape qui n'a pas pu être arrêtée le dit.

Un job porte aussi son **délai maximal** (`timeout_seconds`) et son **nombre de reprises**
(`max_retries`) : un run qui échoue est relancé automatiquement jusqu'à ce nombre.

## Workflows et planification

Un **workflow** enchaîne des étapes en graphe, les dépendances sont des arêtes. Une étape est un job,
un script, un sous-workflow, un appel HTTP, une attente, une condition, une validation humaine, un
agent, une inférence, une opération de catalogue… (14 types, avec le début et la fin). Une étape en échec arrête la branche qui en dépend sans emporter les autres. Chaque étape
porte ses propres reprises : `retries` (de 0 à 10 nouvelles tentatives) et `retry_delay_seconds` (le
délai avant une nouvelle tentative, 10 secondes par défaut, 24 heures au plus). Chaque tentative est
un nouveau run du job, qui reçoit son numéro dans la variable `GRAAL_ATTEMPT`.

Un workflow ou un job se déclenche :

- **à la main**, depuis la console, l'API ou un agent ;
- **par une planification cron** standard — sur un job, elle se pose par JSON Patch sur le champ
  `schedule` (exemple sur la page [API REST](/docs/data-platform/api)) ;
- **sur un événement** : l'arrivée d'un fichier, la fin d'un autre workflow, ou l'appel d'un webhook
  signé.

Les **backfills** rejouent un job ou un workflow planifié sur une plage de dates passées, de 1 à 5
exécutions à la fois ; chaque run reçoit la date logique qu'il traite dans la variable
`GRAAL_LOGICAL_DATE`, et un backfill en cours peut être annulé. Une date dont le run n'a pas pu être arrêté reste
`launched` jusqu'à la fin de ce run.

Les **alertes** préviennent par courriel ou par webhook quand un run échoue.

## Un workflow, en entier

Un workflow s'écrit en JSON (`POST /projects/{projectId}/workflows`, type de média `workflow`, ou
`graalctl workflows create --project <id> -f workflow.json`) :

```json
{
  "name": "pipeline-quotidien",
  "identity_id": "<IDENTITY_ID>",
  "tasks": [
    { "type": "start", "name": "start" },
    { "type": "job", "name": "ingest", "depends": ["start"], "ref": "<JOB_INGEST>",
      "retries": 3, "retry_delay_seconds": 120 },
    { "type": "job", "name": "aggregate", "depends": ["ingest"], "ref": "<JOB_AGGREGATE>",
      "success_condition": "results.rows > 0" },
    { "type": "job", "name": "cleanup", "depends": ["aggregate"], "ref": "<JOB_CLEANUP>",
      "trigger_rule": "all_done" },
    { "type": "end", "name": "end", "depends": ["cleanup"] }
  ],
  "schedule": { "type": "cron", "cron_expression": "0 6 * * *", "timezone": "Europe/Paris",
                "infrastructure_id": "<INFRA_ID>", "catch_up": "last" }
}
```

- `ingest` est retentée jusqu'à trois fois, deux minutes après chaque échec ;
- `aggregate` ne réussit que si son run publie `GRAAL_RUN_RESULTS {"rows": …}` avec un nombre
  positif ;
- `cleanup` part quoi qu'il arrive (`all_done`), mais le run du workflow reste en échec si une
  étape a échoué ;
- un workflow planifié par cron nomme son `infrastructure_id` (sinon `400 WORKFLOW_INVALID`), et
  `catch_up` dit quoi faire des échéances manquées pendant un arrêt du planificateur.

Des parcours complets, commandes et sorties attendues comprises :
[un pipeline planifié](/docs/data-platform/guides/scheduled-pipeline),
[déclencheurs et backfills](/docs/data-platform/guides/event-triggers-and-backfills),
[un job Spark](/docs/data-platform/guides/spark-job), [un pipeline Beam](/docs/data-platform/guides/beam-pipeline),
[un projet dbt](/docs/data-platform/guides/dbt-project),
[comprendre un run en échec](/docs/data-platform/guides/debug-failed-run).

## Garder, copier ou déplacer un projet

Les définitions d'un projet peuvent sortir de la plateforme dans un zip de fichiers JSON, un par connexion, job,
workflow et déclencheur, puis revenir : dans le même projet, dans un autre, ou dans une autre installation. Dans la
console, ouvrez les réglages du projet. Depuis un terminal :

```bash
graalctl api /projects/<PROJECT_ID>/export > definitions.zip
graalctl api -X POST /projects/<PROJECT_ID>/imports/project -d @definitions.zip      # le plan, rien n'est écrit
graalctl api -X POST /projects/<PROJECT_ID>/imports/project -d @definitions.zip \
  -q dry_run=false -q expected=<empreinte du plan>
```

Les fichiers sont faits pour être gardés dans git. Quand un objet en cite un autre, vous lisez son nom
(`@{job:load-orders}`), jamais un identifiant. À l'import, chaque nom est recherché avec vos droits. S'il manque quelque
chose, ou si deux objets portent le même nom, rien n'est écrit et le plan dit lesquels. Les objets sont ensuite écrits
un par un : l'import s'arrête au premier refus et dit ce qui a été écrit. Il s'arrête aussi si la connexion avec
l'appelant est coupée. Relisez le plan pour voir ce qui reste.

Les planifications ne démarrent pas par défaut : un nouveau job ou workflow arrive sans sa planification horaire, et un
nouveau déclencheur sur l'arrivée de fichiers arrive désactivé. Ajoutez `-q start_schedules=true` pour les écrire comme
elles sont dans l'archive.

Ce que l'archive ne contient **pas** :

- les exécutions, les journaux, les sessions et leurs résultats ;
- les valeurs des secrets, les identités Kerberos, le secret de signature d'un déclencheur webhook ;
- les endpoints, les espaces de travail et les expériences ;
- les buckets, entrepôts, flux, magasins de données, infrastructures, appareils, identités, utilisateurs et groupes :
  les définitions les citent par leur nom, et ils doivent exister là où vous importez ;
- les fichiers de code des bibliothèques : ils sont cités par leur nom de fichier et doivent d'abord y être déposés.

**Lisez les fichiers avant de les partager.** Un mot de passe saisi en clair est exporté tel quel, où qu'il soit : un
script, un argument, une variable d'environnement, un réglage du job (une clé de stockage dans les propriétés Spark, par
exemple), l'adresse, les paramètres, un en-tête ou le corps d'une étape HTTP. Une URL de notification qui porte un jeton
aussi.

## Pour aller plus loin

- [Orchestration](/platform/orchestration), la page du site
- [Images de runtime](/docs/data-platform/runtime-images)
- [API REST](/docs/data-platform/api)
