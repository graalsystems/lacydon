---
title: Machine learning
description: Experiment tracking and model registry compatible with the MLflow client, models served over REST, drift monitoring.
---

## Experiments

An experiment groups the training runs of one subject: parameters, metrics and artefacts, tracked
over time. That is the trace AI compliance discussions ask for, and it is also what lets you answer
"why this model?" six months later.

## Model registry

The registry keeps the versions of a model and their provenance: from which experiment, which run,
with which artefacts. Without a registry, an experiment has no follow-up.

## Compatible with the MLflow client

Experiment tracking is **compatible with the MLflow client**: you point the client at graal Data
Platform, and your scripts track their runs as before. The facade is served under `/mlflow`, **on
the same host** as the console and the API; it implements a subset of MLflow's REST API 2.0, the one
covering experiment tracking and the registry.

A project's tracking address is `https://<console>/mlflow/<tenant>/<project>`. In a run, graal sets
`MLFLOW_TRACKING_URI` and `MLFLOW_TRACKING_TOKEN` (a token valid for the run's lifetime) itself; from
your workstation:

```bash
export MLFLOW_TRACKING_URI=https://app.example.com/mlflow/<tenant>/<project>
export MLFLOW_TRACKING_TOKEN=<token>
```

```python
import mlflow
mlflow.set_experiment("diabete")
with mlflow.start_run():
    mlflow.log_param("max_depth", 6)
    mlflow.log_metric("mae", 41.2)
```

Projects are kept apart: an experiment, a run or a model of another project answers as if it did not
exist. A registered model belongs to one project, and its id is `<project>.<name>`.

## Training

A training is written in a Python or Spark job, or in a notebook, on the chosen instance type —
GPUs included. The MLflow client tracks the run, and the model enters the registry.

## Serving and monitoring

A model from the registry is served as a **REST endpoint**, behind your SSO, and its behaviour is
followed over time (drift of inputs and predictions). The site's
[Machine learning](/en/platform/ml) page presents the full journey, and the
[Generative AI](/en/platform/generative-ai) page the LLM gateway and RAG.

```bash
# serve version 1 of the project's "diabete" model, then query it
curl -s -X POST "$GRAAL_API/projects/$PROJECT_ID/endpoints" \
  -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT" \
  -H 'Content-Type: application/vnd.graal.systems.v1.endpoint+json' \
  -d "{\"name\":\"diabete\",\"type\":\"mlflow\",\"model_id\":\"$PROJECT_ID.diabete\",\"model_version\":\"1\",\"infrastructure_id\":\"$INFRA_ID\"}"

curl -s -X POST "$GRAAL_API/projects/$PROJECT_ID/endpoints/$ENDPOINT_ID/proxy/infer" \
  -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT" -H 'Content-Type: application/json' \
  -d '{"dataframe_split":{"columns":["age","bmi"],"data":[[0.04,0.06]]}}'
```

The full journey — training, registering a version, endpoint, prediction, drift — is in the guide
[Train, register and serve a model](/en/docs/data-platform/guides/train-and-serve-model).

## Go further

- [Train, register and serve a model](/en/docs/data-platform/guides/train-and-serve-model) — the step-by-step guide
- [Team notebooks](/en/docs/data-platform/guides/team-notebooks)
- [Capabilities overview](/en/docs/data-platform/scope)
- [Jobs and workflows](/en/docs/data-platform/jobs-and-workflows)
- [Workspaces](/en/docs/data-platform/workspaces)
