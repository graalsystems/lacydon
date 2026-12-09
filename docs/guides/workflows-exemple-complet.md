# Un workflow complet, de bout en bout (ADR 0102)

**Date** : 2026-11-03 · **Statut** : exemple de définition ; lu par le mapper de l'application et validé par le graphe
(`WorkflowDag`) dans `WorkflowExampleTest`, qui relit CE fichier ; **jamais exécuté sur k3d ni sur dev**.

Un rafraîchissement de données par dlt, avec ce que l'ADR 0102 ajoute : verrou de l'état dlt
partagé entre deux workflows, sorties d'étape réutilisées, éventail par source, qualité et ingestion OpenMetadata, résumé
par un agent, approbation humaine, notification. Les identifiants (`job-*`, `conn-*`) sont à remplacer par ceux du projet.

```json
{
  "name": "client360-rafraichissement",
  "max_active_runs": 1,
  "max_parallel_tasks": 4,
  "inputs": [
    { "name": "mode", "type": "string", "default": "delta", "enum": ["delta", "full"] },
    { "name": "sources", "type": "json", "default": "[\"boond\", \"pennylane\", \"entra\"]" }
  ],
  "tasks": [
    { "type": "wait", "name": "mocks-prets", "sensor": "http", "connection_id": "conn-mocks", "path": "/health",
      "condition": "response.status == 200", "poke_interval_seconds": 30, "timeout_seconds": 900 },
    { "type": "job", "name": "extract", "ref": "job-extract", "depends": ["mocks-prets"],
      "for_each": "{{ params.sources }}", "max_parallel": 1, "lock": "dlt-client360",
      "parameters": ["source={{ item }}", "mode={{ params.mode }}"], "retries": 2, "retry_delay_seconds": 60 },
    { "type": "job", "name": "transform", "ref": "job-dbt-build", "depends": ["extract"], "lock": "marts" },
    { "type": "job", "name": "policies", "ref": "job-apply-policies", "depends": ["transform"], "trigger_rule": "all_done" },
    { "type": "catalog", "name": "qualite", "provider": "openmetadata", "connection_id": "conn-openmetadata",
      "action": "check_quality", "entity": "analytics.analytics.marts.fct_pnl", "max_failures": 0, "depends": ["policies"] },
    { "type": "catalog", "name": "lignage", "provider": "openmetadata", "connection_id": "conn-openmetadata",
      "action": "run_ingestion", "pipeline": "analytics.lineage_pipeline", "depends": ["policies"], "timeout_seconds": 3600 },
    { "type": "agent", "name": "resume", "provider": "llm", "depends": ["qualite", "lignage"],
      "prompt": "Résume pour le comité : {{ steps.transform.outputs | json }} ; qualité {{ steps.qualite.outputs.success }}/{{ steps.qualite.outputs.total }}.",
      "output_format": "text" },
    { "type": "approval", "name": "publier", "depends": ["resume"], "message": "{{ steps.resume.outputs.text }}",
      "timeout_seconds": 86400, "on_timeout": "skip" },
    { "type": "http", "name": "teams", "connection_id": "conn-teams", "method": "POST", "path": "/webhook",
      "body": "{\"text\": \"Marts publiés : {{ steps.resume.outputs.text | json }}\"}", "depends": ["publier"] }
  ]
}
```

Ce que chaque ligne fait :

| # | Étape | Mécanisme |
|---|---|---|
| 1 | `mocks-prets` | capteur HTTP : attend la santé de l'API, 15 min au plus |
| 2 | `extract` | un run du job par source (`for_each`), une à la fois, sous le verrou `dlt-client360` que tient aussi le workflow des contrats : les deux ne se chevauchent plus |
| 3 | `transform` → `policies` | `dbt build`, puis réapplication des droits même si dbt échoue (`all_done`) |
| 4 | `qualite`, `lignage` | OpenMetadata : tests de qualité de la table, ingestion du lignage attendue jusqu'à sa fin ; en parallèle |
| 5 | `resume` | la passerelle LLM du projet (budget, masquage) résume ce que les étapes ont publié |
| 6 | `publier` | un humain approuve (`POST …/steps/publier/decision`) ; sans décision en 24 h, l'étape est sautée |
| 7 | `teams` | un webhook par une connexion du projet, le texte de l'agent en corps |
