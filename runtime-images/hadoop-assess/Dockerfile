# SPDX-License-Identifier: Apache-2.0
# hadoop-assess — évaluation d'un parc Hadoop (ADR 0105, lot H6) : un run de la PLATEFORME, en lecture seule,
# qui interroge ResourceManager, JobHistory, Oozie, WebHDFS et Ranger par leurs API REST et imprime le rapport
# (GRAAL_RUN_REPORT) et son résumé (GRAAL_RUN_RESULTS). Bibliothèque standard de Python seulement : aucun paquet
# pip, donc aucun verrou. HTTP par curl, dont le SPNEGO (GSS-API de MIT krb5) lit le ticket que l'init-container
# kinit du run a écrit (KRB5CCNAME) : jamais la keytab, qui ne quitte pas l'init-container.
# Conventions : runtime-images/README.md. Smoke : smoke.sh.
FROM python:3.12-slim-trixie@sha256:f77ac9e44ae96ef2c90b8053ea08c31f8be030f824196b0ae4db6d462c84e51f

# tini : PID 1 (§6.4) ; curl (avec GSS-API/SPNEGO : libcurl de Debian lie libgssapi-krb5-2). Paquets Debian 13
# épinglés comme ceux d'airflow (2026-09-28).
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-3+b8 \
        curl=8.14.1-2+deb13u7 \
    && rm -rf /var/lib/apt/lists/* \
    && curl --version | grep -q SPNEGO

COPY graal_hadoop_assess /opt/graal/graal_hadoop_assess

# OpenShift (UID arbitraire, GID 0) : chemins inscriptibles en 10001:0, g=u (registre F9.5, 2026-10-10).
RUN groupadd -g 10001 graal \
    && useradd -u 10001 -g 10001 -d /home/graal -m -s /bin/bash graal \
    && mkdir -p /workspace \
    && chown -R 10001:0 /workspace /home/graal \
    && chmod -R g=u /workspace /home/graal \
    && python3 -m compileall -q /opt/graal/graal_hadoop_assess

ENV HOME=/home/graal \
    PYTHONUNBUFFERED=1 \
    PYTHONDONTWRITEBYTECODE=1 \
    PYTHONPATH=/opt/graal
WORKDIR /workspace
USER 10001:10001

LABEL org.opencontainers.image.title="graal hadoop-assess" \
      org.opencontainers.image.version="0.1.0"

ENTRYPOINT ["/usr/bin/tini", "--"]
CMD ["python3", "-m", "graal_hadoop_assess"]
