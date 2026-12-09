---
title: Train, register and serve a model
description: "Step-by-step guide: a training run tracked with the MLflow client, a version in the model registry, a REST endpoint behind your SSO, a prediction, then drift monitoring."
---

**Goal**: train a scikit-learn model in a job, keep its parameters and metrics in an experiment,
register a version of it in the registry, serve it behind a REST endpoint, query it, then monitor
its drift.

## Prerequisites

- `graalctl` connected, a project (`PROJECT_ID`), an identity (`IDENTITY_ID`), an infrastructure
  (`INFRA_ID`);
- MLflow enabled on your installation (otherwise the operations answer `501 feature_disabled: mlflow`);
- the identity must be able to read and write the project's experiments: the `Project Contributor`
  role on the project is enough.

## 1. The training script

In a run, graal itself sets `MLFLOW_TRACKING_URI` (the project's tracking) and
`MLFLOW_TRACKING_TOKEN` (a token valid for the duration of the run): the MLflow client connects to it
without configuration.

```python
# entrainer.py
import os
import mlflow
import mlflow.sklearn
import pandas as pd
from sklearn.datasets import load_diabetes
from sklearn.ensemble import RandomForestRegressor
from sklearn.metrics import mean_absolute_error
from sklearn.model_selection import train_test_split

X, y = load_diabetes(return_X_y=True, as_frame=True)
X_train, X_test, y_train, y_test = train_test_split(X, y, random_state=0)

mlflow.set_experiment("diabete")
with mlflow.start_run(run_name="random-forest") as run:
    params = {"n_estimators": 200, "max_depth": 6}
    model = RandomForestRegressor(random_state=0, **params).fit(X_train, y_train)
    mlflow.log_params(params)
    mlflow.log_metric("mae", mean_absolute_error(y_test, model.predict(X_test)))
    mlflow.sklearn.log_model(model, "model", input_example=X_test.head(3))
    print("RUN_ID", run.info.run_id)
```

```bash
echo "scikit-learn==1.9.1" > requirements.txt
SCRIPT_KEY=$(graalctl libraries upload entrainer.py)
REQ_KEY=$(graalctl libraries upload requirements.txt)

cat > job.json <<JSON
{
  "name": "entrainer-diabete",
  "identity_id": "$IDENTITY_ID",
  "timeout_seconds": 1800,
  "max_retries": 0,
  "libraries": [
    { "type": "file", "key": "$SCRIPT_KEY" },
    { "type": "file", "key": "$REQ_KEY" }
  ],
  "options": { "type": "python", "file": "entrainer.py", "instance_type": "Standard_Development_D1_v1" }
}
JSON
JOB_ID=$(graalctl jobs create --project "$PROJECT_ID" -f job.json -o id)
graalctl jobs run "$JOB_ID" --follow
```

The `python` image already contains the MLflow client; scikit-learn is installed at startup from
`requirements.txt`. The log starts with `Suivi MLflow : https://…/mlflow/<locataire>/<projet>` and
ends with the `RUN_ID …` line: note that ID.

In the console, **ML → Experiments → diabete** compares the runs, their parameters and their metrics.

## 2. Register a version in the registry

```bash
MLFLOW_RUN_ID=<the ID from the RUN_ID line>
MODEL_ID=$(graalctl api /models -k model \
  -d "{\"name\": \"diabete\", \"project_id\": \"$PROJECT_ID\"}" -o json | jq -r .id)
# → <PROJECT_ID>.diabete

VERSION=$(graalctl api /models/$MODEL_ID/versions -k modelversion \
  -d "{\"source\": \"runs:/$MLFLOW_RUN_ID/model\", \"run_id\": \"$MLFLOW_RUN_ID\"}" -o json | jq -r .id)
```

- a model belongs to **one** project; its ID is `<projet>.<nom>`;
- a version can only be created from a source **in the same project** (`runs:/…`,
  `mlflow-artifacts:/…`, `models:/…`);
- the version's `id` is its number (`1`, `2`…).

The MLflow client does the same from the script: `mlflow.register_model("runs:/<run>/model", "diabete")`.

## 3. Serve the version behind an endpoint

```bash
cat > endpoint.json <<JSON
{
  "name": "diabete",
  "type": "mlflow",
  "model_id": "$MODEL_ID",
  "model_version": "$VERSION",
  "replicas": 1,
  "instance_type": "Standard_Development_D1_v1",
  "infrastructure_id": "$INFRA_ID"
}
JSON
EP=$(graalctl api /projects/$PROJECT_ID/endpoints -k endpoint -d @endpoint.json -o json | jq -r .id)
graalctl api /projects/$PROJECT_ID/endpoints/$EP -o json | jq '{status, public_url}'
```

`type` is the model's flavour: `mlflow` for a model logged by MLflow, `sklearn`, `xgboost`,
`lightgbm`, `tfserving` (a TensorFlow SavedModel) or `torchserve` (a `.mar` archive). The endpoint
starts in the background and counts against the project's `endpoints` quota; wait for the `running`
status.

## 4. Request a prediction

```bash
cat > lignes.json <<'JSON'
{ "dataframe_split": {
    "columns": ["age","sex","bmi","bp","s1","s2","s3","s4","s5","s6"],
    "data": [[0.038, 0.050, 0.061, 0.021, -0.044, -0.034, -0.043, -0.002, 0.019, -0.017]] } }
JSON
graalctl api /projects/$PROJECT_ID/endpoints/$EP/proxy/infer -d @lignes.json
```

The response has the form `{"predictions": [ … ]}`. The `dataframe_records` and `instances` forms of
MLflow's scoring protocol are accepted too. A stopped endpoint answers `503`; a refused input, `400`
with the model's message.

The call goes through the API, with your rights: an endpoint client authenticates as for any API
call (an application's token, see [Secure a project](/en/docs/data-platform/guides/secure-project)).

## 5. Promote, stop, replace

```bash
# move the version to Production
graalctl api -X PATCH /models/$MODEL_ID/versions/$VERSION \
  -d '[{"op":"replace","path":"/stage","value":"Production"}]'

# stop the endpoint without deleting it (0 replicas), then restart it
graalctl api -X PATCH /projects/$PROJECT_ID/endpoints/$EP -d '[{"op":"replace","path":"/replicas","value":0}]'
graalctl api -X PATCH /projects/$PROJECT_ID/endpoints/$EP -d '[{"op":"replace","path":"/replicas","value":1}]'
```

## 6. Monitor drift

Served inputs (and predictions) are logged through `POST /endpoints/{endpointId}/samples` (1,000
samples at most per call, each `{features, prediction?, timestamp?}`). Drift compares a reference
window (by default the preceding 7 days) with the current window (by default the last 24 hours):

```bash
graalctl api /endpoints/$EP/drift
```

For each input and for the prediction: the PSI (stable below 0.1, warning below 0.25, drift beyond)
and the Kolmogorov-Smirnov test with its p-value.

## From your machine or a notebook

The MLflow client connects to the same tracking, with your token:

```bash
export MLFLOW_TRACKING_URI=https://app.example.com/mlflow/<tenant>/<project>
export MLFLOW_TRACKING_TOKEN=<token>
mlflow experiments search
```

The MLflow facade separates projects: an experiment, a run or a model from another project answers
as if it did not exist.

## Variants

- **Train in a notebook**: a `notebook` job with `options.experiment` stores the executed notebook in
  the experiment; the example project
  [`demand-forecast`](https://github.com/graalsystems/examples/tree/main/projects/demand-forecast)
  chains preparation, training validated against a naive baseline, and publication.
- **On GPU**: `"gpu": true` in the options of a `pytorch`, `tensorflow` or `xgboost` job, with an
  instance type that carries at least one GPU.
- **Through an agent**: `register_model_version`, `create_endpoint`, `predict`, `get_drift` (see
  [AI agents (MCP)](/en/docs/data-platform/mcp)).

## Pitfalls

| Symptom                                                   | Cause                                                                                      |
| --------------------------------------------------------- | ------------------------------------------------------------------------------------------ |
| No `Suivi MLflow` line in the log                         | MLflow is not enabled, or the identity cannot read the project's experiments               |
| `RESOURCE_DOES_NOT_EXIST` on a run that exists            | The run belongs to a project other than the one in the tracking address                    |
| The version is refused                                    | Its `source` comes from another project                                                    |
| The endpoint stays in starting                            | `endpoints` quota reached, or instance type too small to load the model                    |
| `ModuleNotFoundError: sklearn`                            | `requirements.txt` is not in the job's `libraries`                                         |

## Going further

- [Machine learning](/en/docs/data-platform/ml)
- [Notebooks shared by a team](/en/docs/data-platform/guides/team-notebooks)
- [REST API](/en/docs/data-platform/api)
