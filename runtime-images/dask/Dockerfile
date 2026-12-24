# SPDX-License-Identifier: Apache-2.0
# dask: runtime of the Dask jobs (docs/design/run-orchestrator.md §3.7). A single image
# for the three roles: local mode (`python3 -m graal_dask_run`, LocalCluster in the
# pod) and distributed mode (`dask scheduler`, `dask worker`, `Client()` driver that reads
# DASK_SCHEDULER_ADDRESS). bokeh serves the scheduler dashboard (8787).
# Conventions: runtime-images/README.md (FROM by digest, numeric USER 10001, tini
# as PID 1, curl, no secret). Smoke: smoke.sh.
FROM python:3.12-slim-trixie@sha256:f77ac9e44ae96ef2c90b8053ea08c31f8be030f824196b0ae4db6d462c84e51f

# tini: PID 1 (§6.4, path /usr/bin/tini expected by the template); curl: unseal init
# and s3-credentials script (§6.3). Debian 13 packages pinned as of 2026-09-28.
# libgomp1 (2026-11-04): the OpenMP runtime that LightGBM loads (and XGBoost in multi-thread).
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-3+b8 \
        curl=8.14.1-2+deb13u7 \
        libgomp1=14.2.0-19 \
    && rm -rf /var/lib/apt/lists/*

# Python dependencies: complete (transitive) lock, each file checked by its
# sha256 (--require-hashes), wheels only (--only-binary: no build that
# would pull unverified build dependencies).
# pyiceberg (lot 0 of the catalog, 2026-10-19): `graal.read_table_dask("t")`, each worker reads its files
# through pyiceberg's FileIO, remote S3 signing. Same fix of the remote signature as the
# python and spark-py images (race between threads, 403 `anonymous` on the second append;
# patch_pyiceberg_signer.py), proven at build by test_signer_race.py; the build fails if pyiceberg changes
# version.
COPY requirements.lock /tmp/requirements.lock
# PyPI index: CI (the catalog's `kaniko-build`) passes the platform cache (Artifact
# Keeper on build); elsewhere, PyPI. The files served are those of PyPI: --require-hashes holds.
ARG PIP_INDEX_URL=https://pypi.org/simple/
# Client timeout: CI passes 300 s — a silent
# upstream gets the stale index of the cache served in ~30 s. Defaults = those of pip and uv.
ARG PIP_DEFAULT_TIMEOUT=15
ARG UV_HTTP_TIMEOUT=30
COPY patch_pyiceberg_signer.py test_signer_race.py /tmp/
RUN pip install --no-cache-dir --root-user-action=ignore --no-deps --require-hashes \
        --only-binary=:all: -r /tmp/requirements.lock \
    && pip check \
    && python3 /tmp/patch_pyiceberg_signer.py \
    && python3 /tmp/test_signer_race.py \
    && rm /tmp/requirements.lock /tmp/patch_pyiceberg_signer.py /tmp/test_signer_race.py

# OpenShift (arbitrary UID, GID 0): writable paths as 10001:0, g=u (register F9.5, 2026-10-10).
RUN groupadd -g 10001 graal \
    && useradd -u 10001 -g 10001 -d /home/graal -m -s /bin/bash graal \
    && mkdir -p /workspace \
    && chown -R 10001:0 /workspace /home/graal \
    && chmod -R g=u /workspace /home/graal

ENV HOME=/home/graal \
    PYTHONUNBUFFERED=1 \
    PYTHONDONTWRITEBYTECODE=1 \
    PIP_NO_CACHE_DIR=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1
WORKDIR /workspace
USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "--"]
CMD ["python3"]
