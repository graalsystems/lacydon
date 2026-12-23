# SPDX-License-Identifier: Apache-2.0
# superset — Apache Superset workspace (docs/design/run-orchestrator.md §4.2; catalog
# §3.27). Base: official Apache Superset 6.1.0 image (Debian 12, Python 3.10),
# Apache-2.0. curl is in the base (7.88.1-10+deb12u15, frozen by the digest): the build
# VERIFIES that version (dpkg-query) and runs curl, and fails if the base changes.
#
# Contract (§4.2): server on 127.0.0.1:8088 behind `guard` (8443), ephemeral SQLite
# metadata, identity by header (AUTH_REMOTE_USER, see superset_config.py).
#
# Deviations from the base: tini (PID 1); uid/gid 10001 (instead of superset/1000);
# superset_config.py in PYTHONPATH (/app/pythonpath); SUPERSET_HOME in /tmp:
# compatible with readOnlyRootFilesystem.
FROM apache/superset:6.1.0@sha256:16b50bbef6648912a79e3293d418fefa743ce555d36c5af6b85d859119ed7f88

LABEL org.opencontainers.image.title="graal-runtime/superset" \
      org.opencontainers.image.licenses="Apache-2.0"

USER root

ARG DEBIAN_FRONTEND=noninteractive
# OpenShift (arbitrary UID, GID 0): writable paths as 10001:0, g=u (register F9.5, 2026-10-10).
# libbrotli1 1.0.9-2+deb12u1 (Debian security): CVE-2026-111497, CRITICAL (decoder overflow);
# pinned on 2026-11-07, the .trivyignore.yaml exception expires on 2026-11-21.
RUN apt-get update \
    && apt-get install -y --no-install-recommends tini=0.19.0-1+b3 libbrotli1=1.0.9-2+deb12u1 \
    && rm -rf /var/lib/apt/lists/* \
    && test "$(dpkg-query -W -f='${Version}' curl)" = "7.88.1-10+deb12u15" \
    && curl --version >/dev/null \
    && groupadd -g 10001 graal \
    && useradd -u 10001 -g graal -d /home/graal -m -s /bin/bash graal \
    && chown -R 10001:0 /home/graal \
    && chmod -R g=u /home/graal

# CRITICAL CVEs of the blocking scan (2026-10-15, PipelineRun runtime-superset-sl2nw), no Superset image
# newer than 6.1.0 published that day:
#   - PyJWT 2.10.1 of the venv (/app/.venv) -> 2.14.0 (CVE-2026-102268), wheel verified by its sha256
#     (PyPI), without dependencies (typing_extensions >= 4.0 is already in the venv), then `pip check`;
#   - 2026-11-07: certifi -> 2026.10.23 (GHSA-6q48-6c7w-9gw2) and brotli -> 1.2.1 (CVE-2026-111497) in the
#     same venv, through requirements.lock (PyJWT goes through it too); uv 0.12.10 (GHSA-hq85-5cpj-mr62) UNINSTALLED from
#     the system Python: it only serves docker-bootstrap.sh in development mode (root), never launched here.
#     pillow 11.3.0 stays: the fix is 13.0.0 and Superset 6.1.0 requires Pillow<13 (dated exception);
#   - linux-libc-dev (CVE-2026-43185, "affected" without a Debian fix) PURGED with the two header
#     packages that depend on it (libc6-dev, libsasl2-dev): C headers for compiling, useless at
#     run time (no compiler in the base).
COPY requirements.lock /tmp/superset-venv.lock
RUN pip --python /app/.venv/bin/python install --no-cache-dir --no-deps --require-hashes \
        --only-binary=:all: -r /tmp/superset-venv.lock \
    && rm /tmp/superset-venv.lock \
    && /usr/local/bin/python -m pip uninstall -y uv \
    && ! command -v uv \
    && pip --python /app/.venv/bin/python check \
    && test "$(/app/.venv/bin/python -c 'import jwt; print(jwt.__version__)')" = "2.14.0" \
    && test "$(/app/.venv/bin/python -c 'import certifi; print(certifi.__version__)')" = "2026.10.23" \
    && test "$(/app/.venv/bin/python -c 'import importlib.metadata as m; print(m.version("brotli"))')" = "1.2.1" \
    && dpkg --purge linux-libc-dev libc6-dev libsasl2-dev \
    && ! dpkg-query -W linux-libc-dev 2>/dev/null

COPY superset_config.py /app/pythonpath/superset_config.py
COPY --chmod=0755 graal-superset-start.sh /usr/local/bin/graal-superset-start

ENV HOME=/home/graal \
    SUPERSET_HOME=/tmp/superset \
    SUPERSET_BIND_ADDRESS=127.0.0.1 \
    SUPERSET_PORT=8088
WORKDIR /app
USER 10001:10001

EXPOSE 8088
ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["/usr/local/bin/graal-superset-start"]
