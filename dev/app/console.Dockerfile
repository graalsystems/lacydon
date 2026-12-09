# Console graal pour la pile compose « tout-en-un » (profil `app` de dev/compose.yaml).
#
#   docker compose -f dev/compose.yaml --profile app build console
#
# Contexte : web/. Seul Docker est requis sur le poste — ni Node, ni pnpm.
#
# ── Pourquoi un second Dockerfile ──────────────────────────────────────────────────────────────
# `web/apps/console/docker/Dockerfile` est l'image de PRODUCTION et elle attend un `dist/` déjà
# construit par la CI (`pnpm -C web build`). Ce fichier ajoute l'étape qui construit, et ne fait
# rien d'autre : l'étage d'exécution reprend la base, la configuration nginx, l'entrypoint et les
# variables de l'image de production en les COPIANT depuis `apps/console/docker/` — un changement
# de nginx.conf, des gabarits ou de 05-graal-prepare.sh arrive donc ici sans retouche. Seuls le
# digest de la base et le bloc ENV sont recopiés : à garder identiques à l'image de production.
#
# Bases épinglées par digest (relevés le 2026-11-03) :
#   node:24-slim                       →  Node 24.22.2 (`engines.node` de web/package.json : ≥ 24.21.0)
#   nginxinc/nginx-unprivileged:1.29   →  le digest de web/apps/console/docker/Dockerfile

FROM node:24-slim@sha256:c86ecead9e55a5210ac1727de38a4ca840bf03dcaf34dc9749addbf383b1920c AS build
# pnpm vient du champ `packageManager` de web/package.json (corepack), comme dans la CI.
ENV CI=true COREPACK_ENABLE_DOWNLOAD_PROMPT=0
RUN corepack enable
WORKDIR /web
COPY . .
# Réseau d'entreprise qui intercepte TLS : son autorité arrive en SECRET de build (`build_ca`,
# GRAAL_BUILD_CA_FILE dans dev/.env), facultatif, et ne sert qu'aux téléchargements de ce RUN
# (pnpm lui-même, puis le registre npm). Absente, NODE_EXTRA_CA_CERTS n'est pas posée.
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
