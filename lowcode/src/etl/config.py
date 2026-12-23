# SPDX-License-Identifier: Apache-2.0
"""Configuration of the low-code engine.

The service is stateless and secretless: the configuration is limited to the
HTTP server and the logs. Everything is read from the environment (ConfigMap in
cluster, `.env` locally — see `.env.example`).
"""

import os

_PACKAGE_DIR = os.path.dirname(__file__)

#: Logging configuration file (`logging.config.fileConfig` format).
LOG_CONFIG = os.getenv("LOG_CONFIG", os.path.join(_PACKAGE_DIR, "logging.conf"))

#: Listening port. The `deploy/graal` chart injects `PORT` through the ConfigMap.
PORT = int(os.getenv("PORT", "8000"))

#: Listening interface.
HOST = os.getenv("HOST", "0.0.0.0")  # noqa: S104 - service internal, ClusterIP

#: Number of uvicorn processes. 1 by default: the chart allocates 500m of CPU and the
#: service is stateless, scaling is done with `replicaCount`.
WORKERS = int(os.getenv("WORKERS", "1"))
