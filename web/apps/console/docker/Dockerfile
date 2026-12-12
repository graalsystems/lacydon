# SPDX-License-Identifier: Apache-2.0
# Image de la console : statique servi par nginx non-root, configuration injectée au DÉMARRAGE.
# Contexte de build attendu : web/apps/console (dist/ déjà construit par `pnpm -C web build`).
#
#   docker build -f docker/Dockerfile -t graal-console:dev .
#   docker run --rm --read-only --tmpfs /tmp --user 101:0 -p 18080:8080 \
#     -e GRAAL_API_URL=/api/v1 graal-console:dev
#
# Cette commande MARCHE telle quelle : `NGINX_ENVSUBST_OUTPUT_DIR` et `NGINX_ENVSUBST_FILTER`
# sont déjà dans l'image, et 05-graal-prepare.sh crée le répertoire de sortie. Avant ce
# correctif elle ne servait rien — l'entrypoint amont journalisait « ERROR: … is not writable »
# puis sortait en succès, et nginx démarrait sans un seul bloc `server`.
# Épinglé PAR DIGEST, comme les huit autres Dockerfile du dépôt. C'était le SEUL sur un tag
# flottant : deux constructions du même commit pouvaient donner deux images différentes, et
# `docker build` seul ne l'aurait jamais dit. Relevé le 2026-09-26 en vérifiant la chaîne Tekton.
# Pour monter de version : `crane digest docker.io/nginxinc/nginx-unprivileged:<tag>`.
FROM nginxinc/nginx-unprivileged:1.29-alpine@sha256:0c79d56aee561a1d81c63f00eee5fb5fe29279560cdc55e91425133104c7fbe6

# CVE-2026-111497 (CRITICAL, débordement du DÉCODEUR brotli) : la base amont, même au dernier digest
# du tag 1.29-alpine (relevé le 2026-11-07), porte brotli-libs 1.2.0-r0 ; Alpine 3.23 publie le
# correctif 1.2.1-r0. L'exception de `.trivyignore.yaml` vise Debian 12, sans correctif : elle
# masquait ici une faille corrigeable (Harbor la comptait en prod). Retirer cette ligne quand la
# base amont embarque >= 1.2.1-r0 (`apk info -v brotli-libs` dans l'image de base).
USER 0
RUN apk upgrade --no-cache brotli-libs \
 && [ "$(apk version -t "$(apk info -e -v brotli-libs | sed 's/^brotli-libs-//')" 1.2.1-r0)" != "<" ]

USER 101

# --chown=101:0 : sans lui le fichier arrive en root:root et tout script amont qui veut le
# modifier échoue (c'est l'une des deux causes du défaut « worker_processes »). Le correctif
# durable reste de ne rien écrire dans /etc : voir docker/entrypoint.d/05-graal-prepare.sh.
COPY --chown=101:0 docker/nginx.conf /etc/nginx/nginx.conf
COPY --chown=101:0 docker/templates/ /etc/nginx/templates/
COPY --chown=101:0 --chmod=0755 docker/entrypoint.d/ /docker-entrypoint.d/
COPY dist/ /usr/share/nginx/html/

# Le rootfs est en lecture seule : seuls /tmp (tmpfs) et les templates sont utilisés.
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

# `GRAAL_NGINX_WORKER_PROCESSES` vide = déduit du quota CPU du cgroup par 05-graal-prepare.sh ;
# une valeur explicite gagne. L'autotune amont est laissé COUPÉ : son `sed -i` sur
# /etc/nginx/nginx.conf ne peut pas aboutir sur un rootfs en lecture seule, il échoue en
# silence, et le laisser actif ferait croire que quelqu'un s'occupe du sujet.
ENV GRAAL_NGINX_WORKER_PROCESSES= \
    NGINX_ENTRYPOINT_WORKER_PROCESSES_AUTOTUNE=

EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=3s CMD ["/bin/sh", "-c", "wget -qO- http://127.0.0.1:8080/healthz || exit 1"]
