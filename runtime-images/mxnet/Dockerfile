# SPDX-License-Identifier: Apache-2.0
# mxnet — runtime des jobs MXNet (docs/design/orchestrateur-runs.md §3.12, D-O5).
#
# ⚠ IMAGE FIGÉE, PROJET RETIRÉ. Apache MXNet est passé à l'Apache Attic (2023) : plus
# aucune version, plus aucun correctif, y compris de sécurité. 1.9.1 est la dernière
# version publiée ; elle ne connaît que Python <= 3.8 côté roues testées, et Python 3.8
# est lui-même en fin de vie (octobre 2024). Cette image n'existe que pour faire tourner
# des jobs mxnet hérités ; aucun nouveau job ne devrait la viser. Voir runtime-images/
# README.md (avertissement) et D-O5.
#
# Rôles ps-lite (scheduler, server, worker) : même image, DMLC_ROLE posé par
# l'entrypoint du run. Conventions : runtime-images/README.md. Smoke : smoke.sh.
FROM python:3.8-slim-bookworm@sha256:1d52838af602b4b5a831beb13a0e4d073280665ea7be7f69ce2382f29c5a613f

# tini : PID 1 (§6.4) ; curl : init unseal (§6.3) ; libgomp1 et libquadmath0 : exigés
# par libmxnet.so (la roue embarque libopenblas et libgfortran.so.3, pas ces deux-là ;
# vérifié par ldd). Paquets Debian 12 épinglés au 2026-09-28.
# Le socle python:3.8 est GELÉ (Debian 12.7, plus aucune image publiée) : ses paquets ne suivent
# plus les correctifs de sécurité. Montés ici à la version Debian courante (2026-10-15), épinglée :
# libgnutls30 (CVE-2026-33845 et CVE-2026-42010, CRITICAL, PipelineRun runtime-mxnet-svx2m) ;
# libssl3/openssl 3.0.14 -> 3.0.22, dont l'exception CVE-2026-31789 expire le 2026-10-16.
# libbrotli1 1.0.9-2+deb12u1 (sécurité Debian) : CVE-2026-111497, CRITICAL (débordement du décodeur) ;
# épinglé le 2026-11-07, l'exception de .trivyignore.yaml expire le 2026-11-21.
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-1+b3 \
        curl=7.88.1-10+deb12u15 \
        libbrotli1=1.0.9-2+deb12u1 \
        libgomp1=12.2.0-14+deb12u1 \
        libquadmath0=12.2.0-14+deb12u1 \
        libgnutls30=3.7.9-2+deb12u7 \
        libssl3=3.0.22-1~deb12u2 \
        openssl=3.0.22-1~deb12u2 \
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

ENV HOME=/home/graal \
    PYTHONUNBUFFERED=1 \
    PYTHONDONTWRITEBYTECODE=1 \
    PIP_NO_CACHE_DIR=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1
WORKDIR /workspace
USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "--"]
CMD ["python3"]
