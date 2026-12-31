# SPDX-License-Identifier: Apache-2.0
# beam-python: driver of Beam pipelines in Python (docs/design/run-orchestrator.md §3.22,
# catalog §3.27): Python 3.11 + apache-beam[aws] 2.76.0 + JRE 17 + Flink job server.
#   direct : python3 -m <module> --runner=DirectRunner --direct_num_workers=$GRAAL_CPUS \
#            --direct_running_mode=multi_processing
#   flink  : --runner=FlinkRunner --flink_master=jobmanager.r-<key>…:8081 \
#            --flink_job_server_jar=$BEAM_FLINK_JOB_SERVER_JAR --environment_type=PROCESS \
#            --environment_config='{"command":"/opt/apache/beam/boot"}'
# The job server is PRELOADED: without --flink_job_server_jar, the SDK downloads it at startup
# (JavaJarJobServer.path_to_jar), which graal-run's closed egress forbids. The SDK launches it in
# this pod, on localhost, dynamic ports: hence the JRE. The taskmanagers use the `flink-beam`
# image, which MUST keep the same Python (3.11) and the same pip lock (requirements.lock).
#
# Base: the same python:3.11-slim-trixie, at the same digest, as runtime-images/python and
# flink-beam. JRE Temurin 17 copied from its official (pinned) image: portable binary
# (glibc >= 2.17), no Debian package whose pinned version would vanish from the mirror.
# Python: pip install --require-hashes (each wheel checked by sha256), wheels only.
# Pod contract (§6.4): tini as PID 1, curl, uid/gid 10001; writes to HOME, /tmp, /workspace.
FROM eclipse-temurin:17.0.21.1_2-jre-noble@sha256:115348f555cbf3025f5e4815e942538d642038a74976b6236cd6130f3b039004 AS jre

# CVE-2026-114820 (CVSS 9.1, OpenJDK advisory of 2026-10-24, JDK-8395690): the keys of eight eMudhra
# intermediates are compromised; a JVM that trusts the emSign roots accepts a forged certificate.
# trivy does not see a JRE installed from an archive: no report flagged it. Procedure of
# https://openjdk.org/emudhra, same recipe as backend/Dockerfile (#801): removal BY PATTERN (alias or
# subject: Temurin's aliases are derived from the subject), then a guard: the build fails if the store is
# unreadable or if an eMudhra/emSign/"AAA Certificate Services" entry remains in it.
# Done in the JRE stage, copied as is further down. Measured on 2026-11-11 in the pinned images
# (sha256:472c1768… and bfb5b0e5…): Temurin 17.0.20.1+1, 118 entries, 4 of them emSign → 114.
# To be removed when the JRE ships JDK-8395690.
RUN ks=/opt/java/openjdk/lib/security/cacerts; \
    kt() { /opt/java/openjdk/bin/keytool -J-Duser.language=en -storepass changeit -keystore "$ks" "$@"; }; \
    kt -list >/dev/null \
    && kt -list -v \
       | awk '/^Alias name: /{a=substr($0,13)} /^Owner: /{if (tolower(a" "$0) ~ /emudhra|emsign|aaa certificate services/) print a}' \
       | while IFS= read -r a; do kt -delete -alias "$a" || exit 1; done \
    && ! kt -list -v | grep -iqE 'emudhra|emsign|AAA Certificate Services'

FROM python:3.11-slim-trixie@sha256:460ebf263e489b10d56154d7e3f4380623a3dbbb28c1c71d49a0a9766864801d

# Pinned Debian 13 packages.
# OpenShift (arbitrary UID, GID 0): writable paths as 10001:0, g=u (register F9.5, 2026-10-10).
# libbrotli1 1.1.0-2+deb13u1 (Debian security): CVE-2026-111497, CRITICAL (decoder overflow).
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-3+b8 \
        curl=8.14.1-2+deb13u7 \
        libbrotli1=1.1.0-2+deb13u1 \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd -g 10001 graal \
    && useradd -u 10001 -g graal -d /home/graal -m -s /bin/bash graal \
    && mkdir -p /workspace/files \
    && chown -R 10001:0 /workspace /home/graal \
    && chmod -R g=u /workspace /home/graal

COPY --from=jre /opt/java/openjdk /opt/java/openjdk
RUN /opt/java/openjdk/bin/java -version 2>&1 | grep -q 'version "17\.0\.21\.1' || { echo "expected JDK 17.0.21.1" >&2; /opt/java/openjdk/bin/java -version >&2; exit 1; }
ENV JAVA_HOME=/opt/java/openjdk \
    PATH=/opt/java/openjdk/bin:/usr/local/bin:/usr/local/sbin:/usr/sbin:/usr/bin:/sbin:/bin

COPY requirements.lock /tmp/requirements.lock
# PyPI index: CI (the catalog's `kaniko-build`) passes the platform cache (Artifact
# Keeper on build); elsewhere, PyPI. The files served are those of PyPI: --require-hashes holds.
ARG PIP_INDEX_URL=https://pypi.org/simple/
# Client timeout: CI passes 300 s — a silent
# upstream gets the stale index of the cache served in ~30 s. Defaults = those of pip and uv.
ARG PIP_DEFAULT_TIMEOUT=15
ARG UV_HTTP_TIMEOUT=30
# --no-deps: the lock is the complete closure (uv, hashes); pip must resolve nothing. Same
# reason as flink-beam (2026-10-22): pillow 13.0.0, the only version that fixes CVE-2026-112403
# (CRITICAL), is refused by the `pillow<13` declaration of apache-beam 2.76.0, which pip would apply.
# Beam only imports PIL in apache_beam.ml and its examples. `pip check` would complain: not run.
# pyarrow 26.0.1 (2026-12-31), the only version that fixes CVE-2026-111497 (CRITICAL, brotli decoder in the wheel),
# goes past `pyarrow<26` of apache-beam 2.76.0 in the same way; Beam 2.79.0 accepts it. smoke.sh of beam-python
# writes and reads Parquet through Beam.
RUN pip install --no-cache-dir --no-deps --require-hashes --only-binary=:all: -r /tmp/requirements.lock \
    && rm /tmp/requirements.lock

# Flink 1.20 job server of Beam 2.76.0 (Maven Central, published sha1 checked then sha256 frozen).
RUN mkdir -p /opt/beam/jars \
    && curl -fsSL -o /opt/beam/jars/beam-runners-flink-1.20-job-server-2.76.0.jar \
        https://repo1.maven.org/maven2/org/apache/beam/beam-runners-flink-1.20-job-server/2.76.0/beam-runners-flink-1.20-job-server-2.76.0.jar \
    && echo "bbb8b0345b6e6d179d25d04a70507c59336cd3ae8c56ab75e2609286410a17d1  /opt/beam/jars/beam-runners-flink-1.20-job-server-2.76.0.jar" \
        | sha256sum -c -

ENV HOME=/home/graal \
    BEAM_FLINK_JOB_SERVER_JAR=/opt/beam/jars/beam-runners-flink-1.20-job-server-2.76.0.jar
WORKDIR /home/graal
USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["python3", "-c", "import apache_beam; print(apache_beam.__version__)"]
