# SPDX-License-Identifier: Apache-2.0
# flink-beam: Flink taskmanagers of the PYTHON Beam pipelines (docs/design/run-orchestrator.md §3.22,
# catalog §3.27): = `flink` + Python + apache-beam + `boot`. The taskmanager launches the Python SDK
# harnesses in PROCESS mode (--environment_config='{"command":"/opt/apache/beam/boot"}').
#
# Base: python:3.11-slim-trixie at the SAME digest as beam-python (the driver) and
# runtime-images/python. The Python pipeline is serialized by the driver and read back by the harness of the
# taskmanager: same Python minor, same apache-beam (requirements.lock identical to beam-python).
# The `flink` image (Ubuntu 22.04) has no stable Python 3.11 in its repositories: so we start from the
# official Python and copy into it Flink 1.20.5 (from the official image, at the same digest as
# runtime-images/flink) and the Temurin 17 JRE (portable binary). Flink additions identical to `flink`
# (S3 plugin, Iceberg, shaded Hadoop client), so that a `flink` jobmanager and `flink-beam`
# taskmanagers have the same classpath.
#
# `boot`: Go binary of the Python SDK, copied from the official image apache/beam_python3.11_sdk:2.76.0
# (pinned). RUN_PYTHON_SDK_IN_DEFAULT_ENVIRONMENT=1: otherwise boot creates a venv in
# /opt/apache/beam-venv, not writable (uid 10001, readOnlyRootFilesystem). PIP_USER=1: the
# dependencies that a pipeline stages (--requirements_file, --extra_package) are installed in
# HOME, the only writable place.
# Pod contract (§6.4): tini as PID 1, curl, uid/gid 10001; writes to HOME, /tmp, /workspace.
FROM eclipse-temurin:17.0.21.1_2-jre-noble@sha256:115348f555cbf3025f5e4815e942538d642038a74976b6236cd6130f3b039004 AS jre
# CVE-2026-114820 (CVSS 9.1, OpenJDK advisory of 2026-10-24, JDK-8395690): the keys of eight eMudhra
# intermediates are compromised; a JVM that trusts the emSign roots accepts a forged certificate.
# trivy does not see a JRE installed from an archive: no report flagged it. Procedure of
# https://openjdk.org/emudhra, same recipe as backend/Dockerfile (#801): removal BY PATTERN (alias or
# subject: Temurin's aliases are derived from the subject), then a guard: the build fails if the store is
# unreadable or if an eMudhra/emSign/"AAA Certificate Services" entry remains in it.
# Done in the JRE stage, copied as is further down (the JRE of the flink base is not copied). Measured
# on 2026-11-11 in the pinned image (sha256:bbac4da9…): Temurin 17.0.20.1+1, 118 entries, 4 of them emSign
# → 114.
# To be removed when the JRE ships JDK-8395690.
RUN ks=/opt/java/openjdk/lib/security/cacerts; \
    kt() { /opt/java/openjdk/bin/keytool -J-Duser.language=en -storepass changeit -keystore "$ks" "$@"; }; \
    kt -list >/dev/null \
    && kt -list -v \
       | awk '/^Alias name: /{a=substr($0,13)} /^Owner: /{if (tolower(a" "$0) ~ /emudhra|emsign|aaa certificate services/) print a}' \
       | while IFS= read -r a; do kt -delete -alias "$a" || exit 1; done \
    && ! kt -list -v | grep -iqE 'emudhra|emsign|AAA Certificate Services'

FROM flink:1.20.5-scala_2.12-java17@sha256:b5f45470f4fb459b074e9da0ffe6ccf1f6b653d99b315a7b74563ceb5c2df2b8 AS flink
FROM apache/beam_python3.11_sdk:2.76.0@sha256:e1964c6453c6412ee6228272fc09414a9d782fb8ccb7c475db06239f40e667e0 AS beam

FROM python:3.11-slim-trixie@sha256:460ebf263e489b10d56154d7e3f4380623a3dbbb28c1c71d49a0a9766864801d

# Pinned Debian 13 packages.
# OpenShift (arbitrary UID, GID 0): writable paths as 10001:0, g=u (register F9.5, 2026-10-10).
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-3+b8 \
        curl=8.14.1-2+deb13u7 \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd -g 10001 graal \
    && useradd -u 10001 -g graal -d /home/graal -m -s /bin/bash graal \
    && mkdir -p /workspace/files \
    && chown -R 10001:0 /workspace /home/graal \
    && chmod -R g=u /workspace /home/graal

COPY --from=jre /opt/java/openjdk /opt/java/openjdk
RUN /opt/java/openjdk/bin/java -version 2>&1 | grep -q 'version "17\.0\.21\.1' || { echo "expected JDK 17.0.21.1" >&2; /opt/java/openjdk/bin/java -version >&2; exit 1; }
COPY --from=flink /opt/flink /opt/flink
COPY --from=beam /opt/apache/beam/boot /opt/apache/beam/boot

