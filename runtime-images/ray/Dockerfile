# SPDX-License-Identifier: Apache-2.0
# ray — runtime des jobs Ray (docs/design/orchestrateur-runs.md §3.8). Une seule image
# pour les trois rôles : mode local (`ray.init()` implicite dans le pod) et mode
# distribué (`ray start --head`, `ray start --address=…`, driver `ray job submit`).
# ray[default] = tableau de bord et API de jobs (8265). Pas d'image rayproject/ray :
# socle Ubuntu + conda, uid 1000, bien plus lourd ; ici la roue officielle sur le même
# socle Python que les autres images. Conventions : runtime-images/README.md. Smoke :
# smoke.sh.
FROM python:3.12-slim-trixie@sha256:f77ac9e44ae96ef2c90b8053ea08c31f8be030f824196b0ae4db6d462c84e51f

# tini : PID 1 (§6.4) ; curl : init unseal (§6.3). Paquets Debian 13 épinglés au 2026-09-28.
# libbrotli1 1.1.0-2+deb13u1 (sécurité Debian) : CVE-2026-111497, CRITICAL (débordement du décodeur) ;
# épinglé le 2026-11-07, l'exception de .trivyignore.yaml expire le 2026-11-21.
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-3+b8 \
        curl=8.14.1-2+deb13u7 \
        libbrotli1=1.1.0-2+deb13u1 \
    && rm -rf /var/lib/apt/lists/*

# Verrou complet, sha256 vérifiés, roues uniquement. pyiceberg (lot 0 du catalogue, 2026-10-19) : même
# correctif de la signature distante que les images python, spark-py et dask (patch_pyiceberg_signer.py),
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

# Aucune télémétrie sortante (l'egress P0 la bloquerait de toute façon, §2.7).
ENV HOME=/home/graal \
    PYTHONUNBUFFERED=1 \
    PYTHONDONTWRITEBYTECODE=1 \
    PIP_NO_CACHE_DIR=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1 \
    RAY_USAGE_STATS_ENABLED=0
WORKDIR /workspace
USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "--"]
CMD ["python3"]
