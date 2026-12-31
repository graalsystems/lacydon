# SPDX-License-Identifier: Apache-2.0
# keycloak: the identity server of the PLATFORM (deploy/keycloak, `keycloakx.image`), derived from the
# upstream image quay.io/keycloak/keycloak:26.8.4, pinned by digest. Vincent's decision of 2026-11-12 ("continue"), same procedure as runtime-images/polaris
# (ADR 0087, "Clarification of 2026-11-11"); reason and measurements: runtime-images/README.md, "keycloak" section.
# Not a workload image: it is only published in graal-runtime because that is the chain that builds,
# scans and signs derived images (Keycloak: Apache-2.0, redistributing it raises no question).
#
# ONE single intended difference from upstream: TLS trust (CVE-2026-114406 / CVE-2026-114820,
# compromised eMudhra intermediates, openjdk.org/emudhra). Keycloak is the most exposed component: OUTBOUND
# TLS to the tenants' external identity providers and to the SMTP relay.
#   1. `ca-certificates` 2025.2.80 → 2026.2.92, EXACT version, from the UBI 9 repositories (ubi-9-baseos-rpms).
#   2. Removal of the eMudhra/emSign anchors that the fixed package KEEPS (five, measured on 2026-11-11 on
#      Polaris), by PATTERN, as a Red Hat blocklist (/etc/pki/ca-trust/source/blocklist), then regeneration of ALL
#      the derived stores: PEM bundles, OpenSSL hashed directory, edk2 and the Java cacerts
#      (/usr/lib/jvm/…/cacerts → /etc/pki/java/cacerts → /etc/pki/ca-trust/extracted/java/cacerts). Only
#      openssl/ca-bundle.trust.crt keeps them, and that is intended: as an explicit REJECT "TRUSTED CERTIFICATE"
#      (that is how update-ca-trust writes a blocklist there); so the guard does not read it.
#   3. Build GUARD: failure if the version is not the pinned one, if a single eMudhra anchor remains in
#      a store, or if the store that the JVM opens is no longer that of update-ca-trust.
#
# WHY TWO STAGES. Upstream is a ubi9-micro: neither microdnf nor rpm, and `trust` is UNUSABLE there
# (libp11-kit.so.0 absent, measured on 2026-11-12): `update-ca-trust` cannot regenerate anything there. So
# the `ca` stage does the work on a COPY of the upstream root: `microdnf --installroot` (the upstream
# rpm database is updated, which is what trivy reads), then the blocklist and the extraction with the tools
# of the stage, whose trust sources are made IDENTICAL to those of the copy (same package, same
# blocklist; guarded by digests). The final stage only receives the files of the package (/etc/pki/ca-trust,
# /usr/share/pki, its two scripts) and the rpm database; the old directories are EMPTIED before the copy,
# otherwise an entry of the OpenSSL hashed directory removed by the extraction would survive in the image.
#
# The TOOL of the `ca` stage: a UBI 9.8 with microdnf, p11-kit and keytool already copied into Harbor and
# already pulled by CI: the graal/polaris:1.8.0 copy (ubi9/openjdk-21-runtime base), at the FROM digest of
# runtime-images/polaris. Nothing from it goes into the final image apart from the files of the
# ca-certificates package (Red Hat signed, verified by microdnf). No other UBI source is reachable by CI
# today: no Harbor proxy of registry.access.redhat.com, and kaniko only rewrites docker.io and quay.io.
#
# WHAT DOES NOT CHANGE: /opt/keycloak (no `kc.sh build` added: upstream does none in this image and
# the chart runs `kc.sh start` without `--optimized`, which builds at startup as before), the ENTRYPOINT, the
# ENVs, the working directory and the identity: `USER 1000` = upstream's `keycloak` (uid 1000, primary gid 0),
# numeric; the chart sets runAsUser 1000 at pod level.
#
# Return to upstream: as soon as a Keycloak > 26.8.4 comes out with ca-certificates ≥ 2026.2.92 AND without
# an eMudhra anchor (the guard says so): delete this folder and its Trigger, repoint `keycloakx.image` to
# quay-proxy.
#
# Locally, without access to the private graal project of Harbor:
#   --build-arg BUILDER=apache/polaris@sha256:347615e736cab2c9be0d8c464552ac930be4755302bb0aeb745216bbae99ba5b
# 2026-12-31: 26.7.5 → 26.8.4: CVE-2026-127227 (CRITICAL: an account signed in through an identity provider could take the
# place of any other user, realm administrators included), fixed in 26.8.3. 26.8.4 already ships JDK 21.0.13 and
# ca-certificates 2026.2.92 and no longer ships brotli4j: only the eMudhra removal below is still ours.
# Digest = linux/amd64 manifest (index sha256:d6fa62cd…, quay.io).
ARG BASE=quay.io/keycloak/keycloak:26.8.4@sha256:0e7db0ed311b10b5e379c6a6315a6c107b05e58e4b2eeb3ee551a9d2c8400f4f
ARG BUILDER=apache/polaris:1.8.0@sha256:532cb22f6ddaf479f0e6b7d50f5561cd4d5c001b4d6c02da984ca9321e8d16c0
ARG CA_CERTIFICATES=2026.2.92_v9.0.319-90.3.el9_8

