# SPDX-License-Identifier: Apache-2.0
# sas — runtime du type de job `sas` : graal-sas, exécution d'un sous-ensemble publié du langage SAS SANS
# licence SAS (docs/adr/0052-programmes-sas-sans-licence.md). Python 3.11 + pandas (étape DATA, PROC),
# DuckDB (PROC SQL), pyiceberg (LIBNAME ICEBERG par la façade REST de graal-api, ADR 0029), s3fs (LIBNAME
# S3), psycopg2 (LIBNAME POSTGRES/JDBC). SAS est une marque de SAS Institute Inc. ; aucune partie de SAS
# n'est dans cette image.
#
# Contrat pod (§6.4) : tini en PID 1, curl, uid/gid 10001, écritures dans /tmp, HOME et /workspace.
# Le programme arrive par la ConfigMap du run (/workspace/program.sas) ; sas.run.sh fait
# `exec graal-sas run …` : le code de sortie du moteur (0/1/2/3) est celui du conteneur.
FROM python:3.11-slim-bookworm@sha256:a36c24f9cbdf4fd0f52d67f0823eeac19c2028c637cecc392d97f980d4fec56b

# perl-base : la base épinglée porte 5.36.0-7+deb12u3 (CVE-2026-13221, CVE-2026-42496, CVE-2026-8376,
# CRITICAL, Trivy du 2026-10-19) ; deb12u4 les corrige. Sans elle, le scan bloquant refuse l'image.
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-1+b3 \
        curl=7.88.1-10+deb12u15 \
        perl-base=5.36.0-7+deb12u4 \
    && rm -rf /var/lib/apt/lists/*

# Verrou complet à empreintes (requirements.in -> requirements.lock), roues uniquement, rien hors verrou.
COPY requirements.lock /tmp/requirements.lock
# Même correctif de signature distante que l'image python (pyiceberg 0.12.0, course entre threads).
COPY patch_pyiceberg_signer.py test_signer_race.py /tmp/
# Index PyPI : la CI (`kaniko-build` du catalogue) passe le cache de la plateforme (Artifact
# Keeper sur build) ; ailleurs, PyPI. Les fichiers servis sont ceux de PyPI : --require-hashes tient.
ARG PIP_INDEX_URL=https://pypi.org/simple/
# Délai des clients : la CI passe 300 s — un amont
# muet fait servir l'index périmé du cache en ~30 s. Défauts = ceux de pip et uv.
ARG PIP_DEFAULT_TIMEOUT=15
ARG UV_HTTP_TIMEOUT=30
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
    && chown 10001:10001 /workspace

# Le moteur, en lecture seule pour 10001 ; le banc de conformité rejoué AU BUILD : une image dont le
# corpus n'est pas vert ne se construit pas.
COPY graal_sas /usr/local/lib/python3.11/site-packages/graal_sas
COPY corpus /opt/graal-sas/corpus
# Les dates SAS arrivent au lac en vraies dates (date32, timestamp), et LIBNAME ICEBERG ouvre `properties`
# (Polaris en mode rest) : rejoués au build eux aussi.
COPY test_arrow_dates.py test_iceberg_config.py /tmp/
RUN printf '#!/bin/sh\nexec python3 -I -m graal_sas "$@"\n' > /usr/local/bin/graal-sas \
    && chmod 0755 /usr/local/bin/graal-sas \
    && python3 -m compileall -q /usr/local/lib/python3.11/site-packages/graal_sas \
    && cd /opt/graal-sas && python3 -I -m graal_sas.conformance corpus \
    && python3 -I /tmp/test_arrow_dates.py && python3 -I /tmp/test_iceberg_config.py \
    && rm /tmp/test_arrow_dates.py /tmp/test_iceberg_config.py

ENV HOME=/home/graal \
    PYTHONDONTWRITEBYTECODE=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1
WORKDIR /home/graal
USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["graal-sas", "version"]
