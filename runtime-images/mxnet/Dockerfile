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
# Python 3.8 has no image on Debian 13, and Debian 12 no longer fixes every flaw (CVE-2025-7458 of
# libsqlite3-0, CRITICAL, 2026-12-31): the interpreter of the last official image, built for an older glibc,
# is laid on the Debian 13 base of the python image, whose own interpreter is removed. With libexpat1, that base
# has every library Python 3.8 links to, and the build checks it. Left out: `nis` (Yellow Pages, gone from
# Python 3.13) and `tkinter`, which the slim image never had.
FROM python:3.8-slim-bookworm@sha256:1d52838af602b4b5a831beb13a0e4d073280665ea7be7f69ce2382f29c5a613f AS python38

FROM python:3.11-slim-trixie@sha256:460ebf263e489b10d56154d7e3f4380623a3dbbb28c1c71d49a0a9766864801d

# tini: PID 1 (§6.4); curl: unseal init (§6.3); libgomp1 and libquadmath0: required
# by libmxnet.so (the wheel bundles libopenblas and libgfortran.so.3, not these two;
# verified with ldd). Debian 13 packages pinned as of 2026-12-31.
# libbrotli1 1.1.0-2+deb13u1 (Debian security): CVE-2026-111497, CRITICAL (decoder overflow).
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-3+b8 \
        curl=8.14.1-2+deb13u7 \
        libbrotli1=1.1.0-2+deb13u1 \
        libexpat1=2.9.0-1~deb13u1 \
        libgomp1=14.2.0-19 \
        libquadmath0=14.2.0-19 \
    && rm -rf /var/lib/apt/lists/* /usr/local/bin/* /usr/local/lib/* /usr/local/include/*

COPY --from=python38 /usr/local/ /usr/local/
ENV PYTHON_VERSION=3.8.20
RUN ldconfig \
    && test "$(python3 -c 'import platform; print(platform.python_version())')" = "$PYTHON_VERSION" \
    && missing="$(find /usr/local -name '*.so*' -type f -exec ldd {} + | grep 'not found' | sort -u | grep -vE 'libnsl\.so\.2|libtirpc\.so\.3|libt(cl|k)8\.6\.so' || true)" \
    && { [ -z "$missing" ] || { echo "$missing" >&2; exit 1; }; }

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
