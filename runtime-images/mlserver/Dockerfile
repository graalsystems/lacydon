# SPDX-License-Identifier: Apache-2.0
# mlserver — serving des modèles sklearn, xgboost, lightgbm et mlflow
# (docs/design/orchestrateur-runs.md §4.3 ; catalogue §3.27).
# Seldon MLServer 1.7.1, Apache-2.0 (les runtimes mlserver-alibi-*, sous BSL 1.1, ne sont
# volontairement PAS installés).
#
# Contrat (§4.3) : `mlserver start /models`, HTTP V2 sur 8080, gRPC sur 8081, écoute sur
# 127.0.0.1 seulement (MLSERVER_HOST) : le sidecar `guard` (8443) est le seul point
# d'entrée du pod. model-settings.json vient d'une ConfigMap, le modèle de l'init
# `fetch-model`, montés sous /models. Rien n'est écrit hors de /tmp à l'exécution
# (MLSERVER_METRICS_DIR) : compatible readOnlyRootFilesystem.
#
# Dépendances : requirements.in (intentions) -> requirements.lock (verrou complet à
# empreintes généré par `uv pip compile --generate-hashes`, commande en tête du fichier),
# installé en --no-deps --require-hashes --only-binary=:all: : un fichier au condensat
# inconnu, un paquet absent du verrou ou une sdist font échouer le build.
FROM python:3.12-slim-trixie@sha256:f77ac9e44ae96ef2c90b8053ea08c31f8be030f824196b0ae4db6d462c84e51f

LABEL org.opencontainers.image.title="graal-runtime/mlserver" \
      org.opencontainers.image.licenses="Apache-2.0"

ARG DEBIAN_FRONTEND=noninteractive
# libgomp1 : OpenMP, exigé par les roues LightGBM et XGBoost.
# libbrotli1 1.1.0-2+deb13u1 (sécurité Debian) : CVE-2026-111497, CRITICAL (débordement du décodeur) ;
# épinglé le 2026-11-07, l'exception de .trivyignore.yaml expire le 2026-11-21.
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-3+b8 \
        curl=8.14.1-2+deb13u7 \
        libbrotli1=1.1.0-2+deb13u1 \
        libgomp1=14.2.0-19 \
    && rm -rf /var/lib/apt/lists/*

COPY requirements.lock /tmp/requirements.lock
# Index PyPI : la CI (`kaniko-build` du catalogue) passe le cache de la plateforme (Artifact
# Keeper sur build) ; ailleurs, PyPI. Les fichiers servis sont ceux de PyPI : --require-hashes tient.
ARG PIP_INDEX_URL=https://pypi.org/simple/
# Délai des clients : la CI passe 300 s — un amont
# muet fait servir l'index périmé du cache en ~30 s. Défauts = ceux de pip et uv.
ARG PIP_DEFAULT_TIMEOUT=15
ARG UV_HTTP_TIMEOUT=30
# OpenShift (UID arbitraire, GID 0) : chemins inscriptibles en 10001:0, g=u (registre F9.5, 2026-10-10).
RUN pip install --no-cache-dir --root-user-action=ignore --no-deps --require-hashes \
        --only-binary=:all: -r /tmp/requirements.lock \
    && pip check \
    && rm /tmp/requirements.lock \
    && groupadd -g 10001 graal \
    && useradd -u 10001 -g graal -d /home/graal -m -s /bin/bash graal \
    && mkdir -p /models \
    && chown -R 10001:0 /models /home/graal \
    && chmod -R g=u /models /home/graal

ENV HOME=/home/graal \
    MLSERVER_HOST=127.0.0.1 \
    MLSERVER_HTTP_PORT=8080 \
    MLSERVER_GRPC_PORT=8081 \
    MLSERVER_METRICS_PORT=8082 \
    MLSERVER_METRICS_DIR=/tmp/mlserver-metrics
WORKDIR /home/graal
USER 10001:10001

EXPOSE 8080 8081
ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["mlserver", "start", "/models"]
