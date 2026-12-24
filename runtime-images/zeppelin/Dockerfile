# SPDX-License-Identifier: Apache-2.0
# zeppelin — Apache Zeppelin workspace (docs/design/run-orchestrator.md §4.2; catalog
# §3.27). Apache Zeppelin 0.12.1 (official netinst archive, sha512 verified), Apache-2.0,
# on Temurin JRE 11 (Ubuntu 24.04): Zeppelin 0.12 targets Java 11.
#
# Why not the apache/zeppelin:0.12.1 image: Ubuntu 20.04 (end of standard support),
# 707 MB of "all" archive + conda Python 3.9 and R, uid 1000.
#
# Contract (§4.2): server on 127.0.0.1:8080 (ZEPPELIN_ADDR) behind `guard` (8443),
# interpreters in LOCAL mode (processes of the same pod; ZEPPELIN_RUN_MODE=local and K8s/Yarn/Docker/Cluster
# launchers removed: no pod can be created). Interpreters kept:
# md, sh, python (Ubuntu python3, `python` through python-is-python3, default
# zeppelin.python property), angular. Removed: spark, spark-submit, flink, flink-cmd, r, jupyter,
# influxdb (dependencies absent from the image); example notes removed.
# Writes: configuration, logs, PID, local repository, unpacked war in
# /tmp/zeppelin; notes in /workspace/notebook: compatible with readOnlyRootFilesystem.
#
# Listening (2026-09-28): Zeppelin 0.12.1 opens its Thrift servers (event server of the
# server, one per interpreter process) through `new TServerSocket(port)`, on ALL
# interfaces, with no option to prevent it; the python interpreter opens its py4j gateway on
# the container IP. Three settings bring them back to loopback:
#   - ZEPPELIN_LOCAL_IP=127.0.0.1: the address the server and interpreters announce to each other;
#   - zeppelin.python.gatewayserver_address=127.0.0.1 (python’s interpreter-setting.json);
#   - bind-loopback.so as LD_PRELOAD: any TCP bind() on the any-address becomes
#     127.0.0.1 (source and reasons: bind-loopback.c). Compiled in the `shim` stage.
# The smoke verifies that no socket listens anywhere but on loopback.