FROM ${BASE} AS upstream

FROM ${BUILDER} AS ca
ARG CA_CERTIFICATES
USER 0:0
# No `COPY --from=upstream / …`: kaniko refuses to copy the root of a stage (it reads /proc,
# "read /proc/1/attr/apparmor/current: invalid argument", v1.23.2, measured on 2026-11-12). Only what
# the transaction touches is taken: the rpm database and the files of the package.
COPY --from=upstream /var/lib/rpm/ /mnt/rootfs/var/lib/rpm/
COPY --from=upstream /etc/pki/ /mnt/rootfs/etc/pki/
COPY --from=upstream /usr/share/pki/ /mnt/rootfs/usr/share/pki/
COPY --from=upstream /usr/bin/ca-legacy /usr/bin/update-ca-trust /mnt/rootfs/usr/bin/
# In the copy: the DOWNLOADED package, Red Hat signature verified (`rpm -K`, the tool's keys), installed by
# `rpm --root -U` WITHOUT scriptlet (microdnf does not know `tsflags=noscripts`). The partial root has no
# /bin/sh, and the %post (ca-legacy install, update-ca-trust) would fail in upstream anyway: its
# `trust` lacks libp11-kit. Its effect is redone further down with the tools of the stage; the %pre only touches
# the old REGULAR files cacerts / ca-bundle.crt, which are symbolic links here (no effect).
# The rpm database of the copy is checked right after. `--replacepkgs`: since 26.8.4 the base already has this version.
# The fingerprints are read into variables first: with `set -e`, an assignment stops the build when the function
# fails, whereas `[ "$(f a)" = "$(f b)" ]` compares two empty strings and passes.
RUN set -eu; \
    R=/mnt/rootfs; \
    DNF="microdnf -y --nodocs --setopt=install_weak_deps=0 --noplugins --config=/etc/dnf/dnf.conf \
         --setopt=reposdir=/etc/yum.repos.d --setopt=varsdir=/etc/dnf/vars --setopt=cachedir=/var/cache/dnf \
         --releasever=9"; \
    ${DNF} update "ca-certificates-${CA_CERTIFICATES}"; \
    mkdir -p /tmp/rpm; \
    ( cd /tmp/rpm && ${DNF} download "ca-certificates-${CA_CERTIFICATES}.noarch" ); \
    ${DNF} clean all; \
    rpm -K /tmp/rpm/ca-certificates-*.rpm | grep -q ': digests signatures OK$' \
      || { echo "downloaded ca-certificates package: Red Hat signature not verified" >&2; exit 1; }; \
    rpm --root "${R}" -U --replacepkgs --noscripts --notriggers /tmp/rpm/ca-certificates-*.rpm; \
    rm -f /tmp/rpm/ca-certificates-*.rpm; \
    [ "$(rpm -q --qf '%{VERSION}-%{RELEASE}' ca-certificates)" = "${CA_CERTIFICATES}" ] \
      || { echo "the tool's ca-certificates is not at ${CA_CERTIFICATES}" >&2; exit 1; }; \
    [ "$(rpm --root "${R}" -q --qf '%{VERSION}-%{RELEASE}' ca-certificates)" = "${CA_CERTIFICATES}" ] \
      || { echo "Keycloak's ca-certificates is not at ${CA_CERTIFICATES}" >&2; exit 1; }; \
    fingerprint() { ( cd "$1" && find . -printf '%y %m %p -> %l\n' | sort && find . -type f -print0 | sort -z | xargs -0r sha256sum ); }; \
    for dir in /usr/share/pki /etc/pki/ca-trust/source; do \
      tool="$(fingerprint "${dir}")"; copy="$(fingerprint "${R}${dir}")"; \
      [ -n "${tool}" ] && [ "${tool}" = "${copy}" ] \
        || { echo "trust sources of the tool and of Keycloak differ (${dir}): extraction not transferable" >&2; exit 1; }; \
    done; \
    PATTERN='emsign|emudhra|aaa certificate services'; \
    n=0; \
    for uri in $(trust list --filter=ca-anchors | awk -v m="${PATTERN}" \
                   '/^pkcs11:/ {u=$0} /^ *label:/ {if (tolower($0) ~ m) print u}'); do \
      n=$((n + 1)); \
      trust extract --format=x509-file --filter="${uri}" "/etc/pki/ca-trust/source/blocklist/graal-emudhra-${n}.der"; \
    done; \
    echo "eMudhra anchors put on the blocklist: ${n}"; \
    [ "${n}" -gt 0 ] || { echo "no eMudhra anchor found: pattern or store to be reviewed" >&2; exit 1; }; \
    cp -a /etc/pki/ca-trust/source/blocklist/graal-emudhra-*.der "${R}/etc/pki/ca-trust/source/blocklist/"; \
    update-ca-trust extract; \
    rm -rf "${R}/etc/pki/ca-trust/extracted"; \
    cp -a /etc/pki/ca-trust/extracted "${R}/etc/pki/ca-trust/extracted"; \
    tool="$(fingerprint /etc/pki/ca-trust)"; copy="$(fingerprint "${R}/etc/pki/ca-trust")"; \
    [ -n "${tool}" ] && [ "${tool}" = "${copy}" ] \
      || { echo "Keycloak's store differs from the tool's after extraction" >&2; exit 1; }; \
    ! trust list --filter=ca-anchors | grep -iqE "label: .*(${PATTERN})" \
      || { echo "eMudhra anchor remaining in the system store" >&2; exit 1; }; \
    E="${R}/etc/pki/ca-trust/extracted"; \
    ! grep -iqE "^# .*(${PATTERN})" "${E}/pem/tls-ca-bundle.pem" "${E}/pem/email-ca-bundle.pem" \
        "${E}/pem/objsign-ca-bundle.pem" \
      || { echo "eMudhra root remaining in a PEM bundle" >&2; exit 1; }; \
    ! ls "${E}/pem/directory-hash" | grep -iqE 'emsign|emudhra|aaa_certificate_services' \
      || { echo "eMudhra root remaining in the OpenSSL hashed directory" >&2; exit 1; }; \
    ! keytool -list -v -keystore "${E}/java/cacerts" -storepass changeit 2>/dev/null | grep -iqE 'emudhra|emsign|AAA Certificate Services' \
      || { echo "eMudhra root remaining in the Java cacerts" >&2; exit 1; }

