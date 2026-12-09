---
title: Entraîner, enregistrer et servir un modèle
description: "Guide pas à pas : un entraînement tracé avec le client MLflow, une version au registre de modèles, un endpoint REST derrière votre SSO, une prédiction, puis le suivi de dérive."
---

**Objectif** : entraîner un modèle scikit-learn dans un job, garder ses paramètres et ses métriques
dans une expérience, en enregistrer une version au registre, la servir derrière un point d'accès
REST, l'interroger, puis surveiller sa dérive.

## Prérequis

- `graalctl` connecté, un projet (`PROJECT_ID`), une identité (`IDENTITY_ID`), une infrastructure
  (`INFRA_ID`) ;
- MLflow activé sur votre installation (sinon les opérations répondent `501 feature_disabled: mlflow`) ;
- l'identité doit pouvoir lire et écrire les expériences du projet : le rôle `Project Contributor`
  sur le projet suffit.

## 1. Le script d'entraînement

Dans un run, graal pose lui-même `MLFLOW_TRACKING_URI` (le suivi du projet) et
`MLFLOW_TRACKING_TOKEN` (un jeton valable le temps du run) : le client MLflow s'y branche sans
configuration.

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

L'image `python` contient déjà le client MLflow ; scikit-learn est installé au démarrage depuis
`requirements.txt`. Le journal commence par `Suivi MLflow : https://…/mlflow/<locataire>/<projet>` et
se termine par la ligne `RUN_ID …` : notez cet identifiant.

Dans la console, **ML → Expériences → diabete** compare les runs, leurs paramètres et leurs métriques.

## 2. Enregistrer une version au registre

```bash
MLFLOW_RUN_ID=<l'identifiant de la ligne RUN_ID>
MODEL_ID=$(graalctl api /models -k model \
  -d "{\"name\": \"diabete\", \"project_id\": \"$PROJECT_ID\"}" -o json | jq -r .id)
# → <PROJECT_ID>.diabete

VERSION=$(graalctl api /models/$MODEL_ID/versions -k modelversion \
  -d "{\"source\": \"runs:/$MLFLOW_RUN_ID/model\", \"run_id\": \"$MLFLOW_RUN_ID\"}" -o json | jq -r .id)
```

- un modèle appartient à **un** projet ; son identifiant est `<projet>.<nom>` ;
- une version ne se crée que depuis une source **du même projet** (`runs:/…`, `mlflow-artifacts:/…`,
  `models:/…`) ;
- l'`id` de la version est son numéro (`1`, `2`…).

Le client MLflow fait la même chose depuis le script : `mlflow.register_model("runs:/<run>/model", "diabete")`.

## 3. Servir la version derrière un endpoint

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

`type` est la saveur du modèle : `mlflow` pour un modèle journalisé par MLflow, `sklearn`,
`xgboost`, `lightgbm`, `tfserving` (un SavedModel TensorFlow) ou `torchserve` (une archive `.mar`).
L'endpoint démarre en arrière-plan et compte dans le quota `endpoints` du projet ; attendez le statut
`running`.

## 4. Demander une prédiction

```bash
cat > lignes.json <<'JSON'
{ "dataframe_split": {
    "columns": ["age","sex","bmi","bp","s1","s2","s3","s4","s5","s6"],
    "data": [[0.038, 0.050, 0.061, 0.021, -0.044, -0.034, -0.043, -0.002, 0.019, -0.017]] } }
JSON
graalctl api /projects/$PROJECT_ID/endpoints/$EP/proxy/infer -d @lignes.json
```

Réponse de la forme `{"predictions": [ … ]}`. Les formes `dataframe_records` et `instances` du
protocole de scoring de MLflow sont acceptées aussi. Un endpoint arrêté répond `503` ; une entrée
refusée, `400` avec le message du modèle.

L'appel passe par l'API, avec vos droits : un client du point d'accès s'authentifie comme pour tout
appel à l'API (jeton d'une application, voir [Sécuriser un projet](/docs/data-platform/guides/secure-project)).

## 5. Promouvoir, arrêter, remplacer

```bash
# passer la version en Production
graalctl api -X PATCH /models/$MODEL_ID/versions/$VERSION \
  -d '[{"op":"replace","path":"/stage","value":"Production"}]'

# arrêter l'endpoint sans le supprimer (0 réplique), puis le relancer
graalctl api -X PATCH /projects/$PROJECT_ID/endpoints/$EP -d '[{"op":"replace","path":"/replicas","value":0}]'
graalctl api -X PATCH /projects/$PROJECT_ID/endpoints/$EP -d '[{"op":"replace","path":"/replicas","value":1}]'
```

## 6. Surveiller la dérive

Les entrées servies (et les prédictions) se journalisent par `POST /endpoints/{endpointId}/samples`
(1 000 échantillons au plus par appel, chacun `{features, prediction?, timestamp?}`). La dérive compare
une fenêtre de référence (par défaut les 7 jours qui précèdent) à la fenêtre courante (par défaut les
dernières 24 heures) :

```bash
graalctl api /endpoints/$EP/drift
```

Pour chaque entrée et pour la prédiction : le PSI (stable sous 0,1, alerte sous 0,25, dérive
au-delà) et le test de Kolmogorov-Smirnov avec sa p-valeur.

## Depuis votre poste ou un notebook

Le client MLflow se branche sur le même suivi, avec votre jeton :

```bash
export MLFLOW_TRACKING_URI=https://app.example.com/mlflow/<locataire>/<projet>
export MLFLOW_TRACKING_TOKEN=<jeton>
mlflow experiments search
```

La façade MLflow sépare les projets : une expérience, un run ou un modèle d'un autre projet répond
comme s'il n'existait pas.

## Variantes

- **Entraîner dans un notebook** : un job `notebook` avec `options.experiment` range le notebook
  exécuté dans l'expérience ; le projet d'exemple
  [`demand-forecast`](https://github.com/graalsystems/examples/tree/main/projects/demand-forecast)
  enchaîne préparation, entraînement validé contre une référence naïve, et publication.
- **Sur GPU** : `"gpu": true` dans les options d'un job `pytorch`, `tensorflow` ou `xgboost`, avec un
  type d'instance qui porte au moins un GPU.
- **Par un agent** : `register_model_version`, `create_endpoint`, `predict`, `get_drift` (voir
  [Agents IA (MCP)](/docs/data-platform/mcp)).

## Pièges

| Symptôme                                                  | Cause                                                                                      |
| --------------------------------------------------------- | ------------------------------------------------------------------------------------------ |
| Pas de ligne `Suivi MLflow` dans le journal              | MLflow n'est pas activé, ou l'identité ne lit pas les expériences du projet               |
| `RESOURCE_DOES_NOT_EXIST` sur un run qui existe            | Le run appartient à un autre projet que celui de l'adresse de suivi                       |
| La version est refusée                                    | Sa `source` vient d'un autre projet                                                        |
| L'endpoint reste en démarrage                             | Quota `endpoints` atteint, ou type d'instance trop petit pour charger le modèle            |
| `ModuleNotFoundError: sklearn`                             | `requirements.txt` n'est pas dans `libraries` du job                                       |

## Aller plus loin

- [Machine learning](/docs/data-platform/ml)
- [Des notebooks partagés en équipe](/docs/data-platform/guides/team-notebooks)
- [API REST](/docs/data-platform/api)
