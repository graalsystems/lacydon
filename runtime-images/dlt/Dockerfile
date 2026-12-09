# SPDX-License-Identifier: Apache-2.0
# dlt — runtime du type de job `dlt` (ADR 0110) : le code vient d'un dépôt git, cloné par
# l'init-container `git-clone` du run (cette même image, seul porteur de GRAAL_GIT_PASSWORD), puis
# lancé par `python -m <module>` ou `python <fichier>` avec `PYTHONPATH` = le répertoire du dépôt.
# Aucune image de client : les bibliothèques des sources REST courantes sont ici (requirements.in).
# Conventions : runtime-images/README.md. Smoke : smoke.sh.
FROM python:3.12-slim-trixie@sha256:f77ac9e44ae96ef2c90b8053ea08c31f8be030f824196b0ae4db6d462c84e51f

# tini : PID 1 (§6.4) ; curl : init unseal (§6.3) ; git : clone du dépôt par l'init-container.
# Paquets Debian 13 épinglés au 2026-11-05.
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-3+b8 \
        curl=8.14.1-2+deb13u7 \
        git=1:2.47.3-0+deb13u1 \
        ca-certificates=20250419+deb13u1 \
    && rm -rf /var/lib/apt/lists/*

# Verrou complet, sha256 vérifiés, roues uniquement.
COPY requirements.lock /tmp/requirements.lock
# Index PyPI : la CI passe le cache de la plateforme ; ailleurs, PyPI (voir runtime-images/dbt).
ARG PIP_INDEX_URL=https://pypi.org/simple/
ARG PIP_DEFAULT_TIMEOUT=15
ARG UV_HTTP_TIMEOUT=30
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

# Rootfs en lecture seule : l'état local de dlt (pipelines, fichiers de chargement) va sous /tmp.
# RUNTIME__DLTHUB_TELEMETRY=false : aucune télémétrie sortante (le pod n'a d'egress que vers ses
# connexions). GIT_TERMINAL_PROMPT=0 : un clone sans identifiant échoue au lieu d'attendre.
ENV HOME=/home/graal \
    PYTHONUNBUFFERED=1 \
    PYTHONDONTWRITEBYTECODE=1 \
    PIP_NO_CACHE_DIR=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1 \
    DLT_DATA_DIR=/tmp/graal-dlt \
    RUNTIME__DLTHUB_TELEMETRY=false \
    GIT_TERMINAL_PROMPT=0
WORKDIR /workspace
USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "--"]
CMD ["python", "-c", "import dlt; print(dlt.__version__)"]
