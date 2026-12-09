---
title: Un pipeline planifié, avec reprises et alertes
description: "Guide pas à pas : trois jobs enchaînés par un workflow, des reprises par étape, un contrôle qualité qui arrête le pipeline, une planification cron et des alertes par courriel et webhook."
---

**Objectif** : chaque matin à 6 h, ingérer des relevés, les agréger, puis contrôler le résultat ;
reprendre automatiquement une étape qui échoue par accident ; être prévenu quand le pipeline
s'arrête pour de bon.

Ce guide s'appuie sur le projet d'exemple
[`energy-consumption`](https://github.com/graalsystems/examples/tree/main/projects/energy-consumption)
du dépôt d'exemples : trois jobs Python qui se passent leurs données par des tables Iceberg.

```text
ingest ──▶ aggregate ──▶ quality
energy_hourly   energy_daily   (échoue si un contrôle ne passe pas)
```

## Prérequis

- `graalctl` connecté à votre locataire, et `jq` ;
- le dépôt d'exemples cloné : `git clone https://github.com/graalsystems/examples` ;
- le rôle `Tenant Administrator` pour la première exécution, qui pose les droits de l'identité
  (sinon, demandez une identité déjà dotée des droits listés à l'étape 1 et passez-la par
  `--identity <id>`).

## 1. Déployer le projet en une commande

```bash
cd examples
projects/deploy-project.sh projects/energy-consumption
```

Le script crée (ou retrouve par son nom) :

1. le projet `example-energy-consumption` ;
2. l'identité `example-energy-consumption-runner`, sous laquelle tournent les jobs et le workflow ;
3. ses droits, et rien de plus : `Project Contributor` sur le projet, `Job Reader` sur chaque job,
   `Catalog Contributor` sur le locataire (lire et écrire les tables par leur nom),
   `Infrastructure Reader` sur l'infrastructure des runs ;
4. les trois jobs, leur code envoyé comme bibliothèques ;
5. le workflow `energy-daily-pipeline`.

Relancé après une modification, il **met à jour** ce qui existe (code, options, étapes) et garde
l'historique des runs. Il ne supprime jamais rien.

## 2. Lire la définition du workflow

Le workflow est un graphe d'étapes ; une arête est une entrée de `depends`. Voici celui du projet,
enrichi de ce que ce guide ajoute (reprises, délai, étape de nettoyage) :

```json
{
  "name": "energy-daily-pipeline",
  "identity_id": "<IDENTITY_ID>",
  "schedule": { "type": "once" },
  "tasks": [
    { "type": "start", "name": "start" },
    { "type": "job", "name": "ingest", "depends": ["start"], "ref": "<JOB_INGEST>",
      "retries": 3, "retry_delay_seconds": 120, "timeout_seconds": 1800 },
    { "type": "job", "name": "aggregate", "depends": ["ingest"], "ref": "<JOB_AGGREGATE>",
      "retries": 1 },
    { "type": "job", "name": "quality", "depends": ["aggregate"], "ref": "<JOB_QUALITY>" },
    { "type": "end", "name": "end", "depends": ["quality"] }
  ]
}
```

| Champ d'une étape     | Ce qu'il fait                                                                                                      |
| --------------------- | ------------------------------------------------------------------------------------------------------------------ |
| `retries`             | de 0 à 10 nouvelles tentatives après un échec ; chaque tentative est un nouveau run, numéroté dans `GRAAL_ATTEMPT` |
| `retry_delay_seconds` | délai avant une nouvelle tentative (10 s par défaut, 24 h au plus)                                                 |
| `timeout_seconds`     | durée maximale d'une tentative ; au-delà, le run est arrêté et la tentative comptée en échec                       |
| `trigger_rule`        | quand l'étape part : `all_success` (défaut), `all_done` (quoi qu'il arrive), `one_failed` (une dépendance a échoué) |
| `success_condition`   | une expression sur les résultats publiés par le run (`results.rows > 0`) qui doit être vraie pour réussir          |

Appliquez ces champs par JSON Patch sur la liste des étapes, ou modifiez `workflow.json` et relancez
le script de l'étape 1 :

```bash
WF=$(graalctl workflows list -o json | jq -r '(.content? // .)[] | select(.name == "energy-daily-pipeline") | .id')
graalctl workflows get "$WF" -o json | jq '.tasks' > tasks.json
# … éditez tasks.json …
jq '[{op: "replace", path: "/tasks", value: .}]' tasks.json > patch.json
graalctl workflows patch "$WF" -f patch.json
```

