---
title: Comprendre un run en échec
description: "Guide pas à pas : retrouver le run qui a échoué, lire son statut, ses événements, son journal et son rapport, reconnaître les causes les plus fréquentes, corriger et relancer."
---

**Objectif** : face à un run en échec, aller du symptôme à la cause sans deviner, puis relancer.
Les mêmes lectures se font depuis la console, `graalctl`, l'API ou un agent IA.

## 1. Retrouver le run

```bash
graalctl runs list --project "$PROJECT_ID" --limit 10        # les derniers runs du projet
graalctl api /runs -q status=failed -q number=20             # les derniers échecs du locataire
graalctl runs list --job "$JOB_ID"                           # les runs d'un job
```

L'API rend le statut de fin sous la forme `complete`, `failed` ou `killed` ; la console affiche
« réussi », « échec » ou « annulé ». Pour un workflow, partez du run du workflow et de ses étapes :

```bash
graalctl runs list --workflow "$WF_ID"
graalctl api /workflows/$WF_ID/runs/<WORKFLOW_RUN_ID>/steps   # chaque tentative de chaque étape
```

## 2. Lire le run, puis ses événements

```bash
graalctl runs get "$RUN_ID" --job "$JOB_ID" -o json
graalctl api /jobs/$JOB_ID/runs/$RUN_ID/events
```

Les événements sont horodatés : mise en file, démarrage, étapes, fin. Un run qui reste longtemps
« en file » attend des ressources (quota du projet, capacité de l'infrastructure) ; un run qui
échoue avant tout journal a souvent échoué dans un **conteneur d'initialisation** (code, secrets,
catalogue).

## 3. Lire le journal

```bash
graalctl runs logs "$RUN_ID" --job "$JOB_ID"                  # ce qui est écrit
graalctl runs logs "$RUN_ID" --job "$JOB_ID" --follow         # jusqu'à la fin du run
graalctl api /jobs/$JOB_ID/runs/$RUN_ID/logs/download > run.log   # le journal complet, en texte
```

Le journal d'un run rassemble **tous ses pods et tous leurs conteneurs**, conteneurs d'initialisation
compris : workers Spark, TaskManagers Flink, master. Un conteneur bloqué (image introuvable, par
exemple) le dit par une ligne qui commence par `[graal]` au lieu de laisser un journal vide.

Par l'API, les logs se lisent par curseur : la réponse porte un en-tête `X-Cursor`, à renvoyer en
paramètre `cursor` pour obtenir la suite, et seulement la suite.

## 4. Lire ce que le run a déclaré

| Lecture                                         | Ce qu'elle rend                                                                                    |
| ----------------------------------------------- | -------------------------------------------------------------------------------------------------- |
| les **résultats** (`results` du run)            | la dernière ligne `GRAAL_RUN_RESULTS {…}` du journal : comptes, contrôles échoués…                |
| `GET /jobs/{jobId}/runs/{runId}/report`         | le rapport d'exécution par étape (dbt, dlt…) : issue, durée, lignes touchées, message ; 30 jours |
| `GET /jobs/{jobId}/runs/{runId}/quality`        | le rapport des contrôles qualité d'un pipeline low-code                                            |
| `GET /jobs/{jobId}/runs/{runId}/metrics`        | le processeur et la mémoire consommés par le run                                                   |
| `GET /jobs/{jobId}/runs/{runId}/files`          | les fichiers produits par le run                                                                   |

Publier ses propres résultats ne coûte qu'une ligne dans votre code :

```python
import json
print("GRAAL_RUN_RESULTS " + json.dumps({"lignes": 35040, "controles_echoues": []}))
```

Dans un workflow, une étape peut en faire une condition de succès :
`"success_condition": "results.lignes > 0"`.

## 5. Reconnaître la cause

| Ce que vous lisez                                                    | Cause                                                                                   | Correction                                                                         |
| -------------------------------------------------------------------- | --------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------- |
| `501 feature_disabled` à la création ou au lancement                 | Le type de job (ou la fonction) n'est pas activé sur l'installation                     | Activer l'image du type, ou choisir un type de base (`python`, `bash`, `spark`)   |
| `400 MISSING_PARAMETER` (`identity_id`)                              | Le job cite des secrets sans identité                                                   | Ajouter `identity_id`                                                              |
| « il faut au moins une infrastructure »                              | Pas d'`infrastructure_id` au lancement                                                  | `--infrastructure <id>`, ou `GRAAL_INFRASTRUCTURE`                                |
| `QUOTA_EXCEEDED`, ou run longtemps en file                           | Quota du projet atteint (processeur, mémoire, nombre de runs)                           | Attendre, réduire le type d'instance, ou relever le quota                         |
| `FileNotFoundError: /workspace/…`                                    | Le fichier n'est pas dans `libraries`, ou `options.file` ne porte pas son nom d'origine | Corriger `libraries` / `options.file`                                              |
| `CatalogUnavailable : … iceberg.json absent`                         | L'identité n'a pas `/catalog/read` sur le locataire                                     | Rôle `Catalog Reader` ou `Catalog Contributor` (voir [sécuriser](/docs/data-platform/guides/secure-project)) |
| `KeyError` sur une variable de secret                                | L'identité n'a pas le droit de lire le secret : il est omis sans erreur                 | Rôle `Secret Reader` sur le secret                                                 |
| Le pod finit `OOMKilled`                                             | Mémoire du type d'instance trop petite                                                  | Type d'instance plus grand, ou Spark distribué                                     |
| Le run est arrêté au bout de `timeout_seconds`                       | Délai maximal du job (3 600 s par défaut) ou de l'étape atteint                         | Relever `timeout_seconds`, ou découper le traitement                              |
| `success_condition false: …` sur une étape                           | Le run a réussi, mais la condition de l'étape est fausse                                | Lire les résultats publiés ; corriger la donnée ou la condition                   |
| Un run part et n'aboutit jamais, sans message, sondes vertes         | Le workload ne joint pas l'API pour signaler son avancement                             | Voir [Dépannage](/docs/data-platform/troubleshooting), point 4                     |

## 6. Corriger et relancer

```bash
graalctl jobs patch "$JOB_ID" --set timeout_seconds=7200        # par exemple
graalctl jobs run "$JOB_ID" --follow
```

Pour un workflow, relancez le run en échec : `POST /workflows/{workflowId}/runs/{runId}/rerun`. Un
agent dispose de `rerun_run`, qui relance un run passé avec les mêmes paramètres et la même
infrastructure.

Pour que ce soit automatique la prochaine fois : `max_retries` sur le job, ou `retries` et
`retry_delay_seconds` sur l'étape du workflow ; chaque tentative reçoit son numéro dans
`GRAAL_ATTEMPT`.

## 7. Être prévenu, et déléguer le premier tri

- une alerte `on_failure` par courriel ou par webhook signé, avec la fin du journal si vous le
  choisissez (`include_log_tail`) : voir [Un pipeline planifié](/docs/data-platform/guides/scheduled-pipeline), étape 6 ;
- un agent IA en lecture seule fait le premier tri : `list_runs`, `get_run_logs`, `get_run_quality`,
  `get_run_report` (voir [Brancher un agent IA](/docs/data-platform/guides/ai-agent-mcp)).

## Aller plus loin

- [Dépannage](/docs/data-platform/troubleshooting) : les pannes d'installation
- [Jobs et workflows](/docs/data-platform/jobs-and-workflows)
- [API REST](/docs/data-platform/api) : la forme des erreurs
