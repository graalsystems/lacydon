# SPDX-License-Identifier: Apache-2.0
# polars-duckdb — runtime des jobs low-code exportés en `polars` et en `duckdb` (2026-10-27).
#
# Image DÉDIÉE plutôt qu'un ajout à `python` (choix argumenté dans runtime-images/README.md,
# « polars-duckdb ») : le code généré n'importe que polars ou duckdb (rien de pandas, s3fs, pyiceberg,
# mlflow, pilotes SQL) ; l'image reste petite, sa surface de CVE se limite à deux roues autonomes
# (Rust, C++, aucune bibliothèque système) et à l'extension httpfs ; elle se reconstruit, se scanne
# et se signe sans toucher à `python`, que tirent tous les jobs Python.
#
# Le run reprend le chemin des jobs python (`python.run.sh` : bash, `pip3 install --no-index` du
# requirements.txt de l'archive, puis `python3 src/code.py`) ; le code arrive par l'init-container
# low-code. tini en PID 1, curl (convention des images, init `unseal`).
FROM python:3.11-slim-bookworm@sha256:a36c24f9cbdf4fd0f52d67f0823eeac19c2028c637cecc392d97f980d4fec56b

# Paquets Debian 12 épinglés (mêmes versions que l'image python, même digest de base).
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-1+b3 \
        curl=7.88.1-10+deb12u15 \
    && rm -rf /var/lib/apt/lists/*

# Index PyPI : la CI (`kaniko-build` du catalogue) passe le cache de la plateforme (Artifact Keeper sur
# build) ; ailleurs, PyPI. Les fichiers servis sont ceux de PyPI : --require-hashes tient.
ARG PIP_INDEX_URL=https://pypi.org/simple/
# Délai des clients : la CI passe 300 s — un amont
# muet fait servir l'index périmé du cache en ~30 s. Défauts = ceux de pip et uv.
ARG PIP_DEFAULT_TIMEOUT=15
ARG UV_HTTP_TIMEOUT=30
COPY requirements.lock /tmp/requirements.lock

# Extension DuckDB `httpfs` (lecture et écriture S3) PRÉINSTALLÉE : graal-run n'a pas de sortie réseau,
# et le lanceur généré ne fait jamais d'INSTALL (autoinstall coupé, extension_directory lu dans
# GRAAL_DUCKDB_EXTENSION_DIRECTORY). Fichier publié par DuckDB pour CETTE version (v1.5.6, linux_amd64),
# vérifié deux fois : sha256 figé ici (relevé le 2026-10-27), puis signature de DuckDB vérifiée au
# LOAD (allow_unsigned_extensions reste faux) dans le contrôle de build ci-dessous.
ARG DUCKDB_VERSION=v1.5.6
ARG HTTPFS_SHA256=19e6906934a845487c96f9c94beee250c71e32bb9be260eb27ad96939a1df5f0
ENV GRAAL_DUCKDB_EXTENSION_DIRECTORY=/opt/duckdb/extensions

# Un seul RUN : installation, extension, contrôles et droits dans la même couche.
# OpenShift (UID arbitraire, GID 0) : chemins inscriptibles en 10001:0, g=u (registre F9.5).
RUN pip3 install --no-cache-dir --root-user-action=ignore --no-deps --require-hashes \
        --only-binary=:all: -r /tmp/requirements.lock \
    && pip3 check \
    && rm /tmp/requirements.lock \
    && mkdir -p "${GRAAL_DUCKDB_EXTENSION_DIRECTORY}/${DUCKDB_VERSION}/linux_amd64" \
    && cd "${GRAAL_DUCKDB_EXTENSION_DIRECTORY}/${DUCKDB_VERSION}/linux_amd64" \
    && curl -fsSL -o httpfs.duckdb_extension.gz \
        "https://extensions.duckdb.org/${DUCKDB_VERSION}/linux_amd64/httpfs.duckdb_extension.gz" \
    && printf '%s  %s\n' "${HTTPFS_SHA256}" httpfs.duckdb_extension.gz | sha256sum -c - \
    && gunzip httpfs.duckdb_extension.gz \
    && chmod 0644 httpfs.duckdb_extension \
    && cd / \
    && python3 -c "import duckdb, os; c = duckdb.connect(config={'extension_directory': os.environ['GRAAL_DUCKDB_EXTENSION_DIRECTORY'], 'autoinstall_known_extensions': False}); c.execute('LOAD httpfs'); assert duckdb.__version__ == os.environ['DUCKDB_VERSION'][1:], duckdb.__version__; print('httpfs', c.sql(\"select loaded from duckdb_extensions() where extension_name = 'httpfs'\").fetchone())" \
    && python3 -c "import polars; print('polars', polars.__version__)" \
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
