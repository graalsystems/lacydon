# SPDX-License-Identifier: Apache-2.0
# keycloak — le serveur d'identité de la PLATEFORME (deploy/keycloak, `keycloakx.image`), dérivé de l'image
# amont quay.io/keycloak/keycloak:26.7.4 telle que le chart la tire aujourd'hui (proxy Harbor `quay-proxy`),
# AU MÊME DIGEST. Décision de Vincent du 2026-11-12 (« continue »), même geste que runtime-images/polaris
# (ADR 0087, « Précision du 2026-11-11 ») ; motif et mesures : runtime-images/README.md, section « keycloak ».
# Pas une image de workload : elle n'est publiée dans graal-runtime que parce que c'est la chaîne qui construit,
# scanne et signe les images dérivées (Keycloak : Apache-2.0, la redistribuer ne pose pas de question).
#
# UNE seule différence voulue avec l'amont : la confiance TLS (CVE-2026-114406 / CVE-2026-114820,
# intermédiaires eMudhra compromis, openjdk.org/emudhra). Keycloak est le composant le plus exposé : TLS
# SORTANT vers les fournisseurs d'identité externes des locataires et vers le relais SMTP.
#   1. `ca-certificates` 2025.2.80 → 2026.2.92, version EXACTE, des dépôts UBI 9 (ubi-9-baseos-rpms).
#   2. Retrait des ancres eMudhra/emSign que le paquet corrigé GARDE (cinq, mesuré le 2026-11-11 sur Polaris),
#      par MOTIF, en liste de blocage Red Hat (/etc/pki/ca-trust/source/blocklist), puis régénération de TOUS
#      les magasins dérivés : bundles PEM, répertoire haché d'OpenSSL, edk2 et le cacerts Java
#      (/usr/lib/jvm/…/cacerts → /etc/pki/java/cacerts → /etc/pki/ca-trust/extracted/java/cacerts). Seul
#      openssl/ca-bundle.trust.crt les garde, et c'est voulu : en « TRUSTED CERTIFICATE » de REJET explicite
#      (c'est ainsi qu'update-ca-trust y écrit une liste de blocage) ; la garde ne le lit donc pas.
#   3. GARDE de build : échec si la version n'est pas celle épinglée, s'il reste une seule ancre eMudhra dans
#      un magasin, ou si le magasin que la JVM ouvre n'est plus celui d'update-ca-trust.
#
# POURQUOI DEUX ÉTAGES. L'amont est un ubi9-micro : ni microdnf, ni rpm, et `trust` y est INUTILISABLE
# (libp11-kit.so.0 absente, mesuré le 2026-11-12) — `update-ca-trust` n'y peut rien régénérer. L'étage `ca`
# fait donc le travail sur une COPIE de la racine de l'amont : `microdnf --installroot` (la base rpm de
# l'amont est mise à jour, ce que lit trivy), puis la liste de blocage et l'extraction avec les outils de
# l'étage, dont les sources de confiance sont rendues IDENTIQUES à celles de la copie (même paquet, même liste
# de blocage — garde par empreintes). L'étage final ne reçoit que les fichiers du paquet (/etc/pki/ca-trust,
# /usr/share/pki, ses deux scripts) et la base rpm ; les anciens répertoires sont VIDÉS avant la copie, sinon
# une entrée du répertoire haché d'OpenSSL retirée par l'extraction survivrait dans l'image.
#
# L'OUTIL de l'étage `ca` : un UBI 9.8 avec microdnf, p11-kit et keytool déjà copié dans Harbor et déjà tiré
# par la CI — la copie graal/polaris:1.8.0 (base ubi9/openjdk-21-runtime), au digest du FROM de
# runtime-images/polaris. Rien n'en passe dans l'image finale hors les fichiers du paquet ca-certificates
# (signé Red Hat, vérifié par microdnf). Aucune autre source UBI n'est joignable par la CI aujourd'hui : pas de
# proxy Harbor de registry.access.redhat.com, et kaniko ne réécrit que docker.io et quay.io.
#
# CE QUI NE CHANGE PAS : /opt/keycloak (aucun `kc.sh build` ajouté — l'amont n'en fait pas dans cette image et
# le chart lance `kc.sh start` sans `--optimized`, qui construit au démarrage comme avant), l'ENTRYPOINT, les
# ENV, le répertoire de travail et l'identité : `USER 1000` = `keycloak` de l'amont (uid 1000, gid primaire 0),
# numérique ; le chart pose runAsUser 1000 au niveau du pod.
#
# Retour à l'amont : dès qu'un Keycloak > 26.7.4 sort avec ca-certificates ≥ 2026.2.92 ET sans ancre eMudhra
# (la garde le dit) — supprimer ce dossier et son Trigger, repointer `keycloakx.image` sur quay-proxy.
#
# En local, sans accès au projet privé graal de Harbor :
#   --build-arg BUILDER=apache/polaris@sha256:347615e736cab2c9be0d8c464552ac930be4755302bb0aeb745216bbae99ba5b
# 2026-11-12 : 26.7.4 → 26.7.5 (correctif) — 26.7.4 porte 4 CRITICAL dans ses jars (netty-handler CVE-2026-75595,
# bcprov CVE-2026-8763 ×2, freemarker CVE-2026-84939), corrigées en 26.7.5 (0 CRITICAL mesuré, smoke vert, #827).
# Digest = manifeste linux/amd64 du proxy Harbor (index sha256:37dbaf6f…, identique à quay.io).
# Premier build CI relancé par #830 (le Trigger n'existait pas encore au push de #828 : synchro ~3 min).
ARG BASE=quay.io/keycloak/keycloak:26.7.5@sha256:6529db34610ce6328824218dce3bbe55c4ba4757bc5c8a09b5a4c746e28b6e9d
ARG BUILDER=apache/polaris:1.8.0@sha256:532cb22f6ddaf479f0e6b7d50f5561cd4d5c001b4d6c02da984ca9321e8d16c0
ARG CA_CERTIFICATES=2026.2.92_v9.0.319-90.3.el9_8
# 2026-12-05 : JDK de l'amont 21.0.12.1.1 → 21.0.13.1.2 (CVE-2026-114938, CRITICAL, Trivy de la CI). Même
# méthode que ca-certificates : le paquet signé Red Hat posé dans la copie de la base rpm (ce que lit Trivy),
# ses fichiers recopiés dans l'image finale, les liens versionnés de l'amont repointés. La garde échoue dès
# que l'amont change de JDK : alors retirer ce correctif (Keycloak ≥ 26.8.2 livre déjà 21.0.13).
ARG JDK_OLD=21.0.12.1.1-1.2.el9
ARG JDK=21.0.13.1.2-1.2.el9