# --- stage 1: bind-loopback.so library (same base, same glibc) ---
FROM eclipse-temurin:11.0.33.1_1-jre-noble@sha256:da2beedfcb6fddc2bddb6b34acdcda398ecd462171a7129e39dd6377a6668c61 AS shim
ARG DEBIAN_FRONTEND=noninteractive
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        gcc-13=13.3.0-6ubuntu2~24.04.1 \
        libc6-dev=2.39-0ubuntu8.13 \
    && rm -rf /var/lib/apt/lists/*
COPY bind-loopback.c /src/bind-loopback.c
RUN gcc-13 -O2 -Wall -Wextra -Werror -fPIC -shared -o /src/bind-loopback.so /src/bind-loopback.c -ldl

# --- stage 2: final image ---
FROM eclipse-temurin:11.0.33.1_1-jre-noble@sha256:da2beedfcb6fddc2bddb6b34acdcda398ecd462171a7129e39dd6377a6668c61

LABEL org.opencontainers.image.title="graal-runtime/zeppelin" \
      org.opencontainers.image.licenses="Apache-2.0"

ARG DEBIAN_FRONTEND=noninteractive
ARG ZEPPELIN_VERSION=0.12.1
# https://archive.apache.org/dist/zeppelin/zeppelin-0.12.1/zeppelin-0.12.1-bin-netinst.tgz.sha512
ARG ZEPPELIN_SHA512=08469f0839e2949ff9ea0c04ca94d4ef6906345e6f057368f17ac58f3768434cc4b35cae727f83ae777936095e4bc87947035c55a3d365eea22778d0474c4d33

# OpenShift (arbitrary UID, GID 0): writable paths as 10001:0, g=u (register F9.5, 2026-10-10).
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-1 \
        curl=8.5.0-2ubuntu10.16 \
        python3=3.12.3-0ubuntu2.1 \
        python-is-python3=3.11.4-1 \
    && rm -rf /var/lib/apt/lists/* \
    && p="zeppelin/zeppelin-${ZEPPELIN_VERSION}/zeppelin-${ZEPPELIN_VERSION}-bin-netinst.tgz" \
    && { curl -fsSL -o /tmp/zeppelin.tgz "https://dlcdn.apache.org/$p" \
         || curl -fsSL -o /tmp/zeppelin.tgz "https://archive.apache.org/dist/$p"; } \
    && echo "${ZEPPELIN_SHA512}  /tmp/zeppelin.tgz" | sha512sum -c - \
    && mkdir -p /opt/zeppelin \
    && tar -xzf /tmp/zeppelin.tgz -C /opt/zeppelin --strip-components=1 \
    && rm /tmp/zeppelin.tgz \
    && cd /opt/zeppelin \
    && rm -rf interpreter/spark interpreter/spark-submit interpreter/flink interpreter/flink-cmd \
        interpreter/r interpreter/jupyter interpreter/influxdb \
        plugins/Launcher/K8sStandardInterpreterLauncher plugins/Launcher/YarnInterpreterLauncher \
        plugins/Launcher/DockerInterpreterLauncher plugins/Launcher/ClusterInterpreterLauncher \
        plugins/Launcher/SparkInterpreterLauncher plugins/Launcher/FlinkInterpreterLauncher \
        k8s notebook/* \
    && python3 -c 'import json; p = "/opt/zeppelin/interpreter/python/interpreter-setting.json"; d = json.load(open(p)); d[0]["properties"]["zeppelin.python.gatewayserver_address"] = {"envName": None, "propertyName": "zeppelin.python.gatewayserver_address", "defaultValue": "127.0.0.1", "description": "graal: py4j gateway on loopback", "type": "string"}; json.dump(d, open(p, "w"), indent=2)' \
    && groupadd -g 10001 graal \
    && useradd -u 10001 -g graal -d /home/graal -m -s /bin/bash graal \
    && chown -R 10001:0 /home/graal \
    && chmod -R g=u /home/graal

COPY --from=shim /src/bind-loopback.so /usr/local/lib/graal/bind-loopback.so

# CRITICAL CVEs (Trivy, 2026-10-15; 0.12.1 is the latest published Zeppelin): each jar listed
# in replacements.sha256 replaces in lib/ the jar of the SAME artifact (mina-core, bouncycastle,
# jersey), verified by sha256 BEFORE use; the build FAILS if the old one is absent or duplicated.
# Remaining, as a dated exception (.trivyignore.yaml): jinjava 2.4.0 merged into the sh interpreter
# (zeppelin-shell-0.12.1.jar).
# Jackson 1 REMOVED from lib/ (2026-11-11, CVE-2019-10202 of jackson-mapper-asl 1.9.13, without a fix):
# out of the 244 jars of lib/ and those of the kept interpreters, only frontend-plugin-core-1.6
# references its classes (org/codehaus/jackson), and in the single NPMInstaller class: the installation
# of node/npm to build a Helium package, which downloads from the Internet (egress closed in
# graal-run: the feature cannot succeed). The build fails if another jar of lib/ still depends on it
# or if the two jars are absent (archive changed).
COPY replacements.sha256 /tmp/replacements.sha256
RUN set -eu; \
    cd /opt/zeppelin/lib; \
    grep -v '^#' /tmp/replacements.sha256 | while read -r sha file_or_url_path; do \
      f="${file_or_url_path##*/}"; v="$(basename "$(dirname "$file_or_url_path")")"; art="${f%-"$v".jar}"; \
      curl -fsSL --retry 3 -o "/tmp/$f" "https://repo1.maven.org/maven2/$file_or_url_path"; \
      echo "$sha  /tmp/$f" | sha256sum -c --quiet -; \
      set -- $(ls "$art"-[0-9]*.jar); \
      [ "$#" -eq 1 ] || { echo "$art: $# jar(s) in lib/, 1 expected" >&2; exit 1; }; \
      rm "$1"; mv "/tmp/$f" "$f"; chmod 0644 "$f"; echo "$1 -> $f"; \
    done; \
    rm /tmp/replacements.sha256; \
    test -z "$(ls | grep -E '^(mina-core-2\.0\.7|bc[a-z]+-jdk18on-1\.80|jersey-.*-3\.1\.9)')"; \
    rm jackson-mapper-asl-1.9.13.jar jackson-core-asl-1.9.13.jar; \
    python3 -c 'import sys, zipfile, glob; r = [j for j in sorted(glob.glob("*.jar")) if j != "frontend-plugin-core-1.6.jar" and any(b"org/codehaus/jackson" in z.read(n) for z in [zipfile.ZipFile(j)] for n in z.namelist() if n.endswith(".class"))]; print("Jackson 1 still referenced by:", r, file=sys.stderr) if r else None; sys.exit(1 if r else 0)'; \
    test -z "$(ls | grep -E '^jackson-(mapper|core)-asl-')"
