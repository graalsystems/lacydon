# SPDX-License-Identifier: Apache-2.0
# python — runtime des jobs Python (type `python`, et `lowcode` en mode pandas ;
# orchestrateur-runs.md §3.1, §3.27). Remplace graalsystems/python:3.9-release-2.
# Ajouts : pyiceberg (ADR 0020) et le client MLflow épinglé (requirements.in),
# tini en PID 1 (/usr/bin/tini, §6.4) et curl (init `unseal`, script
# `s3-credentials`, §6.3). L'entrypoint du run n'est PAS dans l'image : il vient de
# la ConfigMap `r-<clé>-run` (§3.1).
#
# pip à l'exécution, sans root, dans les deux modes du pod :
# - rootfs inscriptible (le pod d'aujourd'hui, run.sh legacy) : site-packages et
#   /usr/local/bin appartiennent à 10001, un `pip3 install` nu fonctionne ;
# - readOnlyRootFilesystem : `pip3 install --user …` écrit dans $HOME/.local, déjà
#   sur sys.path (site utilisateur) et sur PATH (bin). Pas de PIP_USER=1 imposé :
#   il casserait tout `pip install` dans un venv créé par l'utilisateur.
FROM python:3.11-slim-bookworm@sha256:a36c24f9cbdf4fd0f52d67f0823eeac19c2028c637cecc392d97f980d4fec56b

# Paquets Debian 12 épinglés (relevés le 2026-09-28 sur ce digest).
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-1+b3 \
        curl=7.88.1-10+deb12u15 \
    && rm -rf /var/lib/apt/lists/*

# Dépendances Python : verrou complet (transitif, pip compris), chaque fichier vérifié
# par son sha256 (--require-hashes), roues uniquement (--only-binary : aucune
# construction qui tirerait des dépendances de build non vérifiées), --no-deps : rien
# hors du verrou. requirements.in -> requirements.lock (commande en tête du verrou).
COPY requirements.lock /tmp/requirements.lock
# Correctif de la signature distante de pyiceberg 0.12.0 (course entre threads, 403 `anonymous` sur
# RGW au second append — voir patch_pyiceberg_signer.py), prouvé au build par test_signer_race.py.
COPY patch_pyiceberg_signer.py test_signer_race.py /tmp/
# Index PyPI : la CI (`kaniko-build` du catalogue) passe le cache de la plateforme (Artifact
# Keeper sur build) ; ailleurs, PyPI. Les fichiers servis sont ceux de PyPI : --require-hashes tient.
ARG PIP_INDEX_URL=https://pypi.org/simple/
# Délai des clients : la CI passe 300 s — un amont
# muet fait servir l'index périmé du cache en ~30 s. Défauts = ceux de pip et uv.
ARG PIP_DEFAULT_TIMEOUT=15
ARG UV_HTTP_TIMEOUT=30
# Un seul RUN : le chown se fait dans la même couche que l'installation (pas de
# duplication de site-packages dans une couche de plus).
# OpenShift (UID arbitraire, GID 0) : chemins inscriptibles en 10001:0, g=u (registre F9.5, 2026-10-10).
RUN pip3 install --no-cache-dir --root-user-action=ignore --no-deps --require-hashes \
        --only-binary=:all: -r /tmp/requirements.lock \
    && pip3 check \
    && rm /tmp/requirements.lock \
    && python3 /tmp/patch_pyiceberg_signer.py \
    && python3 /tmp/test_signer_race.py \
    && rm /tmp/patch_pyiceberg_signer.py /tmp/test_signer_race.py \
    && groupadd -g 10001 graal \
    && useradd -u 10001 -g graal -d /home/graal -m -s /bin/bash graal \
    && mkdir -p /workspace \
    && chown -R 10001:0 /workspace /home/graal \
    && chmod -R g=u /workspace /home/graal \
    && chown -R 10001:0 /usr/local/lib/python3.11/site-packages /usr/local/bin \
    && chmod -R g=u /usr/local/lib/python3.11/site-packages /usr/local/bin

ENV HOME=/home/graal \
    PATH=/home/graal/.local/bin:$PATH \
    PIP_DISABLE_PIP_VERSION_CHECK=1
WORKDIR /home/graal
USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["python3"]
