# SPDX-License-Identifier: Apache-2.0
# dbt: runtime of the dbt jobs (docs/design/run-orchestrator.md §3.6): dbt-core +
# trino adapters (the chart's Trino, `method: jwt`) and postgres. The run launches
# `dbt <command> --profiles-dir /opt/graal/run --target …` on the project placed by
# `fetch`; profiles.yml comes from the run's ConfigMap, never from the image.
# Conventions: runtime-images/README.md. Smoke: smoke.sh.
FROM python:3.12-slim-trixie@sha256:f77ac9e44ae96ef2c90b8053ea08c31f8be030f824196b0ae4db6d462c84e51f

# tini: PID 1 (§6.4); curl: unseal init (§6.3) and POST of run_results.json as an
# artifact (§3.6). Debian 13 packages pinned as of 2026-09-28.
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
    && [ "$(cat /tmp/pip-check)" = "trino 0.340.0 requires orjson, which is not installed." ] \
    && python -c 'import trino.client as c; assert c.json.__name__ == "json"' \
    && rm /tmp/pip-check \
    && rm /tmp/requirements.lock

# OpenShift (arbitrary UID, GID 0): writable paths as 10001:0, g=u (register F9.5, 2026-10-10).
RUN groupadd -g 10001 graal \
    && useradd -u 10001 -g 10001 -d /home/graal -m -s /bin/bash graal \
    && mkdir -p /workspace \
    && chown -R 10001:0 /workspace /home/graal \
    && chmod -R g=u /workspace /home/graal

# DBT_SEND_ANONYMOUS_USAGE_STATS=False: no outbound telemetry, and no writing
# of .user.yml into the --profiles-dir (mounted read only from the ConfigMap).
# DBT_VERSION_CHECK=False: no call to PyPI for "latest" (the pod has no egress,
# profile P0: the call would only wait for its timeout).
ENV HOME=/home/graal \
    PYTHONUNBUFFERED=1 \
    PYTHONDONTWRITEBYTECODE=1 \
    PIP_NO_CACHE_DIR=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1 \
    DBT_SEND_ANONYMOUS_USAGE_STATS=False \
    DBT_VERSION_CHECK=False
WORKDIR /workspace
USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "--"]
CMD ["dbt", "--version"]
