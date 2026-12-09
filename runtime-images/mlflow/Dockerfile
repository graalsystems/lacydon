# SPDX-License-Identifier: Apache-2.0
# mlflow — le serveur de suivi MLflow OSS de la plateforme, DERRIÈRE graal-api
# (décision D3 de Vincent, revue docs/revue/2026-09-28.md R2.7).
# MLflow 3.16.1, Apache-2.0.
#
# Contrat (deploy/graal, composant `mlflow`) :
#   - JAMAIS exposé : seul graal-api le joint, par son proxy `/mlflow/{tenant}/{project}/**`
#     qui authentifie le jeton graal et impose le projet (tag `graal.project`) ;
#   - magasin de métadonnées = PostgreSQL, base dédiée `mlflow` du cluster Zalando
#     (MLFLOW_BACKEND_STORE_URI SANS mot de passe : libpq lit PGPASSWORD, posé par le chart
#     depuis le Secret de l'opérateur — le mot de passe n'apparaît ni dans la ligne de
#     commande ni dans le journal) ;
#   - artefacts = S3 (RGW), un bucket dédié (MLFLOW_ARTIFACTS_DESTINATION=s3://<bucket>/…),
#     servis PAR le serveur (`--serve-artifacts`) : le client n'a jamais de clé S3 ;
#   - rien n'est écrit hors de /tmp : compatible readOnlyRootFilesystem.
#
# Dépendances : requirements.in (intentions) -> requirements.lock (verrou complet à
# empreintes généré par `uv pip compile --generate-hashes`, commande en tête du fichier),
# installé en --no-deps --require-hashes --only-binary=:all: puis `pip check`.
FROM python:3.12-slim-trixie@sha256:f77ac9e44ae96ef2c90b8053ea08c31f8be030f824196b0ae4db6d462c84e51f

LABEL org.opencontainers.image.title="graal-runtime/mlflow" \
      org.opencontainers.image.licenses="Apache-2.0"

ARG DEBIAN_FRONTEND=noninteractive
# libbrotli1 1.1.0-2+deb13u1 (sécurité Debian) : CVE-2026-111497, CRITICAL (débordement du décodeur) ;
# épinglé le 2026-11-07, l'exception de .trivyignore.yaml expire le 2026-11-21.
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-3+b8 \
        curl=8.14.1-2+deb13u7 \
        libbrotli1=1.1.0-2+deb13u1 \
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
    && chown -R 10001:0 /home/graal \
    && chmod -R g=u /home/graal

COPY --chmod=0755 graal-mlflow.sh /usr/local/bin/graal-mlflow

ENV HOME=/home/graal \
    PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    MPLCONFIGDIR=/tmp/matplotlib \
    TMPDIR=/tmp \
    MLFLOW_HOST=0.0.0.0 \
    MLFLOW_PORT=5000 \
    MLFLOW_WORKERS=2
WORKDIR /home/graal
USER 10001:10001

EXPOSE 5000
ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["/usr/local/bin/graal-mlflow"]
