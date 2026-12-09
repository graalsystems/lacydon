# SPDX-License-Identifier: Apache-2.0
# dbt — runtime des jobs dbt (docs/design/orchestrateur-runs.md §3.6) : dbt-core +
# adaptateurs trino (Trino du chart, `method: jwt`) et postgres. Le run lance
# `dbt <commande> --profiles-dir /opt/graal/run --target …` sur le projet déposé par
# `fetch` ; profiles.yml vient de la ConfigMap du run, jamais de l'image.
# Conventions : runtime-images/README.md. Smoke : smoke.sh.
FROM python:3.12-slim-trixie@sha256:f77ac9e44ae96ef2c90b8053ea08c31f8be030f824196b0ae4db6d462c84e51f

# tini : PID 1 (§6.4) ; curl : init unseal (§6.3) et POST de run_results.json en
# artefact (§3.6). Paquets Debian 13 épinglés au 2026-09-28.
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

# DBT_SEND_ANONYMOUS_USAGE_STATS=False : pas de télémétrie sortante, et pas d'écriture
# de .user.yml dans le --profiles-dir (monté en lecture seule depuis la ConfigMap).
# DBT_VERSION_CHECK=False : pas d'appel à PyPI pour « latest » (le pod n'a pas d'egress,
# profil P0 : l'appel ne ferait qu'attendre son délai).
ENV HOME=/home/graal \
    PYTHONUNBUFFERED=1 \
    PYTHONDONTWRITEBYTECODE=1 \
    PIP_NO_CACHE_DIR=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1 \
    DBT_SEND_ANONYMOUS_USAGE_STATS=False \
    DBT_VERSION_CHECK=False
WORKDIR /workspace
USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "--"]
CMD ["dbt", "--version"]