FROM ${BASE} AS amont

FROM ${BUILDER} AS ca
ARG CA_CERTIFICATES
USER 0:0
# Pas `COPY --from=amont / …` : kaniko refuse de recopier la racine d'un étage (il lit /proc,
# « read /proc/1/attr/apparmor/current: invalid argument », v1.23.2, mesuré le 2026-11-12). On ne prend que
# ce que la transaction touche : la base rpm et les fichiers du paquet.
COPY --from=amont /var/lib/rpm/ /mnt/rootfs/var/lib/rpm/
COPY --from=amont /etc/pki/ /mnt/rootfs/etc/pki/
COPY --from=amont /usr/share/pki/ /mnt/rootfs/usr/share/pki/
COPY --from=amont /usr/bin/ca-legacy /usr/bin/update-ca-trust /mnt/rootfs/usr/bin/
# Dans la copie : le paquet TÉLÉCHARGÉ, signature Red Hat vérifiée (`rpm -K`, clés de l'outil), posé par
# `rpm --root -U` SANS scriptlet (microdnf ne connaît pas `tsflags=noscripts`). La racine partielle n'a pas de
# /bin/sh, et le %post (ca-legacy install, update-ca-trust) échouerait de toute façon dans l'amont : son
# `trust` n'a pas libp11-kit. Son effet est refait plus bas avec les outils de l'étage ; le %pre ne touche
# qu'aux anciens fichiers ORDINAIRES cacerts / ca-bundle.crt, qui sont ici des liens symboliques (sans effet).
# La base rpm de la copie est vérifiée juste après.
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
      || { echo "paquet ca-certificates téléchargé : signature Red Hat non vérifiée" >&2; exit 1; }; \
    rpm --root "${R}" -U --noscripts --notriggers /tmp/rpm/ca-certificates-*.rpm; \
    rm -f /tmp/rpm/ca-certificates-*.rpm; \
    [ "$(rpm -q --qf '%{VERSION}-%{RELEASE}' ca-certificates)" = "${CA_CERTIFICATES}" ] \
      || { echo "ca-certificates de l'outil n'est pas en ${CA_CERTIFICATES}" >&2; exit 1; }; \
    [ "$(rpm --root "${R}" -q --qf '%{VERSION}-%{RELEASE}' ca-certificates)" = "${CA_CERTIFICATES}" ] \
      || { echo "ca-certificates de Keycloak n'est pas en ${CA_CERTIFICATES}" >&2; exit 1; }; \
    empreinte() { ( cd "$1" && find . -printf '%y %m %p -> %l\n' | sort && find . -type f -print0 | sort -z | xargs -0r sha256sum ); }; \
    [ "$(empreinte /usr/share/pki)" = "$(empreinte "${R}/usr/share/pki")" ] \
      && [ "$(empreinte /etc/pki/ca-trust/source)" = "$(empreinte "${R}/etc/pki/ca-trust/source")" ] \
      || { echo "sources de confiance de l'outil et de Keycloak différentes : extraction non transposable" >&2; exit 1; }; \
    MOTIF='emsign|emudhra|aaa certificate services'; \
    n=0; \
    for uri in $(trust list --filter=ca-anchors | awk -v m="${MOTIF}" \
                   '/^pkcs11:/ {u=$0} /^ *label:/ {if (tolower($0) ~ m) print u}'); do \
      n=$((n + 1)); \
      trust extract --format=x509-file --filter="${uri}" "/etc/pki/ca-trust/source/blocklist/graal-emudhra-${n}.der"; \
    done; \
    echo "ancres eMudhra mises en liste de blocage : ${n}"; \
    [ "${n}" -gt 0 ] || { echo "aucune ancre eMudhra trouvée : motif ou magasin à revoir" >&2; exit 1; }; \
    cp -a /etc/pki/ca-trust/source/blocklist/graal-emudhra-*.der "${R}/etc/pki/ca-trust/source/blocklist/"; \
    update-ca-trust extract; \
    rm -rf "${R}/etc/pki/ca-trust/extracted"; \
    cp -a /etc/pki/ca-trust/extracted "${R}/etc/pki/ca-trust/extracted"; \
    [ "$(empreinte /etc/pki/ca-trust)" = "$(empreinte "${R}/etc/pki/ca-trust")" ] \
      || { echo "magasin de Keycloak différent de celui de l'outil après extraction" >&2; exit 1; }; \
    ! trust list --filter=ca-anchors | grep -iqE "label: .*(${MOTIF})" \
      || { echo "ancre eMudhra restante dans le magasin système" >&2; exit 1; }; \
    E="${R}/etc/pki/ca-trust/extracted"; \
    ! grep -iqE "^# .*(${MOTIF})" "${E}/pem/tls-ca-bundle.pem" "${E}/pem/email-ca-bundle.pem" \
        "${E}/pem/objsign-ca-bundle.pem" \
      || { echo "racine eMudhra restante dans un bundle PEM" >&2; exit 1; }; \
    ! ls "${E}/pem/directory-hash" | grep -iqE 'emsign|emudhra|aaa_certificate_services' \
      || { echo "racine eMudhra restante dans le répertoire haché d'OpenSSL" >&2; exit 1; }; \
    ! keytool -list -v -keystore "${E}/java/cacerts" -storepass changeit 2>/dev/null | grep -iqE 'emudhra|emsign|AAA Certificate Services' \
      || { echo "racine eMudhra restante dans le cacerts Java" >&2; exit 1; }

