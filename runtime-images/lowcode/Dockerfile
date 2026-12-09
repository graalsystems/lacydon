# SPDX-License-Identifier: Apache-2.0
# lowcode — image de l'init `lowcode` (orchestrateur-runs.md §3.4, §3.27 ; revue
# 2026-09-27 C11.3). L'init fait `GET $GRAAL_API/api/v1/runs/self/code` avec le
# jeton de run, puis décompresse l'archive dans /workspace ; le run continue avec
# l'image du mode traduit (python, spark, …). Aucune compilation, aucun pip install
# en ligne, plus de `chmod --recursive` (que BusyBox refuse : c'est ce qui faisait
# échouer l'init legacy sur la toolbox).
#
# Contenu = celui de la toolbox utile à cet init (bash, curl, jq, unzip, tini),
# sur le MÊME socle Alpine 3.21, épinglé au même digest et avec les mêmes versions de
# paquets. Deux écarts assumés avec « toolbox + unzip » (§3.27) :
# - pas de `FROM toolbox` : la toolbox n'est dans aucun registre, donc sans digest à
#   épingler (convention runtime-images) ; à reconsidérer quand Harbor la servira ;
# - pas d'aws-cli ni de busybox-static : l'init ne parle qu'à graal-api (aucun accès
#   S3), et la copie d'outils statiques est le rôle de l'init `graal-tools` (toolbox,
#   §3.5). Mesuré le 2026-09-28 : 17 Mo ici, 193 Mo pour la toolbox (aws-cli et son
#   Python font l'essentiel de l'écart).
FROM alpine:3.21@sha256:ce64758a109eb420d874a118f87920e625e12d3634e03b4a5573fd9f6e5d3507

# Versions figées à la snapshot apk d'alpine:3.21 (3.21.8), relevées le 2026-09-28.
# OpenShift (UID arbitraire, GID 0) : chemins inscriptibles en 10001:0, g=u (registre F9.5, 2026-10-10).
RUN apk add --no-cache \
        bash=5.2.37-r0 \
        curl=8.14.1-r3 \
        jq=1.8.2-r0 \
        unzip=6.0-r15 \
        ca-certificates=20261020-r0 \
        tini-static=0.19.0-r3 \
    && ln -s /sbin/tini-static /usr/bin/tini \
    && addgroup -g 10001 graal \
    && adduser -D -u 10001 -G graal -h /home/graal -s /bin/bash graal \
    && mkdir -p /workspace \
    && chown -R 10001:0 /home/graal /workspace \
    && chmod -R g=u /home/graal /workspace

ENV HOME=/home/graal
WORKDIR /workspace
# La version lisible de l'image. La CI publie des tags de SHA seulement
# (registry.example.com/graal-runtime/<nom>:<SHA du commit>) : c'est ici qu'on la lit.
LABEL org.opencontainers.image.version="3.21" \
      org.opencontainers.image.title="graal lowcode init" \
      org.opencontainers.image.source="https://github.com/graalsystems/lacydon"

USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["/bin/sh"]
