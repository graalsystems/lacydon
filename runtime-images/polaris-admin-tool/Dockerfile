# SPDX-License-Identifier: Apache-2.0
# polaris-admin-tool — the Polaris administration tool, `bootstrap` initContainer of deploy/graal
# (`polaris.adminToolImage`: creates the schema and the realm’s root principal), derived from the byte-for-byte
# copy of apache/polaris-admin-tool:1.8.0. SAME Dockerfile as
# runtime-images/polaris, apart from the base: Vincent’s decision of 2026-11-12 ("continue"), which extends to the tool
# the "Clarification of 2026-11-11" of ADR 0087. Reason: CVE-2026-114406 (ca-certificates 2025.2.80 of the
# UBI 9 base) and CVE-2026-114820 (emSign roots in the JRE cacerts: 12 eMudhra/emSign lines in `keytool -list -v`,
# measured on 2026-11-12). The tool only talks to PostgreSQL, without TLS to a public CA: the exposure is
# low, but it was the only image of the catalog that still justified the .trivyignore.yaml exception.
#
# Two intended differences from upstream, TLS trust and a CRITICAL library — the points of runtime-images/polaris:
#   1. `ca-certificates` → 2026.2.92, EXACT version, from the UBI 9 repositories the image already declares
#      (ubi-9-baseos-rpms); its %post regenerates the system store AND the JRE cacerts
#      (/usr/lib/jvm/jre/lib/security/cacerts → /etc/pki/java/cacerts → /etc/pki/ca-trust/extracted/java/cacerts).
#   2. The eMudhra/emSign anchors the fixed package keeps: Red Hat blocklist BY PATTERN, then
#      update-ca-trust.
#   3. Build GUARD: package version, no eMudhra anchor in the system store, the PEM bundles or the
#      JRE cacerts, and the JRE cacerts still the one from update-ca-trust.
#   4. httpclient5 5.6.3 → 5.6.4 (CVE-2026-71290, CRITICAL), as in runtime-images/polaris (2026-12-24). The tool
#      ships no kafka-clients. brotli4j 1.23.0 → 1.24.0 as well (GHSA-x524-jrqf-vwq6, 2026-12-31). The FILE NAME keeps the upstream version (index of Quarkus).
#
# We keep the upstream identity, command (/opt/jboss/container/java/run/run-java.sh), directory (/home/polaris)
# and layout. `USER 10000:10001` = upstream `polaris`, in numeric form; the chart already sets
# runAsUser 10000 / runAsGroup 10001.
#
# Going back to the direct copy: together with runtime-images/polaris (same version, same condition: Polaris > 1.8.0
# whose base carries ca-certificates ≥ 2026.2.92 AND no eMudhra anchor) — delete this directory and its Trigger,
# put VALUES=deploy/graal/values.yaml:polaris.adminToolImage back into polaris-admin-tool.env.
#
# BASE: the upstream image, pinned by the digest of its linux/amd64 manifest (the one of the copy the operator’s
# CI makes into its registry). Through the multi-architecture index:
#   --build-arg BASE=apache/polaris-admin-tool@sha256:34dde19bb321aef5925a14ba90b69e26e982a5dcbda76a9d0cfc1aac1534ba4e
# (the upstream index, which resolves on amd64 to this same manifest).
ARG BASE=apache/polaris-admin-tool:1.8.0@sha256:5b0a4f3af36478d386cfe4f12286cccb53614e4712cb6733bb03f83c98145285
FROM ${BASE}

ARG CA_CERTIFICATES=2026.2.92_v9.0.319-90.3.el9_8
# 2026-12-05: base JDK 21.0.12.1.1 → 21.0.13.1.2 (CVE-2026-114938, CRITICAL, CI Trivy), Red Hat-signed
# package from the UBI 9 repositories. Version VERIFIED; to be removed when the base ships ≥ 21.0.13.
ARG JDK=21.0.13.1.2-1.2.el9

