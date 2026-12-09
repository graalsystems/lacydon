# SPDX-License-Identifier: Apache-2.0
# python-ml — runtime des jobs tensorflow, pytorch et xgboost (docs/design/
# orchestrateur-runs.md §3.10, §3.11, §3.13 ; C16), variante CPU. Contenu : TensorFlow,
# torch (CPU), xgboost, scikit-learn, LightGBM, MLflow — mêmes versions que
# python-ml-gpu (voir requirements.in). Le résolveur suffixe « -gpu » quand le job
# demande un GPU (§2.6). Conventions : runtime-images/README.md. Smoke : smoke.sh.
FROM python:3.12-slim-trixie@sha256:f77ac9e44ae96ef2c90b8053ea08c31f8be030f824196b0ae4db6d462c84e51f

# tini : PID 1 (§6.4) ; curl : init unseal (§6.3) ; libgomp1 : OpenMP, exigé par les
# roues LightGBM et xgboost. Paquets Debian 13 épinglés au 2026-09-28.
# libbrotli1 1.1.0-2+deb13u1 (sécurité Debian) : CVE-2026-111497, CRITICAL (débordement du décodeur) ;
# épinglé le 2026-11-07, l'exception de .trivyignore.yaml expire le 2026-11-21.
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-3+b8 \
        curl=8.14.1-2+deb13u7 \
        libbrotli1=1.1.0-2+deb13u1 \
        libgomp1=14.2.0-19 \
    && rm -rf /var/lib/apt/lists/*

# Verrou complet, sha256 vérifiés, roues uniquement. torch+cpu vient de l'index CPU de
# PyTorch : le hash du verrou vaut pour les deux index (pip refuse tout fichier dont le
# sha256 n'est pas listé, quel que soit l'index qui le sert).
COPY requirements.lock /tmp/requirements.lock
# Index PyPI : la CI (`kaniko-build` du catalogue) passe le cache de la plateforme (Artifact
# Keeper sur build) ; ailleurs, PyPI. Les fichiers servis sont ceux de PyPI : --require-hashes tient.
ARG PIP_INDEX_URL=https://pypi.org/simple/
# Délai des clients : la CI passe 300 s — un amont
# muet fait servir l'index périmé du cache en ~30 s. Défauts = ceux de pip et uv.
ARG PIP_DEFAULT_TIMEOUT=15
ARG UV_HTTP_TIMEOUT=30
# Index PyTorch : le dépôt `pytorch-cpu` du cache quand PIP_INDEX_URL est le dépôt `pypi-org`
# d'Artifact Keeper (la CI), download.pytorch.org sinon. Dérivé, pas un 2e build-arg : la
# tâche kaniko-build du catalogue ne passe que PIP_INDEX_URL. Mêmes fichiers, même sha256.
RUN set -e; \
    case "${PIP_INDEX_URL}" in \
        */pypi/pypi-org/simple/) torch_index="${PIP_INDEX_URL%pypi-org/simple/}pytorch-cpu/simple/" ;; \
        *) torch_index=https://download.pytorch.org/whl/cpu ;; \
    esac; \
    pip install --no-cache-dir --root-user-action=ignore --no-deps --require-hashes \
        --only-binary=:all: --extra-index-url "${torch_index}" \
        -r /tmp/requirements.lock \
    && pip check \
    && rm /tmp/requirements.lock

# OpenShift (UID arbitraire, GID 0) : chemins inscriptibles en 10001:0, g=u (registre F9.5, 2026-10-10).
RUN groupadd -g 10001 graal \
    && useradd -u 10001 -g 10001 -d /home/graal -m -s /bin/bash graal \
    && mkdir -p /workspace \
    && chown -R 10001:0 /workspace /home/graal \
    && chmod -R g=u /workspace /home/graal

# TF_CPP_MIN_LOG_LEVEL=1 : masque les INFO de TensorFlow (pas les WARNING ni les erreurs).
# MPLCONFIGDIR : matplotlib (tiré par MLflow) écrit son cache dans /tmp, pas dans HOME
# (racine en lecture seule). GIT_PYTHON_REFRESH=quiet : MLflow embarque GitPython mais
# l'image n'a pas git ; sans cela, chaque run journalise trois avertissements.
ENV HOME=/home/graal \
    PYTHONUNBUFFERED=1 \
    PYTHONDONTWRITEBYTECODE=1 \
    PIP_NO_CACHE_DIR=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1 \
    TF_CPP_MIN_LOG_LEVEL=1 \
    MPLCONFIGDIR=/tmp/matplotlib \
    GIT_PYTHON_REFRESH=quiet
WORKDIR /workspace
# La version lisible de l'image. La CI publie des tags de SHA seulement
# (registry.example.com/graal-runtime/<nom>:<SHA du commit>) : c'est ici qu'on la lit.
LABEL org.opencontainers.image.version="2026-09-28" \
      org.opencontainers.image.title="graal python-ml (CPU)" \
      org.opencontainers.image.source="https://github.com/graalsystems/lacydon"

USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "--"]
CMD ["python3"]
