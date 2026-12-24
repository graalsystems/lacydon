# SPDX-License-Identifier: Apache-2.0
# polaris — the Iceberg REST catalog of the PLATFORM (ADR 0087, deploy/graal `polaris.image`), derived
# from the byte-for-byte copy of apache/polaris:1.8.0. Deviation from ADR
# 0087 §1 ("copy, without rebuild") decided by Vincent on 2026-11-11: see the "Clarification of
# 2026-11-11" of the ADR. First CI build: the `graal-runtime-polaris-trigger` Trigger arrived in the same
# commit as this file (#812) and did not exist yet at push time; the next commit is the one that launches it.
#
# ONE single intended difference from upstream: TLS trust.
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

USER 10000:10001
