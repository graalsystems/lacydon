#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Startup of the graal MLflow server. Launched by tini (PID 1), it REPLACES its process
# with `mlflow server` (exec): SIGTERM reaches the server, the exit code is the server’s.
set -eu

: "${MLFLOW_BACKEND_STORE_URI:?MLFLOW_BACKEND_STORE_URI required (postgresql://<user>@<host>:5432/mlflow?sslmode=…, WITHOUT a password, which goes in PGPASSWORD)}"
: "${MLFLOW_ARTIFACTS_DESTINATION:?MLFLOW_ARTIFACTS_DESTINATION required (s3://<bucket>/artifacts)}"

mkdir -p "${MPLCONFIGDIR:-/tmp/matplotlib}"

# Schema migrations. An EMPTY database is initialized by the server itself
# (SqlAlchemyStore creates the tables and sets the alembic revision); `mlflow db upgrade` on
# an empty database would fail, its first migration assuming the tables exist. A database
# ALREADY initialized by an older version, on the other hand, is never migrated by the server:
# it refuses to start ("out-of-date database schema"). Hence: migrate only if the
# `alembic_version` table exists. MLFLOW_DB_UPGRADE=false disables this step.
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
    echo "graal-mlflow: existing database, mlflow db upgrade"
    mlflow db upgrade "$MLFLOW_BACKEND_STORE_URI"
  else
    echo "graal-mlflow: empty database, the server initializes it"
  fi
fi

set -- mlflow server \
  --backend-store-uri "$MLFLOW_BACKEND_STORE_URI" \
  --artifacts-destination "$MLFLOW_ARTIFACTS_DESTINATION" \
  --serve-artifacts \
  --host "${MLFLOW_HOST:-0.0.0.0}" \
  --port "${MLFLOW_PORT:-5000}" \
  --workers "${MLFLOW_WORKERS:-2}"

# Hosts accepted by MLflow’s security middleware (Host header): MLflow reads
# MLFLOW_SERVER_ALLOWED_HOSTS itself. The chart puts there the name of the internal Service that graal-api targets.

exec "$@"
