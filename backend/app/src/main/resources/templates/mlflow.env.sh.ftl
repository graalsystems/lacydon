<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- MLflow tracking of the project (ADR 0042 §2): dropped by the `pull-secrets-and-files` init container when
     the job identity reads the project's experiments. The `mlflow` client reads MLFLOW_TRACKING_URI (the
     /mlflow/<tenant>/<project> proxy of graal-api) and MLFLOW_TRACKING_TOKEN (the run token, valid
     as long as it runs). The token is never displayed. -->
if [ -f ${workspaceDir!"/workspace"}/secrets/mlflow.env ]; then
  . ${workspaceDir!"/workspace"}/secrets/mlflow.env
  echo "MLflow tracking: $MLFLOW_TRACKING_URI"
fi
