# SPDX-License-Identifier: Apache-2.0
# knime — runtime of the `knime` type (docs/design/run-orchestrator.md §3.14, catalog §3.27):
# KNIME Analytics Platform 5.8.4 (official Linux archive, embedded JRE), in batch mode without a GUI:
#   knime -nosplash -reset -nosave -consoleLog -data <workspace> \
#         -application org.knime.product.KNIME_BATCH_APPLICATION \
#         -workflowFile=/workspace/files/<archive.knwf> -preferences=/opt/graal/run/preferences.epf \
#         -vmargs -Xmx${GRAAL_HEAP_MB}m
#
# VERSION: 5.8.4 is the last published 5.8.x (5.8.5 absent from download.knime.org, checked on
# 2026-09-28) and the last series whose base archive ships the batch application. From
# 5.9 on, batch is a separate extension that KNIME no longer distributes (end announced for April 13,
# 2026): 5.12.0 exited with 5, "KNIME Batch Executor is not installed". DO NOT upgrade to 5.9+
# without replacing batch mode. The 5.8 series will get no more fixes: version FROZEN (README).
#
# LICENSE: KNIME AP is under GPLv3 (with additional permissions, § 7 of the GPL) for its
# core plugins, EPL for the Eclipse platform and specific licenses for other plugins
# (LICENSE.TXT and licenses/ from the archive, kept in /opt/knime). Image redistributed WITHOUT
# code modification: only knime.ini is adjusted (below). To be stated in the README.
#
# Extensions: only those of the base archive. Adding some requires the p2 director against the
# KNIME update site at build time (network, no stable checksum): not done here.
#
# knime.ini, two additions:
#   --launcher.appendVmargs: without it, a `-vmargs -Xmx…` on the command line (record §3.14,
#     like T/knime.run.sh.ftl:27) REPLACES all the -vmargs of knime.ini, including the --add-opens
#     that KNIME needs; with it, they are appended (the last -Xmx wins).
#   -Djava.awt.headless=true: no display in a pod.
#   -Dorg.knime.js.cef.skip_windowless_chromium_initialization=true: without it, KNIME 5.8
#     starts a "windowless" Chromium (CEF) when the first workflow loads, even in batch,
#     and the batch dies with UnsatisfiedLinkError (libwayland-client, nss, gtk… absent, measured on
#     2026-09-28). Property read by org.knime.js.cef.InitWindowlessCEF; JavaScript views
#     are meaningless in batch. Better than ~20 graphics libraries in the image.
#   -Dosgi.configuration.area=/tmp/knime-configuration: the Equinox configuration area, where
#     OSGi EXTRACTS the native libraries of plugins (libsnappyjava.so, on which the default table
#     format depends) and then loads them. By default it is in ~/.eclipse: on a HOME
#     mounted noexec, "failed to map segment from shared object" and every node fails (measured on
#     2026-09-28). /tmp is the only path the conventions guarantee to be executable.
# Writes: the installation (/opt/knime) is read-only; configuration area in /tmp
# (above), the workspace goes to -data (HOME or /workspace), temporary files
# to /tmp. Compatible with readOnlyRootFilesystem.
# Pod contract (§6.4): tini as PID 1, curl, uid/gid 10001.

