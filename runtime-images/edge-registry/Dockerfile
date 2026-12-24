# SPDX-License-Identifier: Apache-2.0
# edge-registry: the image relay of the edge sites (ADR 0099, deploy/graal/templates/edge-registry.yaml):
# nginx under uid 101, launched by the chart with ITS configuration (`nginx -c /etc/graal-registry/nginx.conf`,
# ConfigMap), read-only rootfs, /tmp as emptyDir. The image carries NO configuration of its own.
#
# Why a derived image and no longer the byte-for-byte copy of nginxinc/nginx-unprivileged:
# CVE-2026-111497 (CRITICAL, brotli decoder). The upstream base, at its latest 1.29-alpine digest as well as at
# 1.30.6-alpine and 1.31.7-alpine (checked on 2026-11-08), ships brotli-libs 1.2.0; Alpine publishes 1.2.1-r0.
# Same base and same fix as the console (web/apps/console/docker/Dockerfile). Remove the RUN when the
# base ships >= 1.2.1-r0 (`apk info -v brotli-libs` in the base image).
FROM nginxinc/nginx-unprivileged:1.29-alpine@sha256:0c79d56aee561a1d81c63f00eee5fb5fe29279560cdc55e91425133104c7fbe6

LABEL org.opencontainers.image.title="graal-runtime/edge-registry" \
      org.opencontainers.image.version="1.29.8-alpine" \
      org.opencontainers.image.licenses="BSD-2-Clause" \
      org.opencontainers.image.source="https://github.com/graalsystems/lacydon"

USER 0
RUN apk upgrade --no-cache brotli-libs \
 && [ "$(apk version -t "$(apk info -e -v brotli-libs | sed 's/^brotli-libs-//')" 1.2.1-r0)" != "<" ]
USER 101
