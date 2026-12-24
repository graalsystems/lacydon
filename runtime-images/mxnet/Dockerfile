# SPDX-License-Identifier: Apache-2.0
# mxnet — runtime of MXNet jobs (docs/design/run-orchestrator.md §3.12, D-O5).
#
# ⚠ FROZEN IMAGE, RETIRED PROJECT. Apache MXNet moved to the Apache Attic (2023): no
# more releases, no more fixes, security fixes included. 1.9.1 is the last
# published version; its tested wheels only support Python <= 3.8, and Python 3.8
# is itself end-of-life (October 2024). This image exists only to run
# legacy mxnet jobs; no new job should target it. See runtime-images/
# README.md (warning) and D-O5.
#
# ps-lite roles (scheduler, server, worker): same image, DMLC_ROLE set by
# the run’s entrypoint. Conventions: runtime-images/README.md. Smoke: smoke.sh.
FROM python:3.8-slim-bookworm@sha256:1d52838af602b4b5a831beb13a0e4d073280665ea7be7f69ce2382f29c5a613f

# tini: PID 1 (§6.4); curl: unseal init (§6.3); libgomp1 and libquadmath0: required
# by libmxnet.so (the wheel bundles libopenblas and libgfortran.so.3, not these two;
# verified with ldd). Debian 12 packages pinned as of 2026-09-28.
# The python:3.8 base is FROZEN (Debian 12.7, no more published images): its packages no longer get
# security fixes. Upgraded here to the current Debian version (2026-10-15), pinned:
# libgnutls30 (CVE-2026-33845 and CVE-2026-42010, CRITICAL, PipelineRun runtime-mxnet-svx2m);
# libssl3/openssl 3.0.14 -> 3.0.22, whose CVE-2026-31789 exception expires on 2026-10-16.
# libbrotli1 1.0.9-2+deb12u1 (Debian security): CVE-2026-111497, CRITICAL (decoder overflow);
# pinned on 2026-11-07, the .trivyignore.yaml exception expires on 2026-11-21.
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-1+b3 \
        curl=7.88.1-10+deb12u15 \
        libbrotli1=1.0.9-2+deb12u1 \
        libgomp1=12.2.0-14+deb12u1 \
        libquadmath0=12.2.0-14+deb12u1 \
        libgnutls30=3.7.9-2+deb12u7 \
        libssl3=3.0.22-1~deb12u2 \
        openssl=3.0.22-1~deb12u2 \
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
    && pip check \
    && rm /tmp/requirements.lock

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
