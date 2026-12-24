# SPDX-License-Identifier: Apache-2.0
# polars-duckdb — runtime of low-code jobs exported to `polars` and `duckdb` (2026-10-27).
#
# DEDICATED image rather than an addition to `python` (choice argued in runtime-images/README.md,
# "polars-duckdb"): the generated code only imports polars or duckdb (nothing from pandas, s3fs, pyiceberg,
# mlflow, SQL drivers); the image stays small, its CVE surface is limited to two self-contained wheels
# (Rust, C++, no system library) and the httpfs extension; it is rebuilt, scanned
# and signed without touching `python`, which all Python jobs pull.
#
# The run follows the path of python jobs (`python.run.sh`: bash, `pip3 install --no-index` of the
# archive’s requirements.txt, then `python3 src/code.py`); the code arrives through the low-code
# init container. tini as PID 1, curl (image convention, `unseal` init).
FROM python:3.11-slim-bookworm@sha256:a36c24f9cbdf4fd0f52d67f0823eeac19c2028c637cecc392d97f980d4fec56b

# Pinned Debian 12 packages (same versions as the python image, same base digest).
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-1+b3 \
        curl=7.88.1-10+deb12u15 \
    && rm -rf /var/lib/apt/lists/*

# PyPI index: CI (catalog `kaniko-build`) passes the platform cache (Artifact Keeper on
# build); elsewhere, PyPI. The files served are those of PyPI: --require-hashes holds.
ARG PIP_INDEX_URL=https://pypi.org/simple/
# Client timeout: CI passes 300 s — a silent
# upstream gets the stale index of the cache served in ~30 s. Defaults = those of pip and uv.
ARG PIP_DEFAULT_TIMEOUT=15
ARG UV_HTTP_TIMEOUT=30
COPY requirements.lock /tmp/requirements.lock

# DuckDB `httpfs` extension (S3 read and write) PREINSTALLED: graal-run has no network egress,
# and the generated launcher never runs INSTALL (autoinstall off, extension_directory read from
# GRAAL_DUCKDB_EXTENSION_DIRECTORY). File published by DuckDB for THIS version (v1.5.6, linux_amd64),
# verified twice: sha256 frozen here (read on 2026-10-27), then the DuckDB signature verified at
# LOAD (allow_unsigned_extensions stays false) in the build check below.
ARG DUCKDB_VERSION=v1.5.6
ARG HTTPFS_SHA256=19e6906934a845487c96f9c94beee250c71e32bb9be260eb27ad96939a1df5f0
ENV GRAAL_DUCKDB_EXTENSION_DIRECTORY=/opt/duckdb/extensions

# A single RUN: installation, extension, checks and permissions in the same layer.
# OpenShift (arbitrary UID, GID 0): writable paths as 10001:0, g=u (register F9.5).
RUN pip3 install --no-cache-dir --root-user-action=ignore --no-deps --require-hashes \
        --only-binary=:all: -r /tmp/requirements.lock \
    && pip3 check \
    && rm /tmp/requirements.lock \
    && mkdir -p "${GRAAL_DUCKDB_EXTENSION_DIRECTORY}/${DUCKDB_VERSION}/linux_amd64" \
    && cd "${GRAAL_DUCKDB_EXTENSION_DIRECTORY}/${DUCKDB_VERSION}/linux_amd64" \
    && curl -fsSL -o httpfs.duckdb_extension.gz \
        "https://extensions.duckdb.org/${DUCKDB_VERSION}/linux_amd64/httpfs.duckdb_extension.gz" \
    && printf '%s  %s\n' "${HTTPFS_SHA256}" httpfs.duckdb_extension.gz | sha256sum -c - \
    && gunzip httpfs.duckdb_extension.gz \
    && chmod 0644 httpfs.duckdb_extension \
    && cd / \
    && python3 -c "import duckdb, os; c = duckdb.connect(config={'extension_directory': os.environ['GRAAL_DUCKDB_EXTENSION_DIRECTORY'], 'autoinstall_known_extensions': False}); c.execute('LOAD httpfs'); assert duckdb.__version__ == os.environ['DUCKDB_VERSION'][1:], duckdb.__version__; print('httpfs', c.sql(\"select loaded from duckdb_extensions() where extension_name = 'httpfs'\").fetchone())" \
    && python3 -c "import polars; print('polars', polars.__version__)" \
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
