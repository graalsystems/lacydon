# SPDX-License-Identifier: Apache-2.0
# graal low-code engine — internal image, non-root, read-only rootfs.
#
# Target: <platform registry>/graal/graal-lowcode:<tag>
#
# Bases PINNED BY DIGEST (resolved on 2026-09-24). A floating tag makes the
# build non-reproducible and lets a changed base slip in underfoot.
#   python:3.13-slim                -> sha256:8d9d0b8b…
#   ghcr.io/astral-sh/uv:0.11.27    -> sha256:4d01caf3…
# To refresh them: `crane digest python:3.13-slim`.

# ── uv (used only during the build) ──────────────────────────────────────────
FROM ghcr.io/astral-sh/uv:0.11.27@sha256:4d01caf3b22dfd11003455e2e68153da08c4ee1fa54fdbd166c6282d22693419 AS uv

# ── build stage ──────────────────────────────────────────────────────────────
FROM python:3.13-slim@sha256:8d9d0b8bcf6506481eae4907c18f5e3e7902e629f5f6d684f9e7c32e85e3ddf0 AS builder

COPY --from=uv /uv /usr/local/bin/uv

ENV UV_COMPILE_BYTECODE=1 \
    UV_LINK_MODE=copy \
    UV_PYTHON_DOWNLOADS=never \
    UV_PROJECT_ENVIRONMENT=/opt/venv

WORKDIR /src

# Two `uv sync`: the first only installs the dependencies (layer cached
# as long as the lock does not move), the second adds the `etl` package.
COPY pyproject.toml uv.lock README.md ./
# PyPI index: CI passes the platform cache (kaniko-build build-arg), elsewhere the upstream.
# `uv sync` would ignore it (it downloads the URLs of uv.lock): the lock is exported (`--locked` keeps the
# drift check) then installed with --require-hashes, the index serves the very files of the lock.
ARG PIP_INDEX_URL=https://pypi.org/simple/
# Client timeout: CI passes 300 s — a silent
# upstream gets the stale index of the cache served in ~30 s. Defaults = those of pip and uv.
ARG PIP_DEFAULT_TIMEOUT=15
ARG UV_HTTP_TIMEOUT=30
# Corporate proxy that intercepts TLS (dev/ compose stack, GRAAL_BUILD_CA_FILE): its CA
# arrives as a build SECRET `build_ca`, OPTIONAL. When present, it is ADDED to the system store
# (never substituted) in a /tmp file that uv reads (SSL_CERT_FILE), for the duration of these two RUNs;
# the final image only copies /opt/venv. When absent — CI, kaniko —, these lines do nothing.
RUN --mount=type=cache,target=/root/.cache/uv \
    --mount=type=secret,id=build_ca,required=false \
    if [ -s /run/secrets/build_ca ]; then \
      cat /etc/ssl/certs/ca-certificates.crt /run/secrets/build_ca > /tmp/graal-build-ca.pem \
      && export SSL_CERT_FILE=/tmp/graal-build-ca.pem; \
    fi \
 && uv export --locked --no-dev --no-emit-project --quiet -o /tmp/requirements.txt \
 && uv venv "$UV_PROJECT_ENVIRONMENT" \
 && uv pip install --python "$UV_PROJECT_ENVIRONMENT/bin/python" --require-hashes \
      --index-url "$PIP_INDEX_URL" -r /tmp/requirements.txt \
 && rm -f /tmp/requirements.txt /tmp/graal-build-ca.pem

COPY src ./src
RUN --mount=type=cache,target=/root/.cache/uv \
    --mount=type=secret,id=build_ca,required=false \
    if [ -s /run/secrets/build_ca ]; then \
      cat /etc/ssl/certs/ca-certificates.crt /run/secrets/build_ca > /tmp/graal-build-ca.pem \
      && export SSL_CERT_FILE=/tmp/graal-build-ca.pem; \
    fi \
 && uv pip install --python "$UV_PROJECT_ENVIRONMENT/bin/python" --no-deps --index-url "$PIP_INDEX_URL" . \
 && rm -f /tmp/graal-build-ca.pem

# ── image final ─────────────────────────────────────────────────────────────
FROM python:3.13-slim@sha256:8d9d0b8bcf6506481eae4907c18f5e3e7902e629f5f6d684f9e7c32e85e3ddf0

LABEL org.opencontainers.image.title="graal-lowcode" \
      org.opencontainers.image.description="Low-code engine: a DAG as input, Pandas/PySpark/Dask/Flink/Beam/Java code as output." \
      org.opencontainers.image.source="https://github.com/graalsystems/lacydon" \
      org.opencontainers.image.licenses="Apache-2.0"

# The uid must exist in /etc/passwd: otherwise `getpwuid` fails and some
# libraries (fsspec, azure-identity) error out while looking for $HOME.
# Base pip removed (2026-10-22): useless to the service (the venv comes from uv) and it vendors an
# outdated certifi (2026.6.17, GHSA-6q48-6c7w-9gw2) that the Trivy gate refuses.
RUN useradd --uid 10001 --gid 0 --no-create-home --home-dir /nonexistent --shell /usr/sbin/nologin lowcode \
    && python -m pip uninstall --yes --root-user-action=ignore pip

ENV PATH="/opt/venv/bin:${PATH}" \
    PYTHONUNBUFFERED=1 \
    # No write outside /tmp: the rootfs is mounted read-only and the
    # bytecode is already compiled in the builder stage (UV_COMPILE_BYTECODE).
    PYTHONDONTWRITEBYTECODE=1 \
    HOME=/tmp \
    TMPDIR=/tmp \
    PORT=8000 \
    WORKERS=1

COPY --from=builder --chown=root:root /opt/venv /opt/venv

# numeric uid (and not a name): PodSecurity `restricted` requires being able to
# verify `runAsNonRoot` without resolving the name in the image.
USER 10001

WORKDIR /tmp

EXPOSE 8000

HEALTHCHECK --interval=30s --timeout=3s --start-period=10s --retries=3 \
    CMD ["python", "-c", "import urllib.request,sys,os; sys.exit(0 if urllib.request.urlopen(f\"http://127.0.0.1:{os.environ.get('PORT','8000')}/health/readiness\").status == 200 else 1)"]

CMD ["python", "-m", "etl.run"]
