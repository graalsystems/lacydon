# SPDX-License-Identifier: Apache-2.0
# torchserve — serving of PyTorch models (docs/design/run-orchestrator.md §4.3;
# catalog §3.27). TorchServe 0.12.0 + torch-model-archiver 0.12.0, Apache-2.0, on
# Python 3.12 (Debian 13) + Temurin JRE 21 (TorchServe’s Java frontend) + torch CPU 2.14.0.
#
# WARNING: the pytorch/serve repository is ARCHIVED (August 2025); 0.12.0 (September 2024)
# is the last version, no further fix will come. The official
# pytorch/torchserve:0.12.0-cpu image is not reused: Ubuntu 20.04 and Python 3.9, both
# out of support, and torch < 2.6 (CVE-2025-32434 on torch.load).
#
# Contract (§4.3): `torchserve --start --foreground --model-store /models`, inference on
# 127.0.0.1:8080 (config.properties), behind `guard` (8443). TorchServe token turned off
# (authentication is that of `guard`), no model registration API.
# Logs, metrics and .mar extraction in /tmp, no configuration snapshot
# (--ncs): compatible with readOnlyRootFilesystem.
#
# Dependencies: two locks with hashes (`uv pip compile --generate-hashes`), ONE index
# each — no cross resolution, hence no possible dependency confusion:
#   torch.in -> torch.lock: torch+cpu only, PyTorch CPU index only (--no-deps);
#   requirements.in -> requirements.lock: everything else (torch dependencies included),
#   PyPI only.
# Installed with --no-deps --require-hashes --only-binary=:all:, then `pip check` (which
# also verifies that the torch dependencies are satisfied).
FROM eclipse-temurin:21.0.13.1_2-jre@sha256:6685f53f44eb3e4878625c6995e05384066e9d400df2eb18fcc7888740492ec7 AS jre
FROM python:3.12-slim-trixie@sha256:f77ac9e44ae96ef2c90b8053ea08c31f8be030f824196b0ae4db6d462c84e51f

LABEL org.opencontainers.image.title="graal-runtime/torchserve" \
      org.opencontainers.image.licenses="Apache-2.0"

ARG DEBIAN_FRONTEND=noninteractive
# libbrotli1 1.1.0-2+deb13u1 (Debian security): CVE-2026-111497, CRITICAL (decoder overflow);
# pinned on 2026-11-07 (fix published: no more exception in .trivyignore.yaml since #696).
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-3+b8 \
        curl=8.14.1-2+deb13u7 \
        libbrotli1=1.1.0-2+deb13u1 \
    && rm -rf /var/lib/apt/lists/*

# JRE 21: Temurin 21.0.13.1, copied from the official image pinned by digest (before: Azul Zulu 21.0.13.0.3 as
# an archive, retained on 2026-11-10 for CVE-2026-114820 when Temurin only had 21.0.13+9). NOT
# Debian’s openjdk-21-jre-headless. BLIND SPOT: trivy does not see a JRE installed outside a package manager;
# its CVE watch is manual (OpenJDK advisories).
# CVE-2026-114938 (CRITICAL, OpenJDK, JIT compiler on x86-64 AVX-512 VBMI): JDK of 2026-11-17 at least
# (11.0.33.1, 17.0.21.1, 21.0.13.1, 25.0.5.1). Guard: the build fails if the JVM is not at this version.
# Zulu 21.0.13.0.3 (archive) is affected: Temurin JRE 21.0.13.1 copied from the official image (pinned digest).
ENV JAVA_HOME=/opt/java/openjdk
ENV PATH="${JAVA_HOME}/bin:${PATH}"
COPY --from=jre /opt/java/openjdk /opt/java/openjdk
RUN java -version 2>&1 | grep -q 'version "21\.0\.13\.1' || { echo "expected JDK 21.0.13.1" >&2; java -version >&2; exit 1; }

COPY torch.lock requirements.lock /tmp/
# PyPI index: CI (the catalog's `kaniko-build`) passes the platform cache (Artifact
# Keeper on build); elsewhere, PyPI. The files served are those of PyPI: --require-hashes holds.
ARG PIP_INDEX_URL=https://pypi.org/simple/
# Client timeout: CI passes 300 s — a silent
# upstream gets the stale index of the cache served in ~30 s. Defaults = those of pip and uv.
ARG PIP_DEFAULT_TIMEOUT=15
ARG UV_HTTP_TIMEOUT=30
# PyTorch index: the cache’s `pytorch-cpu` repository when PIP_INDEX_URL is the `pypi-org` repository
# of Artifact Keeper (CI), download.pytorch.org otherwise. Derived, not a 2nd build-arg: the
# catalog’s kaniko-build task only passes PIP_INDEX_URL. Same files, same sha256.
# OpenShift (arbitrary UID, GID 0): writable paths as 10001:0, g=u (register F9.5, 2026-10-10).
RUN set -e; \
    case "${PIP_INDEX_URL}" in \
        */pypi/pypi-org/simple/) torch_index="${PIP_INDEX_URL%pypi-org/simple/}pytorch-cpu/simple/" ;; \
        *) torch_index=https://download.pytorch.org/whl/cpu ;; \
    esac; \
    pip install --no-cache-dir --root-user-action=ignore --no-deps --require-hashes \
        --only-binary=:all: --index-url "${torch_index}" \
        -r /tmp/torch.lock \
    && pip install --no-cache-dir --root-user-action=ignore --no-deps --require-hashes \
        --only-binary=:all: --index-url "${PIP_INDEX_URL}" \
        -r /tmp/requirements.lock \
    && pip check \
    && rm /tmp/torch.lock /tmp/requirements.lock \
    && groupadd -g 10001 graal \
    && useradd -u 10001 -g graal -d /home/graal -m -s /bin/bash graal \
    && mkdir -p /models \
    && chown -R 10001:0 /models /home/graal \
    && chmod -R g=u /models /home/graal

COPY config.properties /etc/torchserve/config.properties

ENV HOME=/home/graal \
    TEMP=/tmp \
    LOG_LOCATION=/tmp/torchserve/logs \
    METRICS_LOCATION=/tmp/torchserve/logs
WORKDIR /home/graal
USER 10001:10001

EXPOSE 8080
ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["torchserve", "--start", "--foreground", "--model-store", "/models", \
     "--ts-config", "/etc/torchserve/config.properties", "--ncs", "--disable-token-auth"]
