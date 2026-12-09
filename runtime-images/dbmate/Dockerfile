# SPDX-License-Identifier: Apache-2.0
# dbmate — runtime du type de job `dbmate` (ADR 0118) : les migrations SQL viennent d'un dépôt git, cloné par
# l'init-container `git-clone` du run (l'image dlt de la plateforme, seule porteuse de git et du mot de passe git),
# puis appliquées par `dbmate up` ; un script Python du dépôt (« après ») peut suivre, avec psycopg 3.
# Aucune image de client. Conventions : runtime-images/README.md. Smoke : smoke.sh.
FROM python:3.12-slim-trixie@sha256:f77ac9e44ae96ef2c90b8053ea08c31f8be030f824196b0ae4db6d462c84e51f

# tini : PID 1 (§6.4) ; curl : init unseal (§6.3). Paquets Debian 13 épinglés au 2026-11-14 (mêmes versions que dlt).
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-3+b8 \
        curl=8.14.1-2+deb13u7 \
        ca-certificates=20250419+deb13u1 \
    && rm -rf /var/lib/apt/lists/*

# dbmate 2.37.0 (2026-11-14 : la 2.27.0 d'client360 embarquait Go 1.24.0 et grpc vulnérables, 2 CVE critiques au scan
# de la CI ; 2.37.0 = Go 1.27.2, grpc 1.83.2) : binaire statique de la version
# publiée par amacneil/dbmate, sha256 vérifié par architecture AVANT tout usage.
ARG DBMATE_VERSION=2.37.0
ARG DBMATE_SHA256_AMD64=f855e99a0f0a81322014bf686b1cb820d2b4d8074e4eadafd64b851b80ecb15a
ARG DBMATE_SHA256_ARM64=42de2bf27989192b9ca8db4cfaa0a9d6b4aee154a03abef30239b7186b1baf82
RUN set -eu; \
    arch="$(dpkg --print-architecture)"; \
    case "$arch" in \
      amd64) sha="$DBMATE_SHA256_AMD64" ;; \
      arm64) sha="$DBMATE_SHA256_ARM64" ;; \
      *) echo "architecture non prise en charge : $arch" >&2; exit 1 ;; \
    esac; \
    curl -fsSL --retry 3 -o /usr/local/bin/dbmate \
      "https://github.com/amacneil/dbmate/releases/download/v${DBMATE_VERSION}/dbmate-linux-${arch}"; \
    echo "$sha  /usr/local/bin/dbmate" | sha256sum -c -; \
    chmod 0755 /usr/local/bin/dbmate; \
    /usr/local/bin/dbmate --version

# Verrou complet, sha256 vérifiés, roues uniquement.
COPY requirements.lock /tmp/requirements.lock
# Index PyPI : la CI passe le cache de la plateforme ; ailleurs, PyPI (voir runtime-images/dbt).
ARG PIP_INDEX_URL=https://pypi.org/simple/
ARG PIP_DEFAULT_TIMEOUT=15
RUN pip install --no-cache-dir --root-user-action=ignore --no-deps --require-hashes \
        --only-binary=:all: -r /tmp/requirements.lock \
    && pip check \
    && rm /tmp/requirements.lock

# OpenShift (UID arbitraire, GID 0) : chemins inscriptibles en 10001:0, g=u (registre F9.5).
RUN groupadd -g 10001 graal \
    && useradd -u 10001 -g 10001 -d /home/graal -m -s /bin/bash graal \
    && mkdir -p /workspace \
    && chown -R 10001:0 /workspace /home/graal \
    && chmod -R g=u /workspace /home/graal

# Rootfs en lecture seule : dbmate n'écrit rien d'autre que son schéma (coupé par --no-dump-schema) ; les scripts
# Python écrivent sous /tmp. DBMATE_NO_DUMP_SCHEMA : même sans l'option du job, jamais de pg_dump (absent).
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
