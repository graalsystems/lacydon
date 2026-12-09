# SPDX-License-Identifier: Apache-2.0
# knime — runtime du type `knime` (docs/design/orchestrateur-runs.md §3.14, catalogue §3.27) :
# KNIME Analytics Platform 5.8.4 (archive Linux officielle, JRE embarqué), en batch sans IHM :
#   knime -nosplash -reset -nosave -consoleLog -data <espace de travail> \
#         -application org.knime.product.KNIME_BATCH_APPLICATION \
#         -workflowFile=/workspace/files/<archive.knwf> -preferences=/opt/graal/run/preferences.epf \
#         -vmargs -Xmx${GRAAL_HEAP_MB}m
#
# VERSION : 5.8.4 est la dernière 5.8.x publiée (5.8.5 absente de download.knime.org, relevé le
# 2026-09-28) et la dernière série dont l'archive de base livre l'application batch. À partir de
# 5.9, le batch est une extension séparée que KNIME ne distribue plus (fin annoncée au 13 avril
# 2026) : la 5.12.0 sortait en 5, « KNIME Batch Executor is not installed ». NE PAS monter en 5.9+
# sans remplacer le batch. La série 5.8 ne recevra plus de correctifs : version FIGÉE (README).
#
# LICENCE : KNIME AP est sous GPLv3 (avec permissions additionnelles, § 7 de la GPL) pour ses
# greffons cœur, EPL pour la plate-forme Eclipse et des licences propres pour d'autres greffons
# (LICENSE.TXT et licenses/ de l'archive, conservés dans /opt/knime). Image redistribuée SANS
# modification du code : seul knime.ini est ajusté (ci-dessous). À signaler dans le README.
#
# Extensions : celles de l'archive de base seulement. En ajouter demande le directeur p2 contre le
# site de mise à jour de KNIME au build (réseau, pas de somme de contrôle stable) : non fait ici.
#
# knime.ini, deux ajouts :
#   --launcher.appendVmargs : sans lui, un `-vmargs -Xmx…` en ligne de commande (la fiche §3.14,
#     comme T/knime.run.sh.ftl:27) REMPLACE tous les -vmargs de knime.ini, dont les --add-opens
#     dont KNIME a besoin ; avec lui, ils s'ajoutent (le dernier -Xmx l'emporte).
#   -Djava.awt.headless=true : pas d'affichage dans un pod.
#   -Dorg.knime.js.cef.skip_windowless_chromium_initialization=true : sans lui, KNIME 5.8
#     démarre un Chromium (CEF) « windowless » au chargement du premier workflow, même en batch,
#     et le batch meurt en UnsatisfiedLinkError (libwayland-client, nss, gtk… absents, mesuré le
#     2026-09-28). Propriété lue par org.knime.js.cef.InitWindowlessCEF ; les vues JavaScript
#     n'ont pas de sens en batch. Plutôt que ~20 bibliothèques graphiques dans l'image.
#   -Dosgi.configuration.area=/tmp/knime-configuration : la zone de configuration d'Equinox, où
#     OSGi EXTRAIT les bibliothèques natives des greffons (libsnappyjava.so, dont dépend le format
#     de table par défaut) puis les charge. Par défaut elle est dans ~/.eclipse : sur un HOME
#     monté noexec, « failed to map segment from shared object » et tout nœud échoue (mesuré le
#     2026-09-28). /tmp est le seul chemin que les conventions garantissent exécutable.
# Écritures : l'installation (/opt/knime) est en lecture seule ; zone de configuration dans /tmp
# (ci-dessus), l'espace de travail va dans -data (HOME ou /workspace), les fichiers temporaires
# dans /tmp. Compatible readOnlyRootFilesystem.
# Contrat pod (§6.4) : tini en PID 1, curl, uid/gid 10001.

# --- étape 1 : téléchargement vérifié (sha256 publié par KNIME, knime_5.8.4…tar.gz.sha256) ---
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

