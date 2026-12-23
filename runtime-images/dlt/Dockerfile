# SPDX-License-Identifier: Apache-2.0
# dlt: runtime of the `dlt` job type (ADR 0110): the code comes from a git repository, cloned by
# the run's `git-clone` init container (this same image, the only holder of GRAAL_GIT_PASSWORD), then
# launched by `python -m <module>` or `python <file>` with `PYTHONPATH` = the repository directory.
# No client image: the libraries of the common REST sources are here (requirements.in).
# Conventions: runtime-images/README.md. Smoke: smoke.sh.
FROM python:3.12-slim-trixie@sha256:f77ac9e44ae96ef2c90b8053ea08c31f8be030f824196b0ae4db6d462c84e51f

# tini: PID 1 (§6.4); curl: unseal init (§6.3); git: clone of the repository by the init container.
# Debian 13 packages pinned as of 2026-11-05.
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-3+b8 \
        curl=8.14.1-2+deb13u7 \
        git=1:2.47.3-0+deb13u1 \
        ca-certificates=20250419+deb13u1 \
    && rm -rf /var/lib/apt/lists/*

# Complete lock file, sha256 verified, wheels only.
COPY requirements.lock /tmp/requirements.lock
# PyPI index: CI passes the platform cache; elsewhere, PyPI (see runtime-images/dbt).
ARG PIP_INDEX_URL=https://pypi.org/simple/
ARG PIP_DEFAULT_TIMEOUT=15
ARG UV_HTTP_TIMEOUT=30
RUN pip install --no-cache-dir --root-user-action=ignore --no-deps --require-hashes \
        --only-binary=:all: -r /tmp/requirements.lock \
    && pip check \
    && rm /tmp/requirements.lock

# OpenShift (arbitrary UID, GID 0): writable paths as 10001:0, g=u (register F9.5).
RUN groupadd -g 10001 graal \
    && useradd -u 10001 -g 10001 -d /home/graal -m -s /bin/bash graal \
    && mkdir -p /workspace \
    && chown -R 10001:0 /workspace /home/graal \
    && chmod -R g=u /workspace /home/graal

# Read-only rootfs: dlt's local state (pipelines, load files) goes under /tmp.
# RUNTIME__DLTHUB_TELEMETRY=false: no outbound telemetry (the pod only has egress to its
# connections). GIT_TERMINAL_PROMPT=0: a clone without credentials fails instead of waiting.
ENV HOME=/home/graal \
    PYTHONUNBUFFERED=1 \
    PYTHONDONTWRITEBYTECODE=1 \
    PIP_NO_CACHE_DIR=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1 \
    DLT_DATA_DIR=/tmp/graal-dlt \
    RUNTIME__DLTHUB_TELEMETRY=false \
    GIT_TERMINAL_PROMPT=0
WORKDIR /workspace
USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "--"]
CMD ["python", "-c", "import dlt; print(dlt.__version__)"]