# CVE-2026-114938 (CRITICAL, OpenJDK, JIT compiler on x86-64 AVX-512 VBMI): JDK of 2026-11-17 at least
# (11.0.33.1, 17.0.21.1, 21.0.13.1, 25.0.5.1). Guard: the build fails if the JVM is not at this version.
RUN /opt/java/openjdk/bin/java -version 2>&1 | grep -q 'version "11\.0\.33\.1' || { echo "expected JDK 11.0.33.1" >&2; /opt/java/openjdk/bin/java -version >&2; exit 1; }

# CVE-2026-114820 (CVSS 9.1, OpenJDK advisory of 2026-10-24, JDK-8395690): the keys of eight eMudhra
# intermediates are compromised; a JVM that trusts the emSign roots accepts a forged certificate.
# trivy does not see a JRE installed from an archive: no report flagged it. Procedure from
# https://openjdk.org/emudhra, same recipe as backend/Dockerfile (#801): removal BY PATTERN (alias or
# subject: Temurin aliases are derived from the subject), then a guard — the build fails if the store is
# unreadable or if an eMudhra/emSign/"AAA Certificate Services" entry remains.
# Measured on 2026-11-11 in the pinned image (sha256:092e5e6d…): Temurin 11.0.32.1+1, 118 entries including 4
# emSign → 114.
# To be removed when the JRE includes JDK-8395690.
RUN ks=/opt/java/openjdk/lib/security/cacerts; \
    kt() { /opt/java/openjdk/bin/keytool -J-Duser.language=en -storepass changeit -keystore "$ks" "$@"; }; \
    kt -list >/dev/null \
    && kt -list -v \
       | awk '/^Alias name: /{a=substr($0,13)} /^Owner: /{if (tolower(a" "$0) ~ /emudhra|emsign|aaa certificate services/) print a}' \
       | while IFS= read -r a; do kt -delete -alias "$a" || exit 1; done \
    && ! kt -list -v | grep -iqE 'emudhra|emsign|AAA Certificate Services'

ENV HOME=/home/graal \
    LD_PRELOAD=/usr/local/lib/graal/bind-loopback.so \
    ZEPPELIN_LOCAL_IP=127.0.0.1 \
    ZEPPELIN_HOME=/opt/zeppelin \
    ZEPPELIN_ADDR=127.0.0.1 \
    ZEPPELIN_PORT=8080 \
    ZEPPELIN_RUN_MODE=local \
    ZEPPELIN_LOG_DIR=/tmp/zeppelin/logs \
    ZEPPELIN_PID_DIR=/tmp/zeppelin/run \
    ZEPPELIN_CONFIG_FS_DIR=/tmp/zeppelin/conf \
    ZEPPELIN_INTERPRETER_LOCALREPO=/tmp/zeppelin/local-repo \
    ZEPPELIN_WAR_TEMPDIR=/tmp/zeppelin/webapps \
    ZEPPELIN_SEARCH_INDEX_PATH=/tmp/zeppelin/index \
    ZEPPELIN_NOTEBOOK_DIR=/workspace/notebook
WORKDIR /opt/zeppelin
USER 10001:10001

EXPOSE 8080
ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["/opt/zeppelin/bin/zeppelin.sh"]
