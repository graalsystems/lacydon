# SPDX-License-Identifier: Apache-2.0
# python — runtime of Python jobs (`python` type, and `lowcode` in pandas mode;
# run-orchestrator.md §3.1, §3.27). Replaces graalsystems/python:3.9-release-2.
# Additions: pyiceberg (ADR 0020) and the pinned MLflow client (requirements.in),
# tini as PID 1 (/usr/bin/tini, §6.4) and curl (`unseal` init, `s3-credentials`
# script, §6.3). The run entrypoint is NOT in the image: it comes from
# the `r-<key>-run` ConfigMap (§3.1).
#
# pip at run time, without root, in both pod modes:
# - writable rootfs (today’s pod, legacy run.sh): site-packages and
#   /usr/local/bin belong to 10001, a bare `pip3 install` works;
# - readOnlyRootFilesystem: `pip3 install --user …` writes to $HOME/.local, already
#   on sys.path (user site) and on PATH (bin). No PIP_USER=1 imposed:
#   it would break any `pip install` in a venv created by the user.
FROM python:3.11-slim-bookworm@sha256:a36c24f9cbdf4fd0f52d67f0823eeac19c2028c637cecc392d97f980d4fec56b

# Pinned Debian 12 packages (read on 2026-09-28 on this digest).
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-1+b3 \
        curl=7.88.1-10+deb12u15 \
    && rm -rf /var/lib/apt/lists/*

# Python dependencies: complete lock (transitive, pip included), each file verified
# by its sha256 (--require-hashes), wheels only (--only-binary: no
# build that would pull unverified build dependencies), --no-deps: nothing
# outside the lock. requirements.in -> requirements.lock (command at the top of the lock).
COPY requirements.lock /tmp/requirements.lock
# Fix for the remote signing of pyiceberg 0.12.0 (race between threads, 403 `anonymous` on
# RGW on the second append — see patch_pyiceberg_signer.py), proven at build by test_signer_race.py.
COPY patch_pyiceberg_signer.py test_signer_race.py /tmp/
# PyPI index: CI (the catalog's `kaniko-build`) passes the platform cache (Artifact
# Keeper on build); elsewhere, PyPI. The files served are those of PyPI: --require-hashes holds.
ARG PIP_INDEX_URL=https://pypi.org/simple/
# Client timeout: CI passes 300 s — a silent
# upstream gets the stale index of the cache served in ~30 s. Defaults = those of pip and uv.
ARG PIP_DEFAULT_TIMEOUT=15
ARG UV_HTTP_TIMEOUT=30
# A single RUN: the chown happens in the same layer as the installation (no
# duplication of site-packages in one more layer).
# OpenShift (arbitrary UID, GID 0): writable paths as 10001:0, g=u (register F9.5, 2026-10-10).
RUN pip3 install --no-cache-dir --root-user-action=ignore --no-deps --require-hashes \
        --only-binary=:all: -r /tmp/requirements.lock \
    && pip3 check \
    && rm /tmp/requirements.lock \
    && python3 /tmp/patch_pyiceberg_signer.py \
    && python3 /tmp/test_signer_race.py \
    && rm /tmp/patch_pyiceberg_signer.py /tmp/test_signer_race.py \
    && groupadd -g 10001 graal \
    && useradd -u 10001 -g graal -d /home/graal -m -s /bin/bash graal \
    && mkdir -p /workspace \
    && chown -R 10001:0 /workspace /home/graal \
    && chmod -R g=u /workspace /home/graal \
    && chown -R 10001:0 /usr/local/lib/python3.11/site-packages /usr/local/bin \
    && chmod -R g=u /usr/local/lib/python3.11/site-packages /usr/local/bin

ENV HOME=/home/graal \
    PATH=/home/graal/.local/bin:$PATH \
    PIP_DISABLE_PIP_VERSION_CHECK=1
WORKDIR /home/graal
USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["python3"]
