#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Démarrage du serveur MLflow de graal. Lancé par tini (PID 1), il REMPLACE son processus
# par `mlflow server` (exec) : SIGTERM arrive au serveur, le code de sortie est le sien.
set -eu

: "${MLFLOW_BACKEND_STORE_URI:?MLFLOW_BACKEND_STORE_URI requis (postgresql://<user>@<hôte>:5432/mlflow?sslmode=…, SANS mot de passe : PGPASSWORD)}"
: "${MLFLOW_ARTIFACTS_DESTINATION:?MLFLOW_ARTIFACTS_DESTINATION requis (s3://<bucket>/artifacts)}"

mkdir -p "${MPLCONFIGDIR:-/tmp/matplotlib}"

# Migrations du schéma. Une base VIDE est initialisée par le serveur lui-même
# (SqlAlchemyStore crée les tables et pose la révision alembic) ; `mlflow db upgrade` sur
# une base vide échouerait, sa première migration supposant les tables présentes. Une base
# DÉJÀ initialisée par une version plus ancienne, elle, n'est jamais migrée par le serveur :
# il refuse de démarrer (« out-of-date database schema »). D'où : migrer seulement si la
# table `alembic_version` existe. MLFLOW_DB_UPGRADE=false coupe le geste.
if [ "${MLFLOW_DB_UPGRADE:-true}" = "true" ]; then
  if python3 - <<'EOF'
import os, sys
import sqlalchemy as sa
engine = sa.create_engine(os.environ["MLFLOW_BACKEND_STORE_URI"])
with engine.connect() as c:
    present = sa.inspect(c).has_table("alembic_version")
sys.exit(0 if present else 1)
EOF
  then
    echo "graal-mlflow: base existante, mlflow db upgrade"
    mlflow db upgrade "$MLFLOW_BACKEND_STORE_URI"
  else
    echo "graal-mlflow: base vide, le serveur l'initialise"
  fi
fi

set -- mlflow server \
  --backend-store-uri "$MLFLOW_BACKEND_STORE_URI" \
  --artifacts-destination "$MLFLOW_ARTIFACTS_DESTINATION" \
  --serve-artifacts \
  --host "${MLFLOW_HOST:-0.0.0.0}" \
  --port "${MLFLOW_PORT:-5000}" \
  --workers "${MLFLOW_WORKERS:-2}"

# Hôtes admis par l'intergiciel de sécurité de MLflow (en-tête Host) : MLflow lit lui-même
# MLFLOW_SERVER_ALLOWED_HOSTS. Le chart y pose le nom du Service interne, que graal-api vise.

exec "$@"
