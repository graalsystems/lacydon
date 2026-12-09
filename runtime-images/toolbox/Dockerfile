# SPDX-License-Identifier: Apache-2.0
# toolbox — utilitaires (bash, curl, jq, unzip, aws-cli) des init-containers du
# graphe de run (`unseal`, `fetch`, `graal-tools`) et runtime du type `bash`
# (orchestrateur-runs.md §3.2, §3.27, §6.4). Remplace dwdraju/alpine-curl-jq et
# amazon/aws-cli. Non-root par défaut (uid/gid 10001), PSA restricted friendly,
# compatible readOnlyRootFilesystem (écritures dans HOME, /tmp, /workspace).
#
# `kubectl` RETIRÉ (§3.2, §3.27) : plus aucun conteneur de run ne parle à l'API
# Kubernetes (automountServiceAccountToken: false, egress apiserver fermé).
#
# `krb5` (MIT, `kinit`) : l'init-container `kinit` d'un run qui cite une connexion HDFS kerbérisée (ADR 0105, H1)
# ouvre le ticket à partir de la keytab du Secret du run ; le conteneur principal ne lit que le cache.
#
# `tini-static` et `busybox-static` : binaires STATIQUES que l'init `graal-tools`
# copie (mode 0555) dans /opt/graal/bin des pods dont l'image n'est pas une image
# graal-runtime (§3.5) — /sbin/tini-static et /bin/busybox.static, chemins relevés
# sur Alpine 3.21.8. /usr/bin/tini (PID 1 de cette image, §3.27) pointe sur le même
# binaire statique : un seul tini dans l'image.
FROM alpine:3.21@sha256:ce64758a109eb420d874a118f87920e625e12d3634e03b4a5573fd9f6e5d3507

# Versions figées à la snapshot apk d'alpine:3.21 (3.21.8), revérifiées le 2026-09-28 ;
# curl et ca-certificates remontés le 2026-10-29 (r2 et 20260909 retirés du dépôt Alpine : build cassé).
# Paquets alpine natifs uniquement : aucun binaire téléchargé à la main.
# OpenShift (UID arbitraire, GID 0) : chemins inscriptibles en 10001:0, g=u (registre F9.5, 2026-10-10).
RUN apk add --no-cache \
        bash=5.2.37-r0 \
        curl=8.14.1-r3 \
        jq=1.8.2-r0 \
        unzip=6.0-r15 \
        ca-certificates=20261020-r0 \
        aws-cli=2.22.10-r0 \
        tini-static=0.19.0-r3 \
        busybox-static=1.37.0-r15 \
        krb5=1.21.3-r0 \
    && ln -s /sbin/tini-static /usr/bin/tini \
    && addgroup -g 10001 graal \
    && adduser -D -u 10001 -G graal -h /home/graal -s /bin/bash graal \
    && mkdir -p /workspace \
    && chown -R 10001:0 /home/graal /workspace \
    && chmod -R g=u /home/graal /workspace

ENV HOME=/home/graal
WORKDIR /home/graal
USER 10001:10001

# tini en PID 1 : relaie SIGTERM au groupe de l'enfant (-g), récolte les zombies,
# rend le code de sortie de l'enfant (§6.4). Le pod pose de toute façon sa propre
# `command` (tini compris) ; cet ENTRYPOINT couvre `docker run` et les `args` seuls.
ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["/bin/bash"]
