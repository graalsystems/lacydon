# SPDX-License-Identifier: Apache-2.0
# hadoop-assess: assessment of a Hadoop estate (ADR 0105, lot H6): a PLATFORM run, read only,
# that queries ResourceManager, JobHistory, Oozie, WebHDFS and Ranger through their REST APIs and prints
# the report (GRAAL_RUN_REPORT) and its summary (GRAAL_RUN_RESULTS). Python standard library only: no pip
# package, hence no lock. HTTP through curl, whose SPNEGO (MIT krb5 GSS-API) reads the ticket that the run's
# kinit init container wrote (KRB5CCNAME): never the keytab, which does not leave the init container.
# Conventions: runtime-images/README.md. Smoke: smoke.sh.
FROM python:3.12-slim-trixie@sha256:f77ac9e44ae96ef2c90b8053ea08c31f8be030f824196b0ae4db6d462c84e51f

# tini: PID 1 (§6.4); curl (with GSS-API/SPNEGO: Debian's libcurl links libgssapi-krb5-2). Debian 13 packages
# pinned like airflow's (2026-09-28).
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-3+b8 \
        curl=8.14.1-2+deb13u7 \
    && rm -rf /var/lib/apt/lists/* \
    && curl --version | grep -q SPNEGO

COPY graal_hadoop_assess /opt/graal/graal_hadoop_assess

# OpenShift (arbitrary UID, GID 0): writable paths as 10001:0, g=u (register F9.5, 2026-10-10).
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
