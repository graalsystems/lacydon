---
title: Machine learning
description: Suivi d'expériences et registre de modèles compatibles avec le client MLflow, modèles servis en REST, suivi de dérive.
---

## Expériences

Une expérience regroupe les runs d'entraînement d'un même sujet : paramètres, métriques et
artefacts, tracés dans le temps. C'est la trace que réclament les discussions de conformité sur
l'IA, et c'est aussi ce qui permet de répondre à « pourquoi ce modèle-là ? » six mois plus tard.

## Registre de modèles

Le registre conserve les versions d'un modèle et leur provenance : de quelle expérience, de quel
run, avec quels artefacts. Sans registre, une expérience n'a pas de suite.

## Compatible avec le client MLflow

Le suivi d'expériences est **compatible avec le client MLflow** : vous pointez le client vers
graal Data Platform, et vos scripts tracent leurs runs comme avant. La façade est servie sous `/mlflow`,
**sur le même hôte** que la console et l'API ; elle implémente un sous-ensemble de l'API REST 2.0
de MLflow, celui du suivi d'expériences et du registre.

L'adresse de suivi d'un projet est `https://<console>/mlflow/<locataire>/<projet>`. Dans un run,
graal pose lui-même `MLFLOW_TRACKING_URI` et `MLFLOW_TRACKING_TOKEN` (un jeton valable le temps du
run) ; depuis votre poste :

```bash
export MLFLOW_TRACKING_URI=https://app.example.com/mlflow/<locataire>/<projet>
export MLFLOW_TRACKING_TOKEN=<jeton>
```

```python
import mlflow
mlflow.set_experiment("diabete")
with mlflow.start_run():
    mlflow.log_param("max_depth", 6)
    mlflow.log_metric("mae", 41.2)
```

Les projets sont séparés : une expérience, un run ou un modèle d'un autre projet répond comme s'il
n'existait pas. Un modèle enregistré appartient à un projet, et son identifiant est
`<projet>.<nom>`.

## Entraîner

Un entraînement s'écrit dans un job Python ou Spark, ou dans un notebook, sur le type d'instance
choisi — GPU compris. Le client MLflow trace le run, et le modèle entre au registre.

## Servir et surveiller

Un modèle du registre se sert en **point d'accès REST**, derrière votre SSO, et son comportement se
suit dans le temps (dérive des entrées et des prédictions). La page
[Machine learning](/platform/ml) du site présente le parcours complet, et la page
[IA générative](/platform/generative-ai) la passerelle LLM et le RAG.

```bash
# servir la version 1 du modèle « diabete » du projet, puis l'interroger
curl -s -X POST "$GRAAL_API/projects/$PROJECT_ID/endpoints" \
  -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT" \
  -H 'Content-Type: application/vnd.graal.systems.v1.endpoint+json' \
  -d "{\"name\":\"diabete\",\"type\":\"mlflow\",\"model_id\":\"$PROJECT_ID.diabete\",\"model_version\":\"1\",\"infrastructure_id\":\"$INFRA_ID\"}"

curl -s -X POST "$GRAAL_API/projects/$PROJECT_ID/endpoints/$ENDPOINT_ID/proxy/infer" \
  -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT" -H 'Content-Type: application/json' \
  -d '{"dataframe_split":{"columns":["age","bmi"],"data":[[0.04,0.06]]}}'
```

Le parcours complet — entraînement, enregistrement d'une version, endpoint, prédiction, dérive — est
dans le guide [Entraîner, enregistrer et servir un modèle](/docs/data-platform/guides/train-and-serve-model).

## Pour aller plus loin

- [Entraîner, enregistrer et servir un modèle](/docs/data-platform/guides/train-and-serve-model) — le guide pas à pas
- [Des notebooks partagés en équipe](/docs/data-platform/guides/team-notebooks)
- [Vue d'ensemble des capacités](/docs/data-platform/scope)
- [Jobs et workflows](/docs/data-platform/jobs-and-workflows)
- [Espaces de travail](/docs/data-platform/workspaces)