FROM ${BASE}
USER 0:0
# Empty BEFORE copying: COPY adds, it removes nothing (files of the old package, hashed entries).
RUN rm -rf /etc/pki/ca-trust /usr/share/pki /var/lib/rpm
COPY --from=ca /mnt/rootfs/etc/pki/ca-trust/ /etc/pki/ca-trust/
COPY --from=ca /mnt/rootfs/usr/share/pki/ /usr/share/pki/
COPY --from=ca /mnt/rootfs/var/lib/rpm/ /var/lib/rpm/
COPY --from=ca /mnt/rootfs/usr/bin/ca-legacy /mnt/rootfs/usr/bin/update-ca-trust /usr/bin/
# Guard in the FINAL image, with ITS JVM: the store that `-cacerts` actually opens.
RUN set -eu; \
    j="$(readlink -f "$(dirname "$(readlink -f "$(command -v java)")")/../lib/security/cacerts")"; \
    [ "${j}" = /etc/pki/ca-trust/extracted/java/cacerts ] \
      || { echo "the JRE cacerts (${j}) is no longer the one from update-ca-trust" >&2; exit 1; }; \
    n=$(keytool -list -cacerts -storepass changeit 2>/dev/null | grep -c trustedCertEntry); \
    [ "${n}" -gt 100 ] || { echo "JRE cacerts unreadable or nearly empty (${n} entries)" >&2; exit 1; }; \
    ! keytool -list -v -cacerts -storepass changeit 2>/dev/null | grep -iqE 'emudhra|emsign|AAA Certificate Services' \
      || { echo "eMudhra root left in the JRE cacerts" >&2; exit 1; }; \
    ! grep -iqE '^# .*(emsign|emudhra|aaa certificate services)' /etc/pki/ca-trust/extracted/pem/tls-ca-bundle.pem \
      || { echo "eMudhra root left in the TLS bundle" >&2; exit 1; }; \
    echo "JRE cacerts: ${n} entries, no eMudhra"
USER 1000
