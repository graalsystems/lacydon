# SPDX-License-Identifier: Apache-2.0
# torchserve — serving des modèles PyTorch (docs/design/orchestrateur-runs.md §4.3 ;
# catalogue §3.27). TorchServe 0.12.0 + torch-model-archiver 0.12.0, Apache-2.0, sur
# Python 3.12 (Debian 13) + JRE 21 Temurin (frontal Java de TorchServe) + torch CPU 2.14.0.
#
# ATTENTION : le dépôt pytorch/serve est ARCHIVÉ (août 2025) ; 0.12.0 (septembre 2024)
# est la dernière version, plus aucun correctif ne viendra. L'image officielle
# pytorch/torchserve:0.12.0-cpu n'est pas reprise : Ubuntu 20.04 et Python 3.9, tous deux
# hors support, et torch < 2.6 (CVE-2025-32434 sur torch.load).
#
# Contrat (§4.3) : `torchserve --start --foreground --model-store /models`, inférence sur
# 127.0.0.1:8080 (config.properties), derrière `guard` (8443). Jeton TorchServe coupé
# (l'authentification est celle de `guard`), pas d'API d'enregistrement de modèle.
# Journaux, métriques et extraction des .mar dans /tmp, pas d'instantané de configuration
# (--ncs) : compatible readOnlyRootFilesystem.
#
# Dépendances : deux verrous à empreintes (`uv pip compile --generate-hashes`), UN index
# chacun — pas de résolution croisée, donc pas de confusion de dépendances possible :
#   torch.in -> torch.lock : torch+cpu seul, index CPU de PyTorch seul (--no-deps) ;
#   requirements.in -> requirements.lock : tout le reste (dépendances de torch comprises),
#   PyPI seul.
# Installés en --no-deps --require-hashes --only-binary=:all:, puis `pip check` (qui
# vérifie aussi que les dépendances de torch sont satisfaites).
FROM eclipse-temurin:21.0.13.1_2-jre@sha256:6685f53f44eb3e4878625c6995e05384066e9d400df2eb18fcc7888740492ec7 AS jre
FROM python:3.12-slim-trixie@sha256:f77ac9e44ae96ef2c90b8053ea08c31f8be030f824196b0ae4db6d462c84e51f

LABEL org.opencontainers.image.title="graal-runtime/torchserve" \
      org.opencontainers.image.licenses="Apache-2.0"

ARG DEBIAN_FRONTEND=noninteractive
# libbrotli1 1.1.0-2+deb13u1 (sécurité Debian) : CVE-2026-111497, CRITICAL (débordement du décodeur) ;
# épinglé le 2026-11-07 (correctif publié : plus d'exception dans .trivyignore.yaml depuis #696).
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-3+b8 \
        curl=8.14.1-2+deb13u7 \
        libbrotli1=1.1.0-2+deb13u1 \
    && rm -rf /var/lib/apt/lists/*

# JRE 21 : Temurin 21.0.13.1, copié de l'image officielle épinglée par digest (avant : Azul Zulu 21.0.13.0.3 en
# archive, retenu le 2026-11-10 pour CVE-2026-114820 quand Temurin n'avait que 21.0.13+9). PAS
# openjdk-21-jre-headless de Debian. ANGLE MORT : trivy ne voit pas un JRE posé hors gestionnaire de paquets ;
# sa veille CVE est manuelle (avis OpenJDK).
# CVE-2026-114938 (CRITICAL, OpenJDK, compilateur JIT sur x86-64 AVX-512 VBMI) : JDK du 2026-11-17 au moins
# (11.0.33.1, 17.0.21.1, 21.0.13.1, 25.0.5.1). Garde : le build échoue si la JVM n'est pas à cette version.
# Zulu 21.0.13.0.3 (archive) est touché : JRE Temurin 21.0.13.1 copié depuis l'image officielle (digest épinglé).
ENV JAVA_HOME=/opt/java/openjdk
ENV PATH="${JAVA_HOME}/bin:${PATH}"
COPY --from=jre /opt/java/openjdk /opt/java/openjdk
RUN java -version 2>&1 | grep -q 'version "21\.0\.13\.1' || { echo "JDK attendu 21.0.13.1" >&2; java -version >&2; exit 1; }

COPY torch.lock requirements.lock /tmp/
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
# OpenShift (UID arbitraire, GID 0) : chemins inscriptibles en 10001:0, g=u (registre F9.5, 2026-10-10).
RUN set -e; \
    case "${PIP_INDEX_URL}" in \
        */pypi/pypi-org/simple/) torch_index="${PIP_INDEX_URL%pypi-org/simple/}pytorch-cpu/simple/" ;; \
        *) torch_index=https://download.pytorch.org/whl/cpu ;; \
    esac; \
    pip install --no-cache-dir --root-user-action=ignore --no-deps --require-hashes \
        --only-binary=:all: --index-url "${torch_index}" \
        -r /tmp/torch.lock \
    && pip install --no-cache-dir --root-user-action=ignore --no-deps --require-hashes \
        --only-binary=:all: --index-url "${PIP_INDEX_URL}" \
        -r /tmp/requirements.lock \
    && pip check \
    && rm /tmp/torch.lock /tmp/requirements.lock \
    && groupadd -g 10001 graal \
    && useradd -u 10001 -g graal -d /home/graal -m -s /bin/bash graal \
    && mkdir -p /models \
    && chown -R 10001:0 /models /home/graal \
    && chmod -R g=u /models /home/graal

COPY config.properties /etc/torchserve/config.properties

ENV HOME=/home/graal \
    TEMP=/tmp \
    LOG_LOCATION=/tmp/torchserve/logs \
    METRICS_LOCATION=/tmp/torchserve/logs
WORKDIR /home/graal
USER 10001:10001

EXPOSE 8080
ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["torchserve", "--start", "--foreground", "--model-store", "/models", \
     "--ts-config", "/etc/torchserve/config.properties", "--ncs", "--disable-token-auth"]