ENV JAVA_HOME=/opt/java/openjdk \
    FLINK_HOME=/opt/flink \
    PATH=/opt/flink/bin:/opt/java/openjdk/bin:/usr/local/bin:/usr/local/sbin:/usr/sbin:/usr/bin:/sbin:/bin

# Same additions as runtime-images/flink/Dockerfile (keep the two lists identical).
# OpenShift (arbitrary UID, GID 0): writable paths as 10001:0, g=u (register F9.5, 2026-10-10).
RUN set -eu; \
    mkdir -p /opt/flink/plugins/s3-fs-hadoop /opt/flink/usrlib; \
    cp /opt/flink/opt/flink-s3-fs-hadoop-1.20.5.jar /opt/flink/plugins/s3-fs-hadoop/; \
    m2=https://repo1.maven.org/maven2; \
    fetch() { curl -fsSL -o "/opt/flink/lib/$(basename "$1")" "$m2/$1"; \
              echo "$2  /opt/flink/lib/$(basename "$1")" | sha256sum -c -; }; \
    fetch org/apache/iceberg/iceberg-flink-runtime-1.20/1.12.0/iceberg-flink-runtime-1.20-1.12.0.jar \
          ee41221e55af021b61e485c2a22585bc8ada096c1cb81c470c832324fb0429f2; \
    fetch org/apache/iceberg/iceberg-aws-bundle/1.12.0/iceberg-aws-bundle-1.12.0.jar \
          dd7e49ffa4ac9b215bed846581991259e3aec9bb2fa08d6cec029c46cd66d957; \
    fetch org/apache/hadoop/hadoop-client-api/3.4.3/hadoop-client-api-3.4.3.jar \
          6443332781f26a7199009d9517cd1eb013fbf54ca1c9759a2a9e487542b1d52a; \
    fetch org/apache/hadoop/hadoop-client-runtime/3.4.3/hadoop-client-runtime-3.4.3.jar \
          bd20267b0555766ae84697dd888f074ca326d8e2ec3c0008928a6ac2966c67de; \
    fetch commons-logging/commons-logging/1.3.5/commons-logging-1.3.5.jar \
          6d7a744e4027649fbb50895df9497d109f98c766a637062fe8d2eabbb3140ba4; \
    chown -R 10001:0 /opt/flink/conf /opt/flink/log /opt/flink/usrlib; \
    chmod -R g=u /opt/flink/conf /opt/flink/log /opt/flink/usrlib

COPY requirements.lock /tmp/requirements.lock
# PyPI index: CI (the catalog's `kaniko-build`) passes the platform cache (Artifact
# Keeper on build); elsewhere, PyPI. The files served are those of PyPI: --require-hashes holds.
ARG PIP_INDEX_URL=https://pypi.org/simple/
# Client timeout: CI passes 300 s — a silent
# upstream gets the stale index of the cache served in ~30 s. Defaults = those of pip and uv.
ARG PIP_DEFAULT_TIMEOUT=15
ARG UV_HTTP_TIMEOUT=30
# --no-deps: the lock is the complete closure (uv, hashes); pip must resolve nothing. Necessary
# since 2026-10-22: pillow 13.0.0 (the only version that fixes CVE-2026-112403, CRITICAL) is refused
# by the `pillow<13` declaration of apache-beam 2.76.0 (2.77.0 too), which pip would apply. Beam
# only imports PIL in apache_beam.ml (inference, embeddings) and its examples, off the path
# of a Flink pipeline (measured on 2026-10-22). `pip check` therefore complains: it is not run here.
# pyarrow 26.0.1 (2026-12-31), the only version that fixes CVE-2026-111497 (CRITICAL, brotli decoder in the wheel),
# goes past `pyarrow<26` of apache-beam 2.76.0 in the same way; Beam 2.79.0 accepts it. smoke.sh of beam-python
# writes and reads Parquet through Beam.
RUN pip install --no-cache-dir --no-deps --require-hashes --only-binary=:all: -r /tmp/requirements.lock \
    && rm /tmp/requirements.lock

ENV HOME=/home/graal \
    FLINK_LOG_DIR=/tmp/flink-log \
    RUN_PYTHON_SDK_IN_DEFAULT_ENVIRONMENT=1 \
    PIP_USER=1
# WRITABLE current directory: the PROCESS harness (`boot`) inherits the current directory of the
# taskmanager and writes pipeline_options.json there; under /opt/flink (read-only root) it
# died ("unable to create pipeline_options.json: read-only file system", measured on
# 2026-09-28). Flink's scripts do not depend on the current directory (FLINK_HOME).
WORKDIR /tmp
USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["flink", "--version"]
