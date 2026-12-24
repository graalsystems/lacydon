# SPDX-License-Identifier: Apache-2.0
# sas — runtime of the `sas` job type: graal-sas, execution of a published subset of the SAS language WITHOUT
# a SAS license (docs/adr/0052-sas-programs-without-a-license.md). Python 3.11 + pandas (DATA step, PROC),
# DuckDB (PROC SQL), pyiceberg (LIBNAME ICEBERG through graal-api’s REST façade, ADR 0029), s3fs (LIBNAME
# S3), psycopg2 (LIBNAME POSTGRES/JDBC). SAS is a trademark of SAS Institute Inc.; no part of SAS
# is in this image.
#
# Pod contract (§6.4): tini as PID 1, curl, uid/gid 10001, writes to /tmp, HOME and /workspace.
# The program arrives through the run ConfigMap (/workspace/program.sas); sas.run.sh does
# `exec graal-sas run …`: the engine exit code (0/1/2/3) is that of the container.
FROM python:3.11-slim-bookworm@sha256:a36c24f9cbdf4fd0f52d67f0823eeac19c2028c637cecc392d97f980d4fec56b

# perl-base: the pinned base carries 5.36.0-7+deb12u3 (CVE-2026-13221, CVE-2026-42496, CVE-2026-8376,
# CRITICAL, Trivy of 2026-10-19); deb12u4 fixes them. Without it, the blocking scan rejects the image.
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-1+b3 \
        curl=7.88.1-10+deb12u15 \
        perl-base=5.36.0-7+deb12u4 \
    && rm -rf /var/lib/apt/lists/*

# Complete lock with hashes (requirements.in -> requirements.lock), wheels only, nothing outside the lock.
COPY requirements.lock /tmp/requirements.lock
# Same fix for remote signing as the python image (pyiceberg 0.12.0, race between threads).
COPY patch_pyiceberg_signer.py test_signer_race.py /tmp/
# PyPI index: CI (the catalog's `kaniko-build`) passes the platform cache (Artifact
# Keeper on build); elsewhere, PyPI. The files served are those of PyPI: --require-hashes holds.
ARG PIP_INDEX_URL=https://pypi.org/simple/
# Client timeout: CI passes 300 s — a silent
# upstream gets the stale index of the cache served in ~30 s. Defaults = those of pip and uv.
ARG PIP_DEFAULT_TIMEOUT=15
ARG UV_HTTP_TIMEOUT=30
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
    && chown 10001:10001 /workspace

# The engine, read-only for 10001; the conformance bench replayed AT BUILD: an image whose
# corpus is not green does not build.
COPY graal_sas /usr/local/lib/python3.11/site-packages/graal_sas
COPY corpus /opt/graal-sas/corpus
# SAS dates arrive in the lake as real dates (date32, timestamp), and LIBNAME ICEBERG opens `properties`
# (Polaris in rest mode): also replayed at build.
COPY test_arrow_dates.py test_iceberg_config.py /tmp/
RUN printf '#!/bin/sh\nexec python3 -I -m graal_sas "$@"\n' > /usr/local/bin/graal-sas \
    && chmod 0755 /usr/local/bin/graal-sas \
    && python3 -m compileall -q /usr/local/lib/python3.11/site-packages/graal_sas \
    && cd /opt/graal-sas && python3 -I -m graal_sas.conformance corpus \
    && python3 -I /tmp/test_arrow_dates.py && python3 -I /tmp/test_iceberg_config.py \
    && rm /tmp/test_arrow_dates.py /tmp/test_iceberg_config.py

ENV HOME=/home/graal \
    PYTHONDONTWRITEBYTECODE=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1
WORKDIR /home/graal
USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["graal-sas", "version"]
