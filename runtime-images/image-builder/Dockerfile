# SPDX-License-Identifier: Apache-2.0
# image-builder: the tool for BUILDING a runtime image by the tenant (ADR 0097, 2026-10-27).
#
# The push container of the build Job (graal-api's `runtime-build.yaml.ftl`): it archives the layer
# of dependencies installed by the init container (in the base image itself), appends it to the base with
# `crane append` and pushes to the tenant's repository. No daemon, no root, no privilege, no user namespace:
# go-containerregistry writes the registry over HTTP, it mounts nothing. That is what makes it admissible
# under PSA `restricted`, where kaniko (root) and rootless BuildKit (seccomp/AppArmor `unconfined`) are not.
#
# = the platform toolbox (bash, jq, BusyBox tar, tini, curl, uid 10001) + the `crane` binary, copied
# from its official image pinned by digest (no manual download, no network RUN: the image
# builds offline). RUNTIME_REGISTRY: the registry where the operator publishes the runtime images (the one
# the chart derives from global.imageRegistry, followed by graal-runtime); its CI passes it as --build-arg.
ARG RUNTIME_REGISTRY=registry.example.com/graal-runtime
ARG CRANE_IMAGE=gcr.io/go-containerregistry/crane:v0.22.1@sha256:1f968817b95790bed063f71175aa6b8ff879fa17064020415f3e18bb6e6a36e1
ARG BASE_IMAGE=${RUNTIME_REGISTRY}/toolbox:89ed1ab7d4eba34cbf7b100630f31bb0145d72c1@sha256:219f1079eec4c28742be570ed047317f5581ecea9175af8f36b69c424112c047

FROM ${CRANE_IMAGE} AS crane

FROM ${BASE_IMAGE}
# No apostrophe in the LABELs: kaniko reads it as an opening quote, even between double quotes
# ("unexpected end of statement while looking for matching single-quote", build of 2026-10-28).
LABEL org.opencontainers.image.title="graal image-builder" \
      org.opencontainers.image.description="Rootless building of runtime images (toolbox + crane)" \
      org.opencontainers.image.version="crane-0.22.1"
# Owned by root, mode of the official image (0755): uid 10001 runs it, does not replace it. No
# --chmod: it requires BuildKit, and both CI (kaniko) and the classic builder must get through.
COPY --from=crane /ko-app/crane /usr/local/bin/crane
# The binary is static (Go): it runs on musl. Checked at build, without network.
RUN crane version
ENV HOME=/home/graal
WORKDIR /home/graal
USER 10001:10001
ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["/bin/bash"]
