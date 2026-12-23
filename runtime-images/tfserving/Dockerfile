# SPDX-License-Identifier: Apache-2.0
# tfserving — serving of TensorFlow models (docs/design/run-orchestrator.md §4.3;
# catalog §3.27). Base: official TensorFlow Serving 2.20.0 image (Ubuntu 22.04),
# Apache-2.0.
#
# Contract (§4.3): REST on 8080, `--model_base_path=/models/<name>` (MODEL_NAME).
# TF Serving has NO listen address option (verified: `tensorflow_model_server
# --help` of 2.20.0 only knows --port, --rest_api_port and --grpc_socket_path): REST
# therefore listens on 0.0.0.0:8080, protected by the network only (§4.3). To
# reduce the surface, TCP gRPC is turned off (--port=0) and served on a UNIX socket
# (/tmp/tfserving-grpc.sock), reachable only from the pod.
#
# Deviations from the base: tini (PID 1) and curl added (pinned apt versions); uid/gid 10001
# (the base runs as root); startup through graal-tfserving-start. Nothing is written outside
# /tmp: compatible with readOnlyRootFilesystem.
FROM tensorflow/serving:2.20.0@sha256:8a208c2322975a1bf04d9c70f2138ef38517bca966d4bd7816ded34e0a9bb257

LABEL org.opencontainers.image.title="graal-runtime/tfserving" \
      org.opencontainers.image.licenses="Apache-2.0"

ARG DEBIAN_FRONTEND=noninteractive
# OpenShift (arbitrary UID, GID 0): writable paths as 10001:0, g=u (register F9.5, 2026-10-10).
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
