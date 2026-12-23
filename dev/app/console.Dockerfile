# graal console for the "all-in-one" compose stack (`app` profile of dev/compose.yaml).
#
#   docker compose -f dev/compose.yaml --profile app build console
#
# Context: web/. Only Docker is required on the workstation: neither Node nor pnpm.
#
# ── Why a second Dockerfile ────────────────────────────────────────────────────────────────────
# `web/apps/console/docker/Dockerfile` is the PRODUCTION image and it expects a `dist/` already
# built by CI (`pnpm -C web build`). This file adds the build step, and does
# nothing else: the runtime stage reuses the base, the nginx configuration, the entrypoint and the
# variables of the production image by COPYING them from `apps/console/docker/`: a change
# to nginx.conf, to the templates or to 05-graal-prepare.sh therefore arrives here without any edit. Only the
# base digest and the ENV block are copied by hand: keep them identical to the production image.
#
# Bases pinned by digest (read on 2026-11-03):
#   node:24-slim                       →  Node 24.22.2 (`engines.node` of web/package.json: ≥ 24.21.0)
#   nginxinc/nginx-unprivileged:1.29   →  the digest of web/apps/console/docker/Dockerfile

FROM node:24-slim@sha256:c86ecead9e55a5210ac1727de38a4ca840bf03dcaf34dc9749addbf383b1920c AS build
# pnpm comes from the `packageManager` field of web/package.json (corepack), as in CI.
ENV CI=true COREPACK_ENABLE_DOWNLOAD_PROMPT=0
RUN corepack enable
WORKDIR /web
COPY . .
# Corporate network that intercepts TLS: its authority arrives as a build SECRET (`build_ca`,
# GRAAL_BUILD_CA_FILE in dev/.env), optional, and only serves the downloads of this RUN
# (pnpm itself, then the npm registry). Absent, NODE_EXTRA_CA_CERTS is not set.
RUN --mount=type=cache,target=/root/.local/share/pnpm/store \
    --mount=type=secret,id=build_ca,required=false \
    if [ -s /run/secrets/build_ca ]; then export NODE_EXTRA_CA_CERTS=/run/secrets/build_ca; fi \
 && pnpm install --frozen-lockfile \
 && pnpm -C apps/console build

FROM nginxinc/nginx-unprivileged:1.29-alpine@sha256:0c79d56aee561a1d81c63f00eee5fb5fe29279560cdc55e91425133104c7fbe6

USER 101

COPY --from=build --chown=101:0 /web/apps/console/docker/nginx.conf /etc/nginx/nginx.conf
COPY --from=build --chown=101:0 /web/apps/console/docker/templates/ /etc/nginx/templates/
COPY --from=build --chown=101:0 --chmod=0755 /web/apps/console/docker/entrypoint.d/ /docker-entrypoint.d/
COPY --from=build /web/apps/console/dist/ /usr/share/nginx/html/

ENV NGINX_ENVSUBST_OUTPUT_DIR=/tmp/nginx \
    NGINX_ENVSUBST_FILTER=GRAAL_ \
    GRAAL_API_URL=/api/v1 \
    GRAAL_OIDC_BASE_URL= \
    GRAAL_OIDC_CLIENT_ID=graal-ui \
    GRAAL_MCP_URL= \
    GRAAL_HOSTING_LABEL= \
    GRAAL_HOSTING_COUNTRY=FR \
    GRAAL_DEFAULT_TENANT= \
    GRAAL_BILLING_MODE=self-hosted \
    GRAAL_CSP_CONNECT_SRC= \
    GRAAL_CSP_SCRIPT_SRC= \
    GRAAL_CSP_FRAME_SRC= \
    GRAAL_MOCKS= \
    GRAAL_AUTH= \
    GRAAL_NGINX_WORKER_PROCESSES= \
    NGINX_ENTRYPOINT_WORKER_PROCESSES_AUTOTUNE=

EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=3s CMD ["/bin/sh", "-c", "wget -qO- http://127.0.0.1:8080/healthz || exit 1"]
