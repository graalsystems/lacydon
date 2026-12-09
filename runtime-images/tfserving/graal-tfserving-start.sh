#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Démarre TF Serving pour un modèle (orchestrateur-runs.md §4.3) :
#   REST  : 0.0.0.0:$TFS_REST_PORT (8080) — TF Serving ne sait pas se lier à une adresse ;
#   gRPC  : pas de port TCP (--port=0), socket UNIX /tmp/tfserving-grpc.sock ;
#   modèle: $MODEL_BASE_PATH/$MODEL_NAME (sous-répertoires numérotés par version).
# Les arguments sont ajoutés à la ligne de commande (ex. --model_config_file=…).
set -euo pipefail

exec tensorflow_model_server \
  --port=0 \
  --grpc_socket_path=/tmp/tfserving-grpc.sock \
  --rest_api_port="${TFS_REST_PORT:-8080}" \
  --model_name="${MODEL_NAME}" \
  --model_base_path="${MODEL_BASE_PATH}/${MODEL_NAME}" \
  "$@"
