# SPDX-License-Identifier: Apache-2.0
# airflow: runtime of the Airflow jobs (docs/design/run-orchestrator.md §3.16):
# runs a DAG INSIDE the process (`dag.test()` / `airflow dags test`), SQLite database
# in /tmp, no web server, no scheduler, no distributed executor. Airflow 3 +
# common-sql, trino, amazon providers, resolved under the official constraints
# file (see requirements.in). No apache/airflow image: uid 50000/gid 0,
# dumb-init, and everything needed for the servers, useless here.
# Conventions: runtime-images/README.md. Smoke: smoke.sh.
FROM python:3.12-slim-trixie@sha256:f77ac9e44ae96ef2c90b8053ea08c31f8be030f824196b0ae4db6d462c84e51f

# tini: PID 1 (§6.4); curl: unseal init (§6.3). Debian 13 packages pinned as of 2026-09-28.
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-3+b8 \
        curl=8.14.1-2+deb13u7 \
    && rm -rf /var/lib/apt/lists/*

# Complete lock file, sha256 verified, wheels only.
COPY requirements.lock /tmp/requirements.lock
# PyPI index: CI (the catalog's `kaniko-build`) passes the platform cache (Artifact
# Keeper on build); elsewhere, PyPI. The files served are those of PyPI: --require-hashes holds.
ARG PIP_INDEX_URL=https://pypi.org/simple/
# Client timeout: CI passes 300 s — a silent
# upstream gets the stale index of the cache served in ~30 s. Defaults = those of pip and uv.
ARG PIP_DEFAULT_TIMEOUT=15
ARG UV_HTTP_TIMEOUT=30
RUN pip install --no-cache-dir --root-user-action=ignore --no-deps --require-hashes \
        --only-binary=:all: -r /tmp/requirements.lock \
    && { pip check > /tmp/pip-check || true; } && cat /tmp/pip-check \
    && [ "$(cat /tmp/pip-check)" = "trino 0.339.0 requires orjson, which is not installed." ] \
    && python -c 'import trino.client as c; assert c.json.__name__ == "json"' \
    && rm /tmp/pip-check \
    && rm /tmp/requirements.lock

# OpenShift (arbitrary UID, GID 0): writable paths as 10001:0, g=u (register F9.5, 2026-10-10).
RUN groupadd -g 10001 graal \
    && useradd -u 10001 -g 10001 -d /home/graal -m -s /bin/bash graal \
    && mkdir -p /workspace \
    && chown -R 10001:0 /workspace /home/graal \
    && chmod -R g=u /workspace /home/graal

# Values of record §3.16 set by default in the image (the run entrypoint can set them
# again): AIRFLOW_HOME and the SQLite database in /tmp, DAGs read from /workspace/files/dags,
# no examples. Connections arrive through the unseal (AIRFLOW_CONN_<ID>).
ENV HOME=/home/graal \
    PYTHONUNBUFFERED=1 \
    PYTHONDONTWRITEBYTECODE=1 \
    PIP_NO_CACHE_DIR=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1 \
    AIRFLOW_HOME=/tmp/airflow \
    AIRFLOW__CORE__DAGS_FOLDER=/workspace/files/dags \
    AIRFLOW__CORE__LOAD_EXAMPLES=False
WORKDIR /workspace
USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "--"]
CMD ["airflow", "version"]
