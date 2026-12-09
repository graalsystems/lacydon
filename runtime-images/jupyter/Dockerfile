# SPDX-License-Identifier: Apache-2.0
# jupyter — workspace notebook (remplace docker.io/graalsystems/jupyter ; §4.2 de
# docs/design/orchestrateur-runs.md). Le scheduler legacy ne surcharge ni command ni args (il
# compte sur start-notebook.py) ; l'orchestrateur passe en args
# `start-notebook.py --ServerApp.ip=127.0.0.1 --ServerApp.base_url=/w/<id>/ --IdentityProvider.token=''`.
#
# Conventions (runtime-images/README.md) :
# - uid 10001, gid 100 (`users`) : SEULE exception de gid du dossier. docker-stacks partage
#   $HOME et $CONDA_DIR par le groupe `users` (bit setgid) ; on renumérote l'uid et on garde
#   ce groupe plutôt que de casser le mécanisme amont (voir la section jupyter du README) ;
# - PID 1 = /usr/bin/tini -g (§6.4), puis start.sh de docker-stacks : ENTRYPOINT rendu
#   explicite ici (il était hérité du socle, invisible à la lecture de ce fichier) ;
# - tini et curl sont des paquets Ubuntu 26.04 du socle, figés par son digest : leurs
#   versions sont VÉRIFIÉES au build (échec franc si le socle change) ;
# - ajouts pip par un verrou à empreintes (requirements.lock), --no-deps : rien d'autre.
# Smoke : smoke.sh.
# Socle 2026-11-02 (relevé le 2026-11-07) : Ubuntu 26.04, Python 3.13.18. Il corrige de lui-même ce que
# l'image corrigeait sur le socle 2026-09-21 (certifi, pillow, pip, linux-libc-dev) et ce qui y était
# apparu depuis (Brotli CVE-2026-111497, crate zip de py-rattler CVE-2026-115905) : voir requirements.in.
FROM quay.io/jupyter/scipy-notebook:2026-11-02@sha256:a8dd44932e91a6fa942c1b9976d0322302bfaf1d8c2f41b0bacc5f775cc94ce6

USER root

# jovyan possède $HOME et $CONDA_DIR (setgid groupe "users", pattern docker-stacks) ;
# on change l'uid puis on reprend la propriété des fichiers déjà créés à l'uid 1000.
# OpenShift (UID arbitraire, GID 0) : chemins inscriptibles en 10001:0, g=u (registre F9.5, 2026-10-10).
# Le processus reste 10001:100 (USER) ; le setgid des répertoires transmet désormais le groupe 0.
# linux-libc-dev (en-têtes du noyau, tirés par libc6-dev du socle) : 7.0.0-42.42 -> 7.0.0-44.44 -> 7.0.0-48.48 (2026-12-09 : 44.44 retiré du dépôt Ubuntu)
# (resolute-updates, relevé le 2026-12-05 ; 7.0.0-43.43, épinglée le 2026-11-11 pour CVE-2026-90162, -98432,
# -98725 et -98805, n'est plus servie par le dépôt). Version VÉRIFIÉE : échec franc si le
# dépôt avance (réépingler alors à la version courante, `apt-cache policy` au digest du FROM).
RUN apt-get update \
    && apt-get install -y --no-install-recommends --only-upgrade linux-libc-dev=7.0.0-48.48 \
    && test "$(dpkg-query -W -f='${Version}' linux-libc-dev)" = "7.0.0-48.48" \
    && rm -rf /var/lib/apt/lists/*
# PyTables retiré (2026-12-05) : CVE-2026-134019 (CRITICAL, exécution de code à l'ouverture d'un fichier
# HDF5 piégé : attributs dépicklés automatiquement), 3.11.1 et antérieures, sans version corrigée. Rien dans
# l'image n'en dépend (`pip show tables` : Required-by vide) ; seul effet : `pandas.read_hdf`/`HDFStore`
# indisponibles. `--force` ne retire QUE ce paquet. Le remettre quand une version corrigée sort.
RUN conda remove -y --force pytables \
    && conda clean -afy \
    && ! python -c 'import tables' 2>/dev/null \
    && ! ls /opt/conda/lib/python3*/site-packages/ | grep -q '^tables'
RUN usermod -u 10001 jovyan \
    && chown -R 10001:0 /home/jovyan /opt/conda \
    && chmod -R g=u /home/jovyan /opt/conda \
    && test -x /usr/bin/tini \
    && test "$(dpkg-query -W -f='${Version}' tini)" = "0.19.0-6" \
    && test "$(dpkg-query -W -f='${Version}' curl)" = "8.18.0-1ubuntu2.8"

USER 10001:100
ENV NB_UID=10001 NB_USER=jovyan HOME=/home/jovyan

# Ajouts : mlflow, trino, boto3, duckdb, pyiceberg. Verrou des SEULS paquets absents du socle (53),
# résolu contre base-installed.txt (un seul paquet du socle remplacé : python-dateutil, voir requirements.in) ; chaque roue
# vérifiée par son sha256, roues seulement, --no-deps ; `pip check` sur l'ensemble.
# pyiceberg (lot 0 du catalogue, 2026-10-19 ; jobs notebook) : même correctif de la signature distante que
# les images python, spark-py, dask et ray (patch_pyiceberg_signer.py), prouvé au build par
# test_signer_race.py ; le build échoue si pyiceberg change de version.
COPY --chown=10001:100 requirements.lock /tmp/requirements.lock
# Index PyPI : la CI (`kaniko-build` du catalogue) passe le cache de la plateforme (Artifact
# Keeper sur build) ; ailleurs, PyPI. Les fichiers servis sont ceux de PyPI : --require-hashes tient.
ARG PIP_INDEX_URL=https://pypi.org/simple/
# Délai des clients : la CI passe 300 s — un amont
# muet fait servir l'index périmé du cache en ~30 s. Défauts = ceux de pip et uv.
ARG PIP_DEFAULT_TIMEOUT=15
ARG UV_HTTP_TIMEOUT=30
COPY --chown=10001:100 patch_pyiceberg_signer.py test_signer_race.py /tmp/
RUN pip install --no-cache-dir --no-deps --require-hashes --only-binary=:all: \
        -r /tmp/requirements.lock \
    && pip check \
    && python3 /tmp/patch_pyiceberg_signer.py \
    && python3 /tmp/test_signer_race.py \
    && rm /tmp/requirements.lock /tmp/patch_pyiceberg_signer.py /tmp/test_signer_race.py

ENTRYPOINT ["/usr/bin/tini", "-g", "--", "start.sh"]
CMD ["start-notebook.py"]