# JDK : sans scriptlet ni dépendance (les `alternatives` du %post sont refaites dans l'étage final).
ARG JDK
ARG JDK_OLD
RUN set -eu; \
    R=/mnt/rootfs; \
    DNF="microdnf -y --nodocs --setopt=install_weak_deps=0 --noplugins --config=/etc/dnf/dnf.conf \
         --setopt=reposdir=/etc/yum.repos.d --setopt=varsdir=/etc/dnf/vars --setopt=cachedir=/var/cache/dnf \
         --releasever=9"; \
    [ "$(rpm --root "${R}" -q --qf '%{VERSION}-%{RELEASE}' java-21-openjdk-headless)" = "${JDK_OLD}" ] \
      || { echo "le JDK de l'amont n'est plus ${JDK_OLD} : retirer ce correctif ou revoir JDK_OLD" >&2; exit 1; }; \
    mkdir -p /tmp/rpm; \
    ( cd /tmp/rpm && ${DNF} download "java-21-openjdk-headless-1:${JDK}.x86_64" ); \
    ${DNF} clean all; \
    rpm -K /tmp/rpm/java-21-openjdk-headless-*.rpm | grep -q ': digests signatures OK$' \
      || { echo "paquet du JDK téléchargé : signature Red Hat non vérifiée" >&2; exit 1; }; \
    rpm --root "${R}" -U --noscripts --notriggers --nodeps --excludedocs /tmp/rpm/java-21-openjdk-headless-*.rpm; \
    rm -rf /tmp/rpm; \
    [ "$(rpm --root "${R}" -q --qf '%{VERSION}-%{RELEASE}' java-21-openjdk-headless)" = "${JDK}" ] \
      || { echo "le JDK de la copie n'est pas en ${JDK}" >&2; exit 1; }; \
    mkdir -p /mnt/jdk/usr/lib/jvm /mnt/jdk/etc/java/java-21-openjdk /mnt/jdk/usr/lib/.build-id; \
    cp -a "${R}/usr/lib/jvm/java-21-openjdk-${JDK}.x86_64" /mnt/jdk/usr/lib/jvm/; \
    cp -a "${R}/etc/java/java-21-openjdk/java-21-openjdk-${JDK}.x86_64" /mnt/jdk/etc/java/java-21-openjdk/; \
    if [ -d "${R}/usr/lib/.build-id" ]; then cp -a "${R}/usr/lib/.build-id/." /mnt/jdk/usr/lib/.build-id/; fi

