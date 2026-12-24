# SPDX-License-Identifier: Apache-2.0
# Console image: static files served by non-root nginx, configuration injected at STARTUP.
# Expected build context: web/apps/console (dist/ already built by `pnpm -C web build`).
#
#   docker build -f docker/Dockerfile -t graal-console:dev .
#   docker run --rm --read-only --tmpfs /tmp --user 101:0 -p 18080:8080 \
#     -e GRAAL_API_URL=/api/v1 graal-console:dev
#
# This command WORKS as is: `NGINX_ENVSUBST_OUTPUT_DIR` and `NGINX_ENVSUBST_FILTER`
# are already in the image, and 05-graal-prepare.sh creates the output directory. Before that
# fix it served nothing — the upstream entrypoint logged "ERROR: … is not writable"
# then exited successfully, and nginx started without a single `server` block.
# Pinned BY DIGEST, like the eight other Dockerfiles of the repository. It was the ONLY one on a floating
# tag: two builds of the same commit could give two different images, and
# `docker build` alone would never have said so. Noticed on 2026-09-26 while checking the Tekton chain.
# To upgrade: `crane digest docker.io/nginxinc/nginx-unprivileged:<tag>`.
FROM nginxinc/nginx-unprivileged:1.29-alpine@sha256:0c79d56aee561a1d81c63f00eee5fb5fe29279560cdc55e91425133104c7fbe6

# CVE-2026-111497 (CRITICAL, overflow of the brotli DECODER): the upstream base, even at the latest digest
# of the 1.29-alpine tag (read on 2026-11-07), carries brotli-libs 1.2.0-r0; Alpine 3.23 publishes the
# 1.2.1-r0 fix. The `.trivyignore.yaml` exception targets Debian 12, without a fix: here it
# was masking a fixable flaw (Harbor was counting it in prod). Remove this line when the
# upstream base ships >= 1.2.1-r0 (`apk info -v brotli-libs` in the base image).
USER 0
RUN apk upgrade --no-cache brotli-libs \
 && [ "$(apk version -t "$(apk info -e -v brotli-libs | sed 's/^brotli-libs-//')" 1.2.1-r0)" != "<" ]

USER 101

# --chown=101:0: without it the file arrives as root:root and any upstream script that wants to
# modify it fails (this is one of the two causes of the "worker_processes" defect). The lasting
# fix is still to write nothing in /etc: see docker/entrypoint.d/05-graal-prepare.sh.
COPY --chown=101:0 docker/nginx.conf /etc/nginx/nginx.conf
COPY --chown=101:0 docker/templates/ /etc/nginx/templates/
COPY --chown=101:0 --chmod=0755 docker/entrypoint.d/ /docker-entrypoint.d/
COPY dist/ /usr/share/nginx/html/

# The rootfs is read-only: only /tmp (tmpfs) and the templates are used.
ENV NGINX_ENVSUBST_OUTPUT_DIR=/tmp/nginx \
    NGINX_ENVSUBST_FILTER=GRAAL_ \
    GRAAL_API_URL=/api/v1 \
    GRAAL_OIDC_BASE_URL= \
    GRAAL_OIDC_CLIENT_ID=graal-ui \
    GRAAL_MCP_URL= \
    GRAAL_HOSTING_LABEL= \
    GRAAL_HOSTING_COUNTRY=FR \
    GRAAL_DEFAULT_TENANT= \
    GRAAL_THEME_URL= \
    GRAAL_BILLING_MODE=self-hosted \
    GRAAL_CSP_CONNECT_SRC= \
    GRAAL_CSP_SCRIPT_SRC= \
    GRAAL_CSP_FRAME_SRC= \
    GRAAL_MOCKS= \
    GRAAL_AUTH=

# Empty `GRAAL_NGINX_WORKER_PROCESSES` = derived from the cgroup CPU quota by 05-graal-prepare.sh;
# an explicit value wins. The upstream autotune is left OFF: its `sed -i` on
# /etc/nginx/nginx.conf cannot succeed on a read-only rootfs, it fails
# silently, and leaving it on would suggest that someone is taking care of the matter.
ENV GRAAL_NGINX_WORKER_PROCESSES= \
    NGINX_ENTRYPOINT_WORKER_PROCESSES_AUTOTUNE=

EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=3s CMD ["/bin/sh", "-c", "wget -qO- http://127.0.0.1:8080/healthz || exit 1"]