USER 0:0
RUN set -eu; \
    microdnf -y --nodocs --setopt=install_weak_deps=0 update "java-21-openjdk-headless-1:${JDK}"; \
    microdnf clean all; \
    [ "$(rpm -q --qf '%{VERSION}-%{RELEASE}' java-21-openjdk-headless)" = "${JDK}" ] \
      || { echo "java-21-openjdk-headless is not at ${JDK}" >&2; exit 1; }; \
    java -version 2>&1 | grep -q 'version "21\.0\.13' \
      || { echo "java -version is not 21.0.13" >&2; java -version >&2; exit 1; }
RUN set -eu; \
    microdnf -y --nodocs --setopt=install_weak_deps=0 update "ca-certificates-${CA_CERTIFICATES}"; \
    microdnf clean all; \
    [ "$(rpm -q --qf '%{VERSION}-%{RELEASE}' ca-certificates)" = "${CA_CERTIFICATES}" ] \
      || { echo "ca-certificates is not at ${CA_CERTIFICATES}" >&2; exit 1; }; \
    PATTERN='emsign|emudhra|aaa certificate services'; \
    n=0; \
    for uri in $(trust list --filter=ca-anchors | awk -v m="${PATTERN}" \
                   '/^pkcs11:/ {u=$0} /^ *label:/ {if (tolower($0) ~ m) print u}'); do \
      n=$((n + 1)); \
      trust extract --format=x509-file --filter="${uri}" "/etc/pki/ca-trust/source/blocklist/graal-emudhra-${n}.der"; \
    done; \
    echo "eMudhra anchors put in the blocklist: ${n}"; \
    update-ca-trust extract; \
    ! trust list --filter=ca-anchors | grep -iqE "label: .*(${PATTERN})" \
      || { echo "eMudhra anchor remaining in the system store" >&2; exit 1; }; \
    ! grep -iqE "^# .*(${PATTERN})" /etc/pki/ca-trust/extracted/pem/tls-ca-bundle.pem \
        /etc/pki/ca-trust/extracted/pem/email-ca-bundle.pem /etc/pki/ca-trust/extracted/pem/objsign-ca-bundle.pem \
      || { echo "eMudhra root remaining in a PEM bundle" >&2; exit 1; }; \
    ! keytool -list -v -cacerts -storepass changeit 2>/dev/null | grep -iqE 'emudhra|emsign|AAA Certificate Services' \
      || { echo "eMudhra root left in the JRE cacerts" >&2; exit 1; }; \
    [ "$(readlink -f /usr/lib/jvm/jre/lib/security/cacerts)" = /etc/pki/ca-trust/extracted/java/cacerts ] \
      || { echo "the JRE cacerts is no longer the one from update-ca-trust" >&2; exit 1; }
# The CRITICAL libraries (point 4). `replace` refuses a file the base no longer ships: a new base forces a review.
RUN set -eu; \
    m2=https://repo1.maven.org/maven2; lib=/deployments/lib/main; \
    replace() { \
      [ -f "$lib/$1" ] || { echo "$1 is no longer in the base: review this step" >&2; exit 1; }; \
      curl -fsSL --retry 3 -o /tmp/new.jar "$m2/$2"; \
      echo "$3  /tmp/new.jar" | sha256sum -c -; \
      cat /tmp/new.jar > "$lib/$1"; rm /tmp/new.jar; \
    }; \
    replace org.apache.httpcomponents.client5.httpclient5-5.6.3.jar \
      org/apache/httpcomponents/client5/httpclient5/5.6.4/httpclient5-5.6.4.jar \
      bdef5f8841145cd76c4c605ff301bc840eea0d5292332b7b892a93316c0d8ee1; \
    replace com.aayushatharva.brotli4j.brotli4j-1.23.0.jar \
      com/aayushatharva/brotli4j/brotli4j/1.24.0/brotli4j-1.24.0.jar \
      cd0ac4425d2c8449723c93d66ec4379faf1093eb6609ede83e49947f90a772e8; \
    replace com.aayushatharva.brotli4j.service-1.23.0.jar \
      com/aayushatharva/brotli4j/service/1.24.0/service-1.24.0.jar \
      2fee8a977d617c4904f3260eca8a294927ec5364026478f82014484e96e8bfa5

USER 10000:10001
