# SPDX-License-Identifier: Apache-2.0
# polaris-admin-tool — l'outil d'administration de Polaris, initContainer `bootstrap` de deploy/graal
# (`polaris.adminToolImage` : crée le schéma et le principal root du realm), dérivé de la copie octet pour
# octet de apache/polaris-admin-tool:1.8.0. MÊME Dockerfile que
# runtime-images/polaris, à la base près : décision de Vincent du 2026-11-12 (« continue »), qui étend à l'outil
# la « Précision du 2026-11-11 » de l'ADR 0087. Motif : CVE-2026-114406 (ca-certificates 2025.2.80 de la base
# UBI 9) et CVE-2026-114820 (racines emSign du cacerts du JRE : 12 lignes eMudhra/emSign au `keytool -list -v`,
# mesuré le 2026-11-12). L'outil ne parle qu'à PostgreSQL, sans TLS vers une AC publique : l'exposition est
# faible, mais c'est la seule image du catalogue qui justifiait encore l'exception de .trivyignore.yaml.
#
# UNE seule différence voulue avec l'amont, la confiance TLS — les trois points de runtime-images/polaris :
#   1. `ca-certificates` → 2026.2.92, version EXACTE, des dépôts UBI 9 que l'image déclare déjà
#      (ubi-9-baseos-rpms) ; son %post régénère le magasin système ET le cacerts du JRE
#      (/usr/lib/jvm/jre/lib/security/cacerts → /etc/pki/java/cacerts → /etc/pki/ca-trust/extracted/java/cacerts).
#   2. Les ancres eMudhra/emSign que le paquet corrigé garde : liste de blocage Red Hat par MOTIF, puis
#      update-ca-trust.
#   3. GARDE de build : version du paquet, aucune ancre eMudhra dans le magasin système, les bundles PEM ou le
#      cacerts du JRE, et le cacerts du JRE toujours celui d'update-ca-trust.
#
# On garde l'identité, la commande (/opt/jboss/container/java/run/run-java.sh), le répertoire (/home/polaris)
# et la disposition de l'amont. `USER 10000:10001` = `polaris` de l'amont, en numérique ; le chart pose déjà
# runAsUser 10000 / runAsGroup 10001.
#
# Retour à la copie directe : avec runtime-images/polaris (même version, même condition : Polaris > 1.8.0 dont
# la base porte ca-certificates ≥ 2026.2.92 ET aucune ancre eMudhra) — supprimer ce dossier et son Trigger,
# remettre VALUES=deploy/graal/values.yaml:polaris.adminToolImage dans polaris-admin-tool.env.
#
# BASE : l'image amont, épinglée par le digest de son manifeste linux/amd64 (celui de la copie que la CI
# de l'exploitant fait dans son registre). Par l'index multi-architecture :
#   --build-arg BASE=apache/polaris-admin-tool@sha256:34dde19bb321aef5925a14ba90b69e26e982a5dcbda76a9d0cfc1aac1534ba4e
# (l'index amont, qui résout en amd64 vers ce même manifeste).
ARG BASE=apache/polaris-admin-tool:1.8.0@sha256:5b0a4f3af36478d386cfe4f12286cccb53614e4712cb6733bb03f83c98145285
FROM ${BASE}

ARG CA_CERTIFICATES=2026.2.92_v9.0.319-90.3.el9_8
# 2026-12-05 : JDK de la base 21.0.12.1.1 → 21.0.13.1.2 (CVE-2026-114938, CRITICAL, Trivy de la CI), paquet
# signé Red Hat des dépôts UBI 9. Version VÉRIFIÉE ; à retirer quand la base livre ≥ 21.0.13.
ARG JDK=21.0.13.1.2-1.2.el9

USER 0:0
RUN set -eu; \
    microdnf -y --nodocs --setopt=install_weak_deps=0 update "java-21-openjdk-headless-1:${JDK}"; \
    microdnf clean all; \
    [ "$(rpm -q --qf '%{VERSION}-%{RELEASE}' java-21-openjdk-headless)" = "${JDK}" ] \
      || { echo "java-21-openjdk-headless n'est pas en ${JDK}" >&2; exit 1; }; \
    java -version 2>&1 | grep -q 'version "21\.0\.13' \
      || { echo "java -version n'est pas 21.0.13" >&2; java -version >&2; exit 1; }
RUN set -eu; \
    microdnf -y --nodocs --setopt=install_weak_deps=0 update "ca-certificates-${CA_CERTIFICATES}"; \
    microdnf clean all; \
    [ "$(rpm -q --qf '%{VERSION}-%{RELEASE}' ca-certificates)" = "${CA_CERTIFICATES}" ] \
      || { echo "ca-certificates n'est pas en ${CA_CERTIFICATES}" >&2; exit 1; }; \
    MOTIF='emsign|emudhra|aaa certificate services'; \
    n=0; \
    for uri in $(trust list --filter=ca-anchors | awk -v m="${MOTIF}" \
                   '/^pkcs11:/ {u=$0} /^ *label:/ {if (tolower($0) ~ m) print u}'); do \
      n=$((n + 1)); \
      trust extract --format=x509-file --filter="${uri}" "/etc/pki/ca-trust/source/blocklist/graal-emudhra-${n}.der"; \
    done; \
    echo "ancres eMudhra mises en liste de blocage : ${n}"; \
    update-ca-trust extract; \
    ! trust list --filter=ca-anchors | grep -iqE "label: .*(${MOTIF})" \
      || { echo "ancre eMudhra restante dans le magasin système" >&2; exit 1; }; \
    ! grep -iqE "^# .*(${MOTIF})" /etc/pki/ca-trust/extracted/pem/tls-ca-bundle.pem \
        /etc/pki/ca-trust/extracted/pem/email-ca-bundle.pem /etc/pki/ca-trust/extracted/pem/objsign-ca-bundle.pem \
      || { echo "racine eMudhra restante dans un bundle PEM" >&2; exit 1; }; \
    ! keytool -list -v -cacerts -storepass changeit 2>/dev/null | grep -iqE 'emudhra|emsign|AAA Certificate Services' \
      || { echo "racine eMudhra restante dans le cacerts du JRE" >&2; exit 1; }; \
    [ "$(readlink -f /usr/lib/jvm/jre/lib/security/cacerts)" = /etc/pki/ca-trust/extracted/java/cacerts ] \
      || { echo "le cacerts du JRE n'est plus celui d'update-ca-trust" >&2; exit 1; }

USER 10000:10001