Une définition invalide est refusée à l'écriture, avec la raison. Pour la vérifier sans rien écrire :
`POST /projects/{projectId}/workflows/validate` (ou l'outil MCP `validate_workflow`).

## 3. Lancer le workflow une première fois

```bash
INFRA_ID=$(graalctl infrastructures list -o id | head -1)
graalctl workflows run "$WF" --infrastructure "$INFRA_ID" --wait
```

Les trois runs prennent environ une minute chacun sur `Standard_Development_D1_v1`. Le code de sortie
suit l'issue du workflow. Pour voir chaque tentative de chaque étape :

```bash
graalctl runs list --workflow "$WF"
graalctl api /workflows/$WF/runs/<WORKFLOW_RUN_ID>/steps
```

Dans la console, **Workflows → energy-daily-pipeline** montre le graphe, l'état de chaque étape et le
journal de chaque tentative.

## 4. Voir le contrôle qualité arrêter le pipeline

Le job `quality` sort avec le code `1` si un contrôle échoue ; l'étape échoue, et le run du workflow
est marqué en échec. Pour le provoquer, montez dans `jobs/quality/quality.py` la corrélation exigée de
`0.5` à `0.95`, relancez `deploy-project.sh`, puis le workflow : l'étape `quality` échoue sur les
régions en dessous du seuil.

Une étape qui échoue arrête **la branche qui en dépend**, pas les autres. Pour une étape qui doit
partir quoi qu'il arrive (nettoyage, rapport), donnez-lui `"trigger_rule": "all_done"` : elle
s'exécute, et le run du workflow reste en échec si une autre étape a échoué.

## 5. Planifier : chaque matin à 6 h, heure de Paris

```bash
cat > schedule.json <<JSON
[{ "op": "add", "path": "/schedule", "value": {
    "type": "cron", "cron_expression": "0 6 * * *", "timezone": "Europe/Paris",
    "infrastructure_id": "$INFRA_ID", "catch_up": "last" } }]
JSON
graalctl workflows patch "$WF" -f schedule.json
```

- `infrastructure_id` est **obligatoire** sur un workflow planifié (sinon `400 WORKFLOW_INVALID`) :
  c'est là que partent les runs planifiés.
- `catch_up` dit quoi faire des échéances manquées pendant un arrêt du planificateur : `none` (les
  sauter), `last` (lancer la plus récente, le défaut), `all` (les lancer toutes).
- Chaque run planifié reçoit la date qu'il traite dans `GRAAL_LOGICAL_DATE`.

Un job seul se planifie de la même façon, ou en une commande :
`graalctl jobs schedule <JOB_ID> "0 6 * * *"` (et `--clear` pour retirer la planification).

## 6. Être prévenu d'un échec

Les alertes se posent sur les jobs : `on_start`, `on_success`, `on_failure`, chacune une liste de
courriels et de webhooks.

```bash
JOB_QUALITY=$(graalctl jobs list --project "$PROJECT_ID" -o json \
  | jq -r '(.content? // .)[] | select(.name == "energy-quality") | .id')

cat > alerts.json <<'JSON'
[{ "op": "add", "path": "/notifications", "value": {
    "on_failure": [
      { "type": "mail", "to": "data-ops@example.com", "subject": "Pipeline énergie en échec" },
      { "type": "webhook", "url": "https://hooks.example.com/graal", "include_log_tail": true }
    ] } }]
JSON
graalctl jobs patch "$JOB_QUALITY" -f alerts.json -o json | jq '.notifications.on_failure'
```

La réponse de cette écriture contient, **une seule fois**, le secret de signature du webhook (`secret`).
Chaque alerte porte l'en-tête `X-Graal-Signature: t=<secondes>,v1=<hex>`, où `<hex>` est
HMAC-SHA256(secret, `t + "." + corps`), et `X-Graal-Delivery`, stable d'une nouvelle tentative à
l'autre. `include_log_tail` ajoute la fin du journal du run (30 lignes au plus) à l'alerte d'échec :
c'est désactivé par défaut, parce qu'un journal peut contenir des données.

Les livraisons d'alertes d'un job se relisent par `GET /jobs/{jobId}/notification-deliveries`.

## Variantes

- **Passer des paramètres au pipeline** : `"parameters": ["region=Bretagne"]` au lancement
  d'un run de workflow ; chaque étape les reçoit dans `GRAAL_WORKFLOW_PARAMETERS` (objet JSON). Jamais
  un secret.
- **Une étape par élément d'une liste** : `"for_each": "[\"Bretagne\", \"Normandie\"]"` et
  `"max_parallel": 2` ; chaque élément lit `{{ item }}`.
- **Une validation humaine avant de publier** : une étape `approval` (`message`, `approvers`) attend la
  décision d'une personne ; `forbid_self_approval` impose quatre yeux.
- **Deux étapes qui ne doivent jamais tourner ensemble** : donnez-leur le même `lock`.
- **Tout décrire dans Terraform** : voir [Automatiser par la CLI et Terraform](/docs/data-platform/guides/automate-cli-terraform).

## Pièges

| Symptôme                                              | Cause                                                                                   |
| ----------------------------------------------------- | --------------------------------------------------------------------------------------- |
| `400 WORKFLOW_INVALID` en posant la planification     | Pas d'`infrastructure_id` (ni de `device_id`) dans le `schedule` cron                  |
| Une étape reste « ignorée »                            | Une de ses dépendances a échoué et sa règle est `all_success`                           |
| Le run d'étape réussit mais l'étape échoue             | Sa `success_condition` est fausse, ou lit un résultat absent ; le message le dit       |
| Aucun courriel reçu                                   | L'alerte est sur un autre job que celui qui échoue ; relisez les livraisons du job     |
| Les étapes ne lisent pas les tables                   | L'identité du workflow n'a pas `Catalog Contributor` (ou `Catalog Reader`) sur le locataire |

## Aller plus loin

- [Jobs et workflows](/docs/data-platform/jobs-and-workflows)
- [Déclencher sur un événement, rejouer le passé](/docs/data-platform/guides/event-triggers-and-backfills)
- [Comprendre un run en échec](/docs/data-platform/guides/debug-failed-run)
