# SPDX-License-Identifier: Apache-2.0
# airflow — runtime des jobs Airflow (docs/design/orchestrateur-runs.md §3.16) :
# exécution d'un DAG DANS le processus (`dag.test()` / `airflow dags test`), base SQLite
# dans /tmp, ni serveur web, ni ordonnanceur, ni exécuteur distribué. Airflow 3 +
# fournisseurs common-sql, trino, amazon, résolus sous le fichier de contraintes
# officiel (voir requirements.in). Pas d'image apache/airflow : uid 50000/gid 0,
# dumb-init, et tout ce qu'il faut pour les serveurs, inutile ici.
# Conventions : runtime-images/README.md. Smoke : smoke.sh.
FROM python:3.12-slim-trixie@sha256:f77ac9e44ae96ef2c90b8053ea08c31f8be030f824196b0ae4db6d462c84e51f

# tini : PID 1 (§6.4) ; curl : init unseal (§6.3). Paquets Debian 13 épinglés au 2026-09-28.
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-3+b8 \
        curl=8.14.1-2+deb13u7 \
    && rm -rf /var/lib/apt/lists/*

# Verrou complet, sha256 vérifiés, roues uniquement.
COPY requirements.lock /tmp/requirements.lock
# Index PyPI : la CI (`kaniko-build` du catalogue) passe le cache de la plateforme (Artifact
# Keeper sur build) ; ailleurs, PyPI. Les fichiers servis sont ceux de PyPI : --require-hashes tient.
ARG PIP_INDEX_URL=https://pypi.org/simple/
# Délai des clients : la CI passe 300 s — un amont
# muet fait servir l'index périmé du cache en ~30 s. Défauts = ceux de pip et uv.
ARG PIP_DEFAULT_TIMEOUT=15
ARG UV_HTTP_TIMEOUT=30
RUN pip install --no-cache-dir --root-user-action=ignore --no-deps --require-hashes \
        --only-binary=:all: -r /tmp/requirements.lock \
    && pip check \
    && rm /tmp/requirements.lock

# OpenShift (UID arbitraire, GID 0) : chemins inscriptibles en 10001:0, g=u (registre F9.5, 2026-10-10).
RUN groupadd -g 10001 graal \
    && useradd -u 10001 -g 10001 -d /home/graal -m -s /bin/bash graal \
    && mkdir -p /workspace \
    && chown -R 10001:0 /workspace /home/graal \
    && chmod -R g=u /workspace /home/graal

# Valeurs de la fiche §3.16 posées par défaut dans l'image (l'entrypoint du run peut les
# reposer) : AIRFLOW_HOME et la base SQLite dans /tmp, DAG lus dans /workspace/files/dags,
# pas d'exemples. Les connexions arrivent par l'unseal (AIRFLOW_CONN_<ID>).
ENV HOME=/home/graal \
    PYTHONUNBUFFERED=1 \
    PYTHONDONTWRITEBYTECODE=1 \
    PIP_NO_CACHE_DIR=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1 \
    AIRFLOW_HOME=/tmp/airflow \
    AIRFLOW__CORE__DAGS_FOLDER=/workspace/files/dags \
    AIRFLOW__CORE__LOAD_EXAMPLES=False
WORKDIR /workspace
USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "--"]
CMD ["airflow", "version"]