# CVE-2026-114820 (CVSS 9.1, avis OpenJDK du 2026-10-24, JDK-8395690) : les clés de huit intermédiaires
# eMudhra sont compromises ; une JVM qui fait confiance aux racines emSign accepte un certificat forgé.
# trivy ne voit pas un JRE posé par archive : aucun rapport ne le signalait. Geste de
# https://openjdk.org/emudhra, même recette que backend/Dockerfile (#801) : retrait PAR MOTIF (alias ou
# sujet), puis garde — le build échoue si le magasin est illisible ou s'il y reste une entrée
# eMudhra/emSign/« AAA Certificate Services ». Le JRE est celui que KNIME livre dans ses greffons
# (Temurin 17.0.5+8, org.knime.binary.jre.linux.x86_64_17.0.5.20221116) : fait ici, dans l'étape de
# téléchargement, et recopié tel quel. Le build échoue s'il n'y a pas exactement UN JRE et UN cacerts.
# Images publiées au 2026-11-11 (sha256:53dc6e00… et 9212840b…) : 144 entrées dont 4 emSign et
# « AAA Certificate Services » (Comodo) → 139. À retirer quand KNIME livrera un JRE qui porte JDK-8395690.
# CVE-2026-114938 (CRITICAL, OpenJDK, compilateur JIT sur x86-64 AVX-512 VBMI) : JDK du 2026-11-17 au moins
# (11.0.33.1, 17.0.21.1, 21.0.13.1, 25.0.5.1). Garde : le build échoue si la JVM n'est pas à cette version.
# Le JRE des greffons KNIME (Temurin 17.0.5) est remplacé par Temurin 17.0.21.1, même chemin.
COPY --from=jre17 /opt/java/openjdk /tmp/jre17
RUN set -- /opt/knime/plugins/org.knime.binary.jre.linux.x86_64_*/jre; \
    [ "$#" -eq 1 ] || { echo "JRE de KNIME : $# trouvé(s), 1 attendu" >&2; exit 1; }; \
    rm -rf "$1" && mv /tmp/jre17 "$1" \
    && "$1/bin/java" -version 2>&1 | grep -q 'version "17\.0\.21\.1' \
    || { echo "JRE de KNIME : 17.0.21.1 attendu" >&2; exit 1; }
RUN set -- /opt/knime/plugins/org.knime.binary.jre.linux.x86_64_*/jre; \
    [ "$#" -eq 1 ] && [ -x "$1/bin/keytool" ] || { echo "JRE de KNIME : $# trouvé(s), 1 attendu" >&2; exit 1; }; \
    jre=$1; ks=$jre/lib/security/cacerts; \
    [ "$(find /opt/knime -name cacerts | wc -l)" -eq 1 ] || { echo "plus d'un cacerts sous /opt/knime" >&2; exit 1; }; \
    kt() { "$jre/bin/keytool" -J-Duser.language=en -storepass changeit -keystore "$ks" "$@"; }; \
    kt -list >/dev/null \
    && kt -list -v \
       | awk '/^Alias name: /{a=substr($0,13)} /^Owner: /{if (tolower(a" "$0) ~ /emudhra|emsign|aaa certificate services/) print a}' \
       | while IFS= read -r a; do kt -delete -alias "$a" || exit 1; done \
    && ! kt -list -v | grep -iqE 'emudhra|emsign|AAA Certificate Services'

# --- étape 2 : image finale ---
FROM ubuntu:24.04@sha256:008173c23f95b170204355c12626cb5a965d779a7e1283b09e9cffbb1bf33ca3

# Paquets Ubuntu 24.04 épinglés. libx11-6 : la bibliothèque du lanceur natif (eclipse_*.so) y est liée,
# même en -nosplash ; GTK n'est pas nécessaire en batch.
# libfreetype6, fontconfig et une police : le JRE de KNIME (libfontmanager.so) en a besoin dès
# qu'un nœud mesure du texte — l'écriture Excel du workflow du smoke échouait sans libfreetype
# (mesuré le 2026-09-28).
# OpenShift (UID arbitraire, GID 0) : chemins inscriptibles en 10001:0, g=u (registre F9.5, 2026-10-10).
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