# --- stage 1: verified download (sha256 published by KNIME, knime_5.8.4…tar.gz.sha256) ---
FROM eclipse-temurin:17.0.21.1_2-jre-noble@sha256:115348f555cbf3025f5e4815e942538d642038a74976b6236cd6130f3b039004 AS jre17
FROM ubuntu:24.04@sha256:008173c23f95b170204355c12626cb5a965d779a7e1283b09e9cffbb1bf33ca3 AS fetch
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        curl=8.5.0-2ubuntu10.16 \
        ca-certificates=20261130ubuntu0.24.04.1 \
    && rm -rf /var/lib/apt/lists/*
RUN set -eu; \
    curl -fsSL -o /tmp/knime.tgz \
        https://download.knime.org/analytics-platform/linux/knime_5.8.4.linux.gtk.x86_64.tar.gz; \
    echo "2930501a115c5d5d560a1cf71e819cd68b8efe47989b29c30926dd66ffa4244c  /tmp/knime.tgz" | sha256sum -c -; \
    mkdir -p /opt/knime; \
    tar -xzf /tmp/knime.tgz -C /opt/knime --strip-components=1 --no-same-owner; \
    rm /tmp/knime.tgz; \
    sed -i 's/^-vmargs$/--launcher.appendVmargs\n-vmargs/' /opt/knime/knime.ini; \
    echo '-Djava.awt.headless=true' >> /opt/knime/knime.ini; \
    echo '-Dorg.knime.js.cef.skip_windowless_chromium_initialization=true' >> /opt/knime/knime.ini; \
    echo '-Dosgi.configuration.area=/tmp/knime-configuration' >> /opt/knime/knime.ini; \
    grep -qx -- '--launcher.appendVmargs' /opt/knime/knime.ini

# CVE-2026-114820 (CVSS 9.1, OpenJDK advisory of 2026-10-24, JDK-8395690): the keys of eight eMudhra
# intermediates are compromised; a JVM that trusts the emSign roots accepts a forged certificate.
# trivy does not see a JRE installed from an archive: no report flagged it. Procedure from
# https://openjdk.org/emudhra, same recipe as backend/Dockerfile (#801): removal BY PATTERN (alias or
# subject), then a guard — the build fails if the store is unreadable or if an
# eMudhra/emSign/"AAA Certificate Services" entry remains. The JRE is the one KNIME ships in its plugins
# (Temurin 17.0.5+8, org.knime.binary.jre.linux.x86_64_17.0.5.20221116): done here, in the download
# stage, and copied as is. The build fails if there is not exactly ONE JRE and ONE cacerts.
# Images published as of 2026-11-11 (sha256:53dc6e00… and 9212840b…): 144 entries including 4 emSign and
# "AAA Certificate Services" (Comodo) → 139. To be removed when KNIME ships a JRE carrying JDK-8395690.
# CVE-2026-114938 (CRITICAL, OpenJDK, JIT compiler on x86-64 AVX-512 VBMI): JDK of 2026-11-17 at least
# (11.0.33.1, 17.0.21.1, 21.0.13.1, 25.0.5.1). Guard: the build fails if the JVM is not at this version.
# The JRE of the KNIME plugins (Temurin 17.0.5) is replaced with Temurin 17.0.21.1, same path.
COPY --from=jre17 /opt/java/openjdk /tmp/jre17
RUN set -- /opt/knime/plugins/org.knime.binary.jre.linux.x86_64_*/jre; \
    [ "$#" -eq 1 ] || { echo "KNIME JRE: $# found, 1 expected" >&2; exit 1; }; \
    rm -rf "$1" && mv /tmp/jre17 "$1" \
    && "$1/bin/java" -version 2>&1 | grep -q 'version "17\.0\.21\.1' \
    || { echo "KNIME JRE: expected 17.0.21.1" >&2; exit 1; }
RUN set -- /opt/knime/plugins/org.knime.binary.jre.linux.x86_64_*/jre; \
    [ "$#" -eq 1 ] && [ -x "$1/bin/keytool" ] || { echo "KNIME JRE: $# found, 1 expected" >&2; exit 1; }; \
    jre=$1; ks=$jre/lib/security/cacerts; \
    [ "$(find /opt/knime -name cacerts | wc -l)" -eq 1 ] || { echo "more than one cacerts under /opt/knime" >&2; exit 1; }; \
    kt() { "$jre/bin/keytool" -J-Duser.language=en -storepass changeit -keystore "$ks" "$@"; }; \
    kt -list >/dev/null \
    && kt -list -v \
       | awk '/^Alias name: /{a=substr($0,13)} /^Owner: /{if (tolower(a" "$0) ~ /emudhra|emsign|aaa certificate services/) print a}' \
       | while IFS= read -r a; do kt -delete -alias "$a" || exit 1; done \
    && ! kt -list -v | grep -iqE 'emudhra|emsign|AAA Certificate Services'

# --- stage 2: final image ---
FROM ubuntu:24.04@sha256:008173c23f95b170204355c12626cb5a965d779a7e1283b09e9cffbb1bf33ca3

# Pinned Ubuntu 24.04 packages. libx11-6: the native launcher library (eclipse_*.so) is linked against it,
# even with -nosplash; GTK is not needed in batch.
# libfreetype6, fontconfig and a font: the KNIME JRE (libfontmanager.so) needs them as soon as
# a node measures text — the Excel write of the smoke workflow failed without libfreetype
# (measured on 2026-09-28).
# OpenShift (arbitrary UID, GID 0): writable paths as 10001:0, g=u (register F9.5, 2026-10-10).
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-1 \
        curl=8.5.0-2ubuntu10.16 \
        ca-certificates=20261130ubuntu0.24.04.1 \
        libx11-6=2:1.8.7-1ubuntu0.1 \
        libfreetype6=2.13.2+dfsg-1ubuntu0.2 \
        libfontconfig1=2.15.0-1.1ubuntu2 \
        fontconfig-config=2.15.0-1.1ubuntu2 \
        fonts-dejavu-core=2.37-8 \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd -g 10001 graal \
    && useradd -u 10001 -g graal -d /home/graal -m -s /bin/bash graal \
    && mkdir -p /workspace/files \
    && chown -R 10001:0 /workspace /home/graal \
    && chmod -R g=u /workspace /home/graal

COPY --from=fetch /opt/knime /opt/knime

ENV HOME=/home/graal \
    PATH=/opt/knime:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
WORKDIR /home/graal
USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["knime", "-nosplash", "-consoleLog", "-application", "org.knime.product.KNIME_BATCH_APPLICATION"]
