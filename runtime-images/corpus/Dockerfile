# SPDX-License-Identifier: Apache-2.0
# corpus — runtime du pipeline de gros corpus documentaire (pipelines/corpus), lancé comme un job de
# type `dlt` (ADR 0110) : le code vient d'un dépôt git cloné par l'init-container `git-clone` du run
# (image dlt de la PLATEFORME ; cette image-ci est celle du conteneur principal, `docker_image` du job),
# puis `python -m graal_corpus.<étape>` avec PYTHONPATH = le répertoire du dépôt.
# Ce que l'image ajoute à l'image dlt : MarkItDown (conversion html/docx/pptx/xlsx/pdf), pypdfium2
# (rendu de page pour l'OCR) et tesseract (OCR des PDF scannés et des images, français et anglais).
# Conventions : runtime-images/README.md. Smoke : smoke.sh.
FROM python:3.12-slim-trixie@sha256:f77ac9e44ae96ef2c90b8053ea08c31f8be030f824196b0ae4db6d462c84e51f

# tini : PID 1 (§6.4) ; curl : init unseal (§6.3) ; git : clone du dépôt par l'init-container ;
# tesseract-ocr + langues fra et eng : OCR de repli (sans lui, le code rejette les scans en `needs_ocr`).
# Paquets Debian 13 épinglés au 2026-12-12, relevés dans les index `Packages` de deb.debian.org
# (trixie ; trixie-updates est vide) et security.debian.org (trixie-security) : les quatre premiers
# sont ceux de l'image dlt ; tesseract-ocr 5.5.0-1+b1 dépend de libtesseract5 (= même version).
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-3+b8 \
        curl=8.14.1-2+deb13u7 \
        git=1:2.47.3-0+deb13u1 \
        ca-certificates=20250419+deb13u1 \
        tesseract-ocr=5.5.0-1+b1 \
        tesseract-ocr-eng=1:4.1.0-2 \
        tesseract-ocr-fra=1:4.1.0-2 \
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
# OMP/OPENBLAS/MKL_NUM_THREADS=1 : peu de fils natifs au moment du `fork` des conversions isolées.
# OMP_THREAD_LIMIT=1 : tesseract mono-fil (un pod, plusieurs conversions en parallèle).
ENV HOME=/home/graal \
    PYTHONUNBUFFERED=1 \
    PYTHONDONTWRITEBYTECODE=1 \
    PIP_NO_CACHE_DIR=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1 \
    DLT_DATA_DIR=/tmp/graal-dlt \
    RUNTIME__DLTHUB_TELEMETRY=false \
    GIT_TERMINAL_PROMPT=0 \
    OMP_NUM_THREADS=1 \
    OPENBLAS_NUM_THREADS=1 \
    MKL_NUM_THREADS=1 \
    OMP_THREAD_LIMIT=1
WORKDIR /workspace
USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "--"]
CMD ["python", "-c", "import dlt, markitdown, pypdfium2; print(dlt.__version__)"]
