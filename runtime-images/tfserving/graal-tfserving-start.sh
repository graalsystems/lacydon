#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Starts TF Serving for a model (run-orchestrator.md §4.3):
#   REST : 0.0.0.0:$TFS_REST_PORT (8080) — TF Serving cannot bind to an address;
#   gRPC : no TCP port (--port=0), UNIX socket /tmp/tfserving-grpc.sock;
#   model: $MODEL_BASE_PATH/$MODEL_NAME (subdirectories numbered by version).
# The arguments are appended to the command line (e.g. --model_config_file=…).
set -euo pipefail

exec tensorflow_model_server \
  --port=0 \
  --grpc_socket_path=/tmp/tfserving-grpc.sock \
  --rest_api_port="${TFS_REST_PORT:-8080}" \
  --model_name="${MODEL_NAME}" \
  --model_base_path="${MODEL_BASE_PATH}/${MODEL_NAME}" \
  "$@"