FROM ${BASE}
ARG JDK
ARG JDK_OLD
USER 0:0
# JDK corrigé : les répertoires versionnés de l'amont partent, ceux du paquet arrivent, et chaque lien qui
# visait l'ancienne version (alternatives, jre-*) vise la nouvelle.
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
    [ -z "${reste}" ] || { echo "liens restants vers le JDK ${JDK_OLD} : ${reste}" >&2; exit 1; }; \
    [ "$(readlink -f "$(command -v java)")" = "/usr/lib/jvm/java-21-openjdk-${JDK}.x86_64/bin/java" ] \
      || { echo "java ne résout pas vers le JDK ${JDK}" >&2; exit 1; }; \
    java -version 2>&1 | grep -q 'version "21\.0\.13' || { echo "java -version n'est pas 21.0.13" >&2; java -version >&2; exit 1; }
# Vider AVANT de copier : COPY ajoute, il ne retire rien (fichiers de l'ancien paquet, entrées hachées).
RUN rm -rf /etc/pki/ca-trust /usr/share/pki /var/lib/rpm
COPY --from=ca /mnt/rootfs/etc/pki/ca-trust/ /etc/pki/ca-trust/
COPY --from=ca /mnt/rootfs/usr/share/pki/ /usr/share/pki/
COPY --from=ca /mnt/rootfs/var/lib/rpm/ /var/lib/rpm/
COPY --from=ca /mnt/rootfs/usr/bin/ca-legacy /mnt/rootfs/usr/bin/update-ca-trust /usr/bin/
# Garde dans l'image FINALE, avec SA JVM : le magasin que `-cacerts` ouvre réellement.
RUN set -eu; \
    j="$(readlink -f "$(dirname "$(readlink -f "$(command -v java)")")/../lib/security/cacerts")"; \
    [ "${j}" = /etc/pki/ca-trust/extracted/java/cacerts ] \
      || { echo "le cacerts du JRE (${j}) n'est plus celui d'update-ca-trust" >&2; exit 1; }; \
    n=$(keytool -list -cacerts -storepass changeit 2>/dev/null | grep -c trustedCertEntry); \
    [ "${n}" -gt 100 ] || { echo "cacerts du JRE illisible ou presque vide (${n} entrées)" >&2; exit 1; }; \
    ! keytool -list -v -cacerts -storepass changeit 2>/dev/null | grep -iqE 'emudhra|emsign|AAA Certificate Services' \
      || { echo "racine eMudhra restante dans le cacerts du JRE" >&2; exit 1; }; \
    ! grep -iqE '^# .*(emsign|emudhra|aaa certificate services)' /etc/pki/ca-trust/extracted/pem/tls-ca-bundle.pem \
      || { echo "racine eMudhra restante dans le bundle TLS" >&2; exit 1; }; \
    echo "cacerts du JRE : ${n} entrées, aucune eMudhra"
USER 1000
