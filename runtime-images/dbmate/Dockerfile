# SPDX-License-Identifier: Apache-2.0
# dbmate: runtime of the `dbmate` job type (ADR 0118): the SQL migrations come from a git repository, cloned by
# the run's `git-clone` init container (the platform's dlt image, the only one carrying git and the git
# password), then applied by `dbmate up`; a Python script of the repository ("after") may follow, with
# psycopg 3.
# No client image. Conventions: runtime-images/README.md. Smoke: smoke.sh.
FROM python:3.12-slim-trixie@sha256:f77ac9e44ae96ef2c90b8053ea08c31f8be030f824196b0ae4db6d462c84e51f

# tini: PID 1 (§6.4); curl: unseal init (§6.3). Debian 13 packages pinned as of 2026-11-14 (same versions
# as dlt).
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-3+b8 \
        curl=8.14.1-2+deb13u7 \
        ca-certificates=20250419+deb13u1 \
    && rm -rf /var/lib/apt/lists/*

# dbmate 2.37.0 (2026-11-14: client360's 2.27.0 embedded vulnerable Go 1.24.0 and grpc, 2 critical CVEs in the
# CI scan; 2.37.0 = Go 1.27.2, grpc 1.83.2): static binary of the version
# published by amacneil/dbmate, sha256 checked per architecture BEFORE any use.
ARG DBMATE_VERSION=2.37.0
ARG DBMATE_SHA256_AMD64=f855e99a0f0a81322014bf686b1cb820d2b4d8074e4eadafd64b851b80ecb15a
ARG DBMATE_SHA256_ARM64=42de2bf27989192b9ca8db4cfaa0a9d6b4aee154a03abef30239b7186b1baf82
RUN set -eu; \
    arch="$(dpkg --print-architecture)"; \
    case "$arch" in \
      amd64) sha="$DBMATE_SHA256_AMD64" ;; \
      arm64) sha="$DBMATE_SHA256_ARM64" ;; \
      *) echo "unsupported architecture: $arch" >&2; exit 1 ;; \
    esac; \
    curl -fsSL --retry 3 -o /usr/local/bin/dbmate \
      "https://github.com/amacneil/dbmate/releases/download/v${DBMATE_VERSION}/dbmate-linux-${arch}"; \
    echo "$sha  /usr/local/bin/dbmate" | sha256sum -c -; \
    chmod 0755 /usr/local/bin/dbmate; \
    /usr/local/bin/dbmate --version

# Complete lock file, sha256 verified, wheels only.
COPY requirements.lock /tmp/requirements.lock
# PyPI index: CI passes the platform cache; elsewhere, PyPI (see runtime-images/dbt).
ARG PIP_INDEX_URL=https://pypi.org/simple/
ARG PIP_DEFAULT_TIMEOUT=15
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

# Read-only rootfs: dbmate writes nothing but its schema (disabled by --no-dump-schema); the Python
# scripts write under /tmp. DBMATE_NO_DUMP_SCHEMA: even without the job's option, never pg_dump (absent).
ENV HOME=/home/graal \
    PYTHONUNBUFFERED=1 \
    PYTHONDONTWRITEBYTECODE=1 \
    PIP_NO_CACHE_DIR=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1 \
    DBMATE_NO_DUMP_SCHEMA=true
WORKDIR /workspace
USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "--"]
CMD ["dbmate", "--version"]
