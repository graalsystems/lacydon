# SPDX-License-Identifier: Apache-2.0
# polaris — le catalogue Iceberg REST de la PLATEFORME (ADR 0087, deploy/graal `polaris.image`), dérivé
# de la copie octet pour octet de apache/polaris:1.8.0. Écart à l'ADR
# 0087 §1 (« copie, sans reconstruction ») décidé par Vincent le 2026-11-11 : voir la « Précision du
# 2026-11-11 » de l'ADR. Premier build CI : le Trigger `graal-runtime-polaris-trigger` arrivait dans le même
# commit que ce fichier (#812) et n'existait pas encore au moment du push ; c'est le commit suivant qui le lance.
#
# UNE seule différence voulue avec l'amont : la confiance TLS.
#   1. `ca-certificates` 2025.2.80 (base UBI 9 de l'amont) → 2026.2.92, version EXACTE, des dépôts
#      UBI 9 que l'image déclare déjà (ubi-9-baseos-rpms) : CVE-2026-114406, retrait de confiance
#      d'intermédiaires eMudhra compromis (même affaire que CVE-2026-114820, openjdk.org/emudhra).
#      Le %post du paquet régénère le magasin système ET le cacerts du JRE : sur cette base,
#      /usr/lib/jvm/jre/lib/security/cacerts → /etc/pki/java/cacerts → /etc/pki/ca-trust/extracted/
#      java/cacerts, produit par update-ca-trust (mesuré le 2026-11-11).
#   2. Le paquet corrigé GARDE des racines eMudhra (mesuré le 2026-11-11 : ancres « emSign Root CA -
#      G1 », « - G2 », « - C2 », « ECC Root CA - C3 », « Root CS CA - G2 » ; « emSign Root CA - G1 »
#      encore dans tls-ca-bundle.pem et dans le cacerts Java). Même geste que backend/Dockerfile,
#      façon Red Hat : chaque ANCRE dont le libellé correspond au motif est extraite dans
#      /etc/pki/ca-trust/source/blocklist/, puis update-ca-trust réécrit tous les magasins dérivés.
#      Par MOTIF (pas par liste d'empreintes) : une future base qui en ajouterait une est couverte.
#   3. GARDE de build : le build ÉCHOUE si la version de ca-certificates n'est pas celle épinglée, ou
#      s'il reste une seule ancre eMudhra/emSign dans le magasin système, dans les bundles PEM servis
#      aux clients (tls, email, objsign) ou dans le cacerts du JRE.
#
# On garde l'identité, la commande (/opt/jboss/container/java/run/run-java.sh), le répertoire et la
# disposition de l'amont. `USER 10000:10001` = `polaris` de l'amont (uid=10000 gid=10001, mesuré),
# en numérique pour que le kubelet vérifie runAsNonRoot sans lire /etc/passwd ; le chart pose déjà
# runAsUser 10000 / runAsGroup 10001.
#
# Retour à la copie directe : dès qu'une version de Polaris > 1.8.0 sort avec ca-certificates ≥
# 2026.2.92 ET sans ancre eMudhra — supprimer ce dossier et son Trigger, et repointer polaris.env.
#
# BASE : l'image amont, épinglée par le digest de son manifeste linux/amd64 (celui de la copie que la CI
# de l'exploitant fait dans son registre). Par l'index multi-architecture :
#   --build-arg BASE=apache/polaris@sha256:347615e736cab2c9be0d8c464552ac930be4755302bb0aeb745216bbae99ba5b
# (l'index amont, qui résout en amd64 vers ce même manifeste).
ARG BASE=apache/polaris:1.8.0@sha256:532cb22f6ddaf479f0e6b7d50f5561cd4d5c001b4d6c02da984ca9321e8d16c0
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
