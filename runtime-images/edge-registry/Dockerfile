# SPDX-License-Identifier: Apache-2.0
# edge-registry — le relais d'images des sites edge (ADR 0099, deploy/graal/templates/edge-registry.yaml) :
# nginx sous uid 101, lancé par le chart avec SA configuration (`nginx -c /etc/graal-registry/nginx.conf`,
# ConfigMap), rootfs en lecture seule, /tmp en emptyDir. L'image ne porte AUCUNE configuration propre.
#
# Pourquoi une image dérivée et plus la copie octet pour octet de nginxinc/nginx-unprivileged :
# CVE-2026-111497 (CRITICAL, décodeur brotli). Le socle amont, à son dernier digest de 1.29-alpine comme à
# 1.30.6-alpine et 1.31.7-alpine (relevé le 2026-11-08), porte brotli-libs 1.2.0 ; Alpine publie 1.2.1-r0.
# Même socle et même correctif que la console (web/apps/console/docker/Dockerfile). Retirer le RUN quand le
# socle embarque >= 1.2.1-r0 (`apk info -v brotli-libs` dans l'image de base).
FROM nginxinc/nginx-unprivileged:1.29-alpine@sha256:0c79d56aee561a1d81c63f00eee5fb5fe29279560cdc55e91425133104c7fbe6

LABEL org.opencontainers.image.title="graal-runtime/edge-registry" \
      org.opencontainers.image.version="1.29.8-alpine" \
      org.opencontainers.image.licenses="BSD-2-Clause" \
      org.opencontainers.image.source="https://github.com/graalsystems/lacydon"

USER 0
RUN apk upgrade --no-cache brotli-libs \
 && [ "$(apk version -t "$(apk info -e -v brotli-libs | sed 's/^brotli-libs-//')" 1.2.1-r0)" != "<" ]
USER 101
