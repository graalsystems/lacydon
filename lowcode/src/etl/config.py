# SPDX-License-Identifier: Apache-2.0
"""Configuration du moteur low-code.

Le service est sans état et sans secret : la configuration se limite au
serveur HTTP et aux logs. Tout est lu dans l'environnement (ConfigMap en
cluster, `.env` en local — voir `.env.example`).
"""

import os

_PACKAGE_DIR = os.path.dirname(__file__)

#: Fichier de configuration du logging (format `logging.config.fileConfig`).
LOG_CONFIG = os.getenv("LOG_CONFIG", os.path.join(_PACKAGE_DIR, "logging.conf"))

#: Port d'écoute. Le chart `deploy/graal` injecte `PORT` par la ConfigMap.
PORT = int(os.getenv("PORT", "8000"))

#: Interface d'écoute.
HOST = os.getenv("HOST", "0.0.0.0")  # noqa: S104 - service interne, ClusterIP

#: Nombre de processus uvicorn. 1 par défaut : le chart alloue 500m de CPU et le
#: service est sans état, la montée en charge se fait par `replicaCount`.
WORKERS = int(os.getenv("WORKERS", "1"))
