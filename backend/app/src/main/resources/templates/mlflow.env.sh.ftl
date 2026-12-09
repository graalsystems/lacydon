<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Suivi MLflow du projet (ADR 0042 §2) : déposé par l'init-container `pull-secrets-and-files` quand
     l'identité du job lit les expériences du projet. Le client `mlflow` lit MLFLOW_TRACKING_URI (le
     proxy /mlflow/<locataire>/<projet> de graal-api) et MLFLOW_TRACKING_TOKEN (le jeton du run, valable
     tant qu'il tourne). Le jeton n'est jamais affiché. -->
if [ -f ${workspaceDir!"/workspace"}/secrets/mlflow.env ]; then
  . ${workspaceDir!"/workspace"}/secrets/mlflow.env
  echo "Suivi MLflow : $MLFLOW_TRACKING_URI"
fi
