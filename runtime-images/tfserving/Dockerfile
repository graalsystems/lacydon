# SPDX-License-Identifier: Apache-2.0
# tfserving — serving des modèles TensorFlow (docs/design/orchestrateur-runs.md §4.3 ;
# catalogue §3.27). Socle : image officielle TensorFlow Serving 2.20.0 (Ubuntu 22.04),
# Apache-2.0.
#
# Contrat (§4.3) : REST sur 8080, `--model_base_path=/models/<nom>` (MODEL_NAME).
# TF Serving n'a AUCUNE option d'adresse d'écoute (vérifié : `tensorflow_model_server
# --help` de 2.20.0 ne connaît que --port, --rest_api_port et --grpc_socket_path) : le
# REST écoute donc sur 0.0.0.0:8080, protégé par le réseau seulement (§4.3). Pour
# réduire la surface, le gRPC TCP est coupé (--port=0) et servi sur une socket UNIX
# (/tmp/tfserving-grpc.sock), joignable seulement depuis le pod.
#
# Écarts au socle : tini (PID 1) et curl ajoutés (versions apt épinglées) ; uid/gid 10001
# (le socle tourne en root) ; démarrage par graal-tfserving-start. Rien n'est écrit hors
# de /tmp : compatible readOnlyRootFilesystem.
FROM tensorflow/serving:2.20.0@sha256:8a208c2322975a1bf04d9c70f2138ef38517bca966d4bd7816ded34e0a9bb257

LABEL org.opencontainers.image.title="graal-runtime/tfserving" \
      org.opencontainers.image.licenses="Apache-2.0"

ARG DEBIAN_FRONTEND=noninteractive
# OpenShift (UID arbitraire, GID 0) : chemins inscriptibles en 10001:0, g=u (registre F9.5, 2026-10-10).
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-1 \
        curl=7.81.0-1ubuntu1.30 \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd -g 10001 graal \
    && useradd -u 10001 -g graal -d /home/graal -m -s /bin/bash graal \
    && mkdir -p /models \
    && chown -R 10001:0 /models /home/graal \
    && chmod -R g=u /models /home/graal

COPY --chmod=0755 graal-tfserving-start.sh /usr/local/bin/graal-tfserving-start

ENV HOME=/home/graal \
    MODEL_BASE_PATH=/models \
    MODEL_NAME=model \
    TFS_REST_PORT=8080
WORKDIR /home/graal
USER 10001:10001

EXPOSE 8080
ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["/usr/local/bin/graal-tfserving-start"]
