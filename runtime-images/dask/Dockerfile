# SPDX-License-Identifier: Apache-2.0
# dask — runtime des jobs Dask (docs/design/orchestrateur-runs.md §3.7). Une seule image
# pour les trois rôles : mode local (`python3 -m graal_dask_run`, LocalCluster dans le
# pod) et mode distribué (`dask scheduler`, `dask worker`, driver `Client()` qui lit
# DASK_SCHEDULER_ADDRESS). bokeh sert le tableau de bord du scheduler (8787).
# Conventions : runtime-images/README.md (FROM par digest, USER 10001 numérique, tini
# en PID 1, curl, aucun secret). Smoke : smoke.sh.
FROM python:3.12-slim-trixie@sha256:f77ac9e44ae96ef2c90b8053ea08c31f8be030f824196b0ae4db6d462c84e51f

# tini : PID 1 (§6.4, chemin /usr/bin/tini attendu par le gabarit) ; curl : init unseal
# et script s3-credentials (§6.3). Paquets Debian 13 épinglés au 2026-09-28.
# libgomp1 (2026-11-04) : le runtime OpenMP que charge LightGBM (et XGBoost en multi-thread).
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-3+b8 \
        curl=8.14.1-2+deb13u7 \
        libgomp1=14.2.0-19 \
    && rm -rf /var/lib/apt/lists/*

# Dépendances Python : verrou complet (transitif), chaque fichier vérifié par son
# sha256 (--require-hashes), roues uniquement (--only-binary : aucune construction qui
# tirerait des dépendances de build non vérifiées).
# pyiceberg (lot 0 du catalogue, 2026-10-19) : `graal.read_table_dask("t")`, chaque worker lit ses fichiers
# par le FileIO de pyiceberg, signature S3 déportée. Même correctif de la signature distante que les images
# python et spark-py (course entre threads, 403 `anonymous` au second append — patch_pyiceberg_signer.py),
# prouvé au build par test_signer_race.py ; le build échoue si pyiceberg change de version.
COPY requirements.lock /tmp/requirements.lock
# Index PyPI : la CI (`kaniko-build` du catalogue) passe le cache de la plateforme (Artifact
# Keeper sur build) ; ailleurs, PyPI. Les fichiers servis sont ceux de PyPI : --require-hashes tient.
ARG PIP_INDEX_URL=https://pypi.org/simple/
# Délai des clients : la CI passe 300 s — un amont
# muet fait servir l'index périmé du cache en ~30 s. Défauts = ceux de pip et uv.
ARG PIP_DEFAULT_TIMEOUT=15
ARG UV_HTTP_TIMEOUT=30
COPY patch_pyiceberg_signer.py test_signer_race.py /tmp/
RUN pip install --no-cache-dir --root-user-action=ignore --no-deps --require-hashes \
        --only-binary=:all: -r /tmp/requirements.lock \
    && pip check \
    && python3 /tmp/patch_pyiceberg_signer.py \
    && python3 /tmp/test_signer_race.py \
    && rm /tmp/requirements.lock /tmp/patch_pyiceberg_signer.py /tmp/test_signer_race.py

# OpenShift (UID arbitraire, GID 0) : chemins inscriptibles en 10001:0, g=u (registre F9.5, 2026-10-10).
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
