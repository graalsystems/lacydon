# SPDX-License-Identifier: Apache-2.0
# python-ml — runtime of tensorflow, pytorch and xgboost jobs (docs/design/
# run-orchestrator.md §3.10, §3.11, §3.13; C16), CPU variant. Contents: TensorFlow,
# torch (CPU), xgboost, scikit-learn, LightGBM, MLflow — same versions as
# python-ml-gpu (see requirements.in). The resolver appends "-gpu" when the job
# asks for a GPU (§2.6). Conventions: runtime-images/README.md. Smoke: smoke.sh.
FROM python:3.12-slim-trixie@sha256:f77ac9e44ae96ef2c90b8053ea08c31f8be030f824196b0ae4db6d462c84e51f

# tini: PID 1 (§6.4); curl: unseal init (§6.3); libgomp1: OpenMP, required by the
# LightGBM and xgboost wheels. Debian 13 packages pinned as of 2026-09-28.
# libbrotli1 1.1.0-2+deb13u1 (Debian security): CVE-2026-111497, CRITICAL (decoder overflow);
# pinned on 2026-11-07, the .trivyignore.yaml exception expires on 2026-11-21.
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-3+b8 \
        curl=8.14.1-2+deb13u7 \
        libbrotli1=1.1.0-2+deb13u1 \
        libgomp1=14.2.0-19 \
    && rm -rf /var/lib/apt/lists/*

# Complete lock, sha256 verified, wheels only. torch+cpu comes from the PyTorch CPU
# index: the lock hash holds for both indexes (pip rejects any file whose
# sha256 is not listed, whichever index serves it).
COPY requirements.lock /tmp/requirements.lock
# PyPI index: CI (the catalog's `kaniko-build`) passes the platform cache (Artifact
# Keeper on build); elsewhere, PyPI. The files served are those of PyPI: --require-hashes holds.
ARG PIP_INDEX_URL=https://pypi.org/simple/
# Client timeout: CI passes 300 s — a silent
# upstream gets the stale index of the cache served in ~30 s. Defaults = those of pip and uv.
ARG PIP_DEFAULT_TIMEOUT=15
ARG UV_HTTP_TIMEOUT=30
# PyTorch index: the cache’s `pytorch-cpu` repository when PIP_INDEX_URL is the `pypi-org`
# repository of Artifact Keeper (CI), download.pytorch.org otherwise. Derived, not a 2nd build-arg: the
# catalog’s kaniko-build task only passes PIP_INDEX_URL. Same files, same sha256.
RUN set -e; \
    case "${PIP_INDEX_URL}" in \
        */pypi/pypi-org/simple/) torch_index="${PIP_INDEX_URL%pypi-org/simple/}pytorch-cpu/simple/" ;; \
        *) torch_index=https://download.pytorch.org/whl/cpu ;; \
    esac; \
    pip install --no-cache-dir --root-user-action=ignore --no-deps --require-hashes \
        --only-binary=:all: --extra-index-url "${torch_index}" \
        -r /tmp/requirements.lock \
    && pip check \
    && rm /tmp/requirements.lock

# OpenShift (arbitrary UID, GID 0): writable paths as 10001:0, g=u (register F9.5, 2026-10-10).
RUN groupadd -g 10001 graal \
    && useradd -u 10001 -g 10001 -d /home/graal -m -s /bin/bash graal \
    && mkdir -p /workspace \
    && chown -R 10001:0 /workspace /home/graal \
    && chmod -R g=u /workspace /home/graal

# TF_CPP_MIN_LOG_LEVEL=1: hides TensorFlow INFO messages (not WARNING or errors).
# MPLCONFIGDIR: matplotlib (pulled in by MLflow) writes its cache to /tmp, not to HOME
# (read-only root). GIT_PYTHON_REFRESH=quiet: MLflow bundles GitPython but
# the image has no git; without this, each run logs three warnings.
ENV HOME=/home/graal \
    PYTHONUNBUFFERED=1 \
    PYTHONDONTWRITEBYTECODE=1 \
    PIP_NO_CACHE_DIR=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1 \
    TF_CPP_MIN_LOG_LEVEL=1 \
    MPLCONFIGDIR=/tmp/matplotlib \
    GIT_PYTHON_REFRESH=quiet
WORKDIR /workspace
# The human-readable version of the image. CI publishes SHA tags only
# (registry.example.com/graal-runtime/<name>:<commit SHA>): this is where to read it.
LABEL org.opencontainers.image.version="2026-09-28" \
      org.opencontainers.image.title="graal python-ml (CPU)" \
      org.opencontainers.image.source="https://github.com/graalsystems/lacydon"

USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "--"]
CMD ["python3"]
