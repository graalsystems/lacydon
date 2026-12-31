# SPDX-License-Identifier: Apache-2.0
# polaris — the Iceberg REST catalog of the PLATFORM (ADR 0087, deploy/graal `polaris.image`), derived
# from the byte-for-byte copy of apache/polaris:1.8.0. Deviation from ADR
# 0087 §1 ("copy, without rebuild") decided by Vincent on 2026-11-11: see the "Clarification of
# 2026-11-11" of the ADR. First CI build: the `graal-runtime-polaris-trigger` Trigger arrived in the same
# commit as this file (#812) and did not exist yet at push time; the next commit is the one that launches it.
#
# Two intended differences from upstream: TLS trust (1 to 3) and the CRITICAL libraries (4).
#   1. `ca-certificates` 2025.2.80 (upstream UBI 9 base) → 2026.2.92, EXACT version, from the
#      UBI 9 repositories the image already declares (ubi-9-baseos-rpms): CVE-2026-114406, distrust of
#      compromised eMudhra intermediates (same matter as CVE-2026-114820, openjdk.org/emudhra).
#      The package %post regenerates the system store AND the JRE cacerts: on this base,
#      /usr/lib/jvm/jre/lib/security/cacerts → /etc/pki/java/cacerts → /etc/pki/ca-trust/extracted/
#      java/cacerts, produced by update-ca-trust (measured on 2026-11-11).
#   2. The fixed package KEEPS eMudhra roots (measured on 2026-11-11: anchors "emSign Root CA -
#      G1", "- G2", "- C2", "ECC Root CA - C3", "Root CS CA - G2"; "emSign Root CA - G1"
#      still in tls-ca-bundle.pem and in the Java cacerts). Same procedure as backend/Dockerfile,
#      Red Hat style: each ANCHOR whose label matches the pattern is extracted into
#      /etc/pki/ca-trust/source/blocklist/, then update-ca-trust rewrites all derived stores.
#      BY PATTERN (not by a list of fingerprints): a future base that adds one is covered.
#   3. Build GUARD: the build FAILS if the ca-certificates version is not the pinned one, or
#      if a single eMudhra/emSign anchor remains in the system store, in the PEM bundles served
#      to clients (tls, email, objsign) or in the JRE cacerts.
#   4. CRITICAL libraries of the 1.8.0 server, replaced by the patch release that fixes them (2026-12-24;
#      upstream 1.9.1 still ships kafka-clients 4.2.1 and requires a schema migration):
#        httpclient5 5.6.3 → 5.6.4 (CVE-2026-71290);
#        kafka-clients 4.2.1 → 4.2.2 (CVE-2026-110985, CVE-2026-111108, CVE-2026-111115).
#        brotli4j 1.23.0 → 1.24.0 (GHSA-x524-jrqf-vwq6, 2026-12-31); the base ships no native library for it.
#      Same Java packages (kafka-clients only asks for a newer lz4-java, 1.11.2; the base has 1.11.1). The FILE NAME keeps the upstream version: Quarkus reads the
#      jars at the paths of its build-time index (quarkus/quarkus-application.dat). The content is the one of the fixed
#      version: SHA-256 checked by the build and by smoke.sh.
#
# We keep the upstream identity, command (/opt/jboss/container/java/run/run-java.sh), directory and
# layout. `USER 10000:10001` = upstream `polaris` (uid=10000 gid=10001, measured),
# in numeric form so that the kubelet checks runAsNonRoot without reading /etc/passwd; the chart already sets
# runAsUser 10000 / runAsGroup 10001.
#
# Going back to the direct copy: as soon as a Polaris version > 1.8.0 comes out with ca-certificates ≥
# 2026.2.92 AND without an eMudhra anchor — delete this directory and its Trigger, and repoint polaris.env.
#
# BASE: the upstream image, pinned by the digest of its linux/amd64 manifest (the one of the copy the operator’s
# CI makes into its registry). Through the multi-architecture index:
#   --build-arg BASE=apache/polaris@sha256:347615e736cab2c9be0d8c464552ac930be4755302bb0aeb745216bbae99ba5b
# (the upstream index, which resolves on amd64 to this same manifest).
ARG BASE=apache/polaris:1.8.0@sha256:532cb22f6ddaf479f0e6b7d50f5561cd4d5c001b4d6c02da984ca9321e8d16c0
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
    replace org.apache.kafka.kafka-clients-4.2.1.jar \
      org/apache/kafka/kafka-clients/4.2.2/kafka-clients-4.2.2.jar \
      109b6c65c134fd65a424563c8377510f4d42e278e9fef0961d0450173e65496a; \
    replace com.aayushatharva.brotli4j.brotli4j-1.23.0.jar \
      com/aayushatharva/brotli4j/brotli4j/1.24.0/brotli4j-1.24.0.jar \
      cd0ac4425d2c8449723c93d66ec4379faf1093eb6609ede83e49947f90a772e8; \
    replace com.aayushatharva.brotli4j.service-1.23.0.jar \
      com/aayushatharva/brotli4j/service/1.24.0/service-1.24.0.jar \
      2fee8a977d617c4904f3260eca8a294927ec5364026478f82014484e96e8bfa5

USER 10000:10001
