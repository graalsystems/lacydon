# SPDX-License-Identifier: Apache-2.0
# llm-cpu — le serveur de VECTEURS de la passerelle LLM (ADR 0115) : Ollama (MIT), sur CPU, avec un
# modèle ouvert CUIT dans l'image — rien à télécharger à l'exécution, donc aucune sortie réseau à
# ouvrir, et une installation hors ligne possible. La conversation vient du fournisseur du locataire.
#
#   - nomic-embed-text  nomic-embed-text v1.5, Apache-2.0 (Nomic AI), vecteurs de dimension 768 ; ~275 Mo.
#
# Licences : Ollama MIT ; le modèle Apache-2.0 (redistribuable avec sa notice : le projet Harbor
# `graal-runtime` est PUBLIC, voir runtime-images/README.md « Licences à connaître »). Les bibliothèques
# CUDA/MLX/Vulkan de l'image amont sont RETIRÉES : seule la voie CPU reste (licences NVIDIA hors de
# l'image, et 4 Go de moins). Une installation avec GPU sert vLLM (Apache-2.0) comme fournisseur.
#
# Conventions (runtime-images/README.md) : uid 10001 numérique, PID 1 = tini, curl vérifié au build,
# rootfs en lecture seule possible (modèles en lecture seule sous /models, HOME=/tmp), FROM épinglés
# tag@digest. Écoute sur 0.0.0.0:11434 (le Service du chart, joint par graal-api seulement).
# Smoke : smoke.sh.

# ── 1. les modèles, tirés au build par l'Ollama amont ────────────────────────────────────────────────
FROM ollama/ollama:0.32.5@sha256:4dea9fb511947e24a84237bb636b0203abcb2ff0d3fbc7b4ff865deb91362131 AS ollama
ARG EMBEDDING_MODEL=nomic-embed-text
ENV OLLAMA_MODELS=/models
RUN set -eu; \
    (ollama serve >/tmp/serve.log 2>&1 &); \
    for i in $(seq 1 60); do ollama list >/dev/null 2>&1 && break; sleep 1; done; \
    ollama pull "$EMBEDDING_MODEL"; \
    ollama list; \
    rm -rf /usr/lib/ollama/cuda_* /usr/lib/ollama/mlx_* /usr/lib/ollama/vulkan /usr/lib/ollama/include; \
    chmod -R a+rX /models

# ── 2. l'image servie : Ubuntu 24.04 (le socle de l'amont), sans root ────────────────────────────────
FROM ubuntu:24.04@sha256:33ceb71981b602c1a7443a53469e4dba065f7503eab3078a2d7a57a2ab987517
ARG TINI_VERSION=0.19.0-1
ARG CURL_VERSION=8.5.0-2ubuntu10.16
RUN set -eu; \
    apt-get update; \
    apt-get install -y --no-install-recommends "tini=${TINI_VERSION}" "curl=${CURL_VERSION}" ca-certificates; \
    rm -rf /var/lib/apt/lists/*; \
    curl --version >/dev/null; \
    test -x /usr/bin/tini
COPY --from=ollama /usr/bin/ollama /usr/bin/ollama
COPY --from=ollama /usr/lib/ollama /usr/lib/ollama
COPY --from=ollama --chown=0:0 /models /models

USER 10001:10001
ENV OLLAMA_MODELS=/models \
    OLLAMA_HOST=0.0.0.0:11434 \
    OLLAMA_NOPRUNE=1 \
    OLLAMA_KEEP_ALIVE=24h \
    OLLAMA_NUM_PARALLEL=2 \
    HOME=/tmp
EXPOSE 11434
ENTRYPOINT ["/usr/bin/tini", "-g", "--", "/usr/bin/ollama"]
CMD ["serve"]
