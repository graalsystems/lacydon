# SPDX-License-Identifier: Apache-2.0
# keycloak: the identity server of the PLATFORM (deploy/keycloak, `keycloakx.image`), derived from the
# upstream image quay.io/keycloak/keycloak:26.7.4 as the chart pulls it today (Harbor `quay-proxy` proxy),
# AT THE SAME DIGEST. Vincent's decision of 2026-11-12 ("continue"), same procedure as runtime-images/polaris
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
# Return to upstream: as soon as a Keycloak > 26.7.4 comes out with ca-certificates ≥ 2026.2.92 AND without
# an eMudhra anchor (the guard says so): delete this folder and its Trigger, repoint `keycloakx.image` to
# quay-proxy.
#
# Locally, without access to the private graal project of Harbor:
#   --build-arg BUILDER=apache/polaris@sha256:347615e736cab2c9be0d8c464552ac930be4755302bb0aeb745216bbae99ba5b
# 2026-11-12: 26.7.4 → 26.7.5 (patch release): 26.7.4 carries 4 CRITICAL in its jars (netty-handler
# CVE-2026-75595, bcprov CVE-2026-8763 ×2, freemarker CVE-2026-84939), fixed in 26.7.5 (0 CRITICAL
# measured, smoke green, #827).
# Digest = linux/amd64 manifest of the Harbor proxy (index sha256:37dbaf6f…, identical to quay.io).
# First CI build restarted by #830 (the Trigger did not exist yet at the push of #828: sync ~3 min).
ARG BASE=quay.io/keycloak/keycloak:26.7.5@sha256:6529db34610ce6328824218dce3bbe55c4ba4757bc5c8a09b5a4c746e28b6e9d
ARG BUILDER=apache/polaris:1.8.0@sha256:532cb22f6ddaf479f0e6b7d50f5561cd4d5c001b4d6c02da984ca9321e8d16c0
ARG CA_CERTIFICATES=2026.2.92_v9.0.319-90.3.el9_8
# 2026-12-05: upstream JDK 21.0.12.1.1 → 21.0.13.1.2 (CVE-2026-114938, CRITICAL, CI's Trivy). Same
# method as ca-certificates: the Red Hat signed package installed into the copy of the rpm database (which
# is what Trivy reads), its files copied into the final image, the upstream versioned links repointed. The
# guard fails as soon as upstream changes JDK: then remove this fix (Keycloak ≥ 26.8.2 already ships 21.0.13).
ARG JDK_OLD=21.0.12.1.1-1.2.el9
ARG JDK=21.0.13.1.2-1.2.el9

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
# The rpm database of the copy is checked right after.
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
    rpm --root "${R}" -U --noscripts --notriggers /tmp/rpm/ca-certificates-*.rpm; \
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

# JDK: without scriptlet or dependency (the `alternatives` of the %post are redone in the final stage).
ARG JDK
ARG JDK_OLD
RUN set -eu; \
    R=/mnt/rootfs; \
    DNF="microdnf -y --nodocs --setopt=install_weak_deps=0 --noplugins --config=/etc/dnf/dnf.conf \
         --setopt=reposdir=/etc/yum.repos.d --setopt=varsdir=/etc/dnf/vars --setopt=cachedir=/var/cache/dnf \
         --releasever=9"; \
    [ "$(rpm --root "${R}" -q --qf '%{VERSION}-%{RELEASE}' java-21-openjdk-headless)" = "${JDK_OLD}" ] \
      || { echo "the upstream JDK is no longer ${JDK_OLD}: remove this fix or review JDK_OLD" >&2; exit 1; }; \
    mkdir -p /tmp/rpm; \
    ( cd /tmp/rpm && ${DNF} download "java-21-openjdk-headless-1:${JDK}.x86_64" ); \
    ${DNF} clean all; \
    rpm -K /tmp/rpm/java-21-openjdk-headless-*.rpm | grep -q ': digests signatures OK$' \
      || { echo "downloaded JDK package: Red Hat signature not verified" >&2; exit 1; }; \
    rpm --root "${R}" -U --noscripts --notriggers --nodeps --excludedocs /tmp/rpm/java-21-openjdk-headless-*.rpm; \
    rm -rf /tmp/rpm; \
    [ "$(rpm --root "${R}" -q --qf '%{VERSION}-%{RELEASE}' java-21-openjdk-headless)" = "${JDK}" ] \
      || { echo "the JDK of the copy is not at ${JDK}" >&2; exit 1; }; \
    mkdir -p /mnt/jdk/usr/lib/jvm /mnt/jdk/etc/java/java-21-openjdk /mnt/jdk/usr/lib/.build-id; \
    cp -a "${R}/usr/lib/jvm/java-21-openjdk-${JDK}.x86_64" /mnt/jdk/usr/lib/jvm/; \
    cp -a "${R}/etc/java/java-21-openjdk/java-21-openjdk-${JDK}.x86_64" /mnt/jdk/etc/java/java-21-openjdk/; \
    if [ -d "${R}/usr/lib/.build-id" ]; then cp -a "${R}/usr/lib/.build-id/." /mnt/jdk/usr/lib/.build-id/; fi

FROM ${BASE}
ARG JDK
ARG JDK_OLD
USER 0:0
# Fixed JDK: the upstream versioned directories go, those of the package arrive, and every link that
# pointed to the old version (alternatives, jre-*) points to the new one.
RUN rm -rf "/usr/lib/jvm/java-21-openjdk-${JDK_OLD}.x86_64" "/usr/lib/jvm/jre-21-openjdk-${JDK_OLD}.x86_64" \
      "/etc/java/java-21-openjdk/java-21-openjdk-${JDK_OLD}.x86_64"; \
    find /usr/lib/.build-id -lname "*${JDK_OLD}*" -delete 2>/dev/null || true
COPY --from=ca /mnt/jdk/usr/lib/jvm/ /usr/lib/jvm/
COPY --from=ca /mnt/jdk/etc/java/ /etc/java/
COPY --from=ca /mnt/jdk/usr/lib/.build-id/ /usr/lib/.build-id/
RUN set -eu; \
    ln -s "java-21-openjdk-${JDK}.x86_64" "/usr/lib/jvm/jre-21-openjdk-${JDK}.x86_64"; \
    for l in /etc/alternatives/* /usr/lib/jvm/*; do \
      [ -L "${l}" ] || continue; \
      t="$(readlink "${l}")"; \
      case "${t}" in *"${JDK_OLD}"*) ln -sfn "$(printf '%s' "${t}" | sed "s/${JDK_OLD}/${JDK}/g")" "${l}";; esac; \
    done; \
    reste="$(find / -xdev -lname "*${JDK_OLD}*" 2>/dev/null || true)"; \
    [ -z "${reste}" ] || { echo "links to JDK ${JDK_OLD} still present: ${reste}" >&2; exit 1; }; \
    [ "$(readlink -f "$(command -v java)")" = "/usr/lib/jvm/java-21-openjdk-${JDK}.x86_64/bin/java" ] \
      || { echo "java does not resolve to JDK ${JDK}" >&2; exit 1; }; \
    java -version 2>&1 | grep -q 'version "21\.0\.13' || { echo "java -version is not 21.0.13" >&2; java -version >&2; exit 1; }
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
