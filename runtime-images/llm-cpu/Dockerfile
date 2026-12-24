# SPDX-License-Identifier: Apache-2.0
# llm-cpu — the EMBEDDINGS server of the LLM gateway (ADR 0115): Ollama (MIT), on CPU, with an
# open model BAKED into the image — nothing to download at run time, hence no network egress to
# open, and an air-gapped installation is possible. Chat comes from the tenant’s provider.
#
#   - nomic-embed-text  nomic-embed-text v1.5, Apache-2.0 (Nomic AI), 768-dimension vectors; ~275 MB.
#
# Licenses: Ollama MIT; the model Apache-2.0 (redistributable with its notice: the Harbor project
# `graal-runtime` is PUBLIC, see runtime-images/README.md "Licenses to know about"). The CUDA/MLX/Vulkan
# libraries of the upstream image are REMOVED: only the CPU path remains (NVIDIA licenses kept out of
# the image, and 4 GB less). An installation with a GPU serves vLLM (Apache-2.0) as the provider.
#
# Conventions (runtime-images/README.md): numeric uid 10001, PID 1 = tini, curl verified at build,
# read-only rootfs possible (read-only models under /models, HOME=/tmp), FROM lines pinned
# tag@digest. Listens on 0.0.0.0:11434 (the chart’s Service, reached by graal-api only).
# Smoke: smoke.sh.

# ── 1. the models, pulled at build time by the upstream Ollama ───────────────────────────────────────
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

# ── 2. the served image: Ubuntu 24.04 (the upstream base), without root ──────────────────────────────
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
