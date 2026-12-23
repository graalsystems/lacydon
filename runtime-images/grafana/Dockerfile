# SPDX-License-Identifier: Apache-2.0
# grafana: Grafana workspace (docs/design/run-orchestrator.md §4.2; catalog §3.27).
# Base: official Grafana OSS 13.2.2 image (Alpine 3.24), with its code NOT modified.
#
# LICENSE: Grafana OSS is under AGPL-3.0. The image is distributed separately, without
# modification of the software (only uid, tini, data paths): to be flagged in
# runtime-images/README.md, non-blocking.
#
# Contract (§4.2): `grafana server` on 127.0.0.1:3000 (GF_SERVER_HTTP_ADDR), behind the
# `guard` sidecar (8443). Grafana's NATIVE JWT authentication, set at deployment
# (not in the image): GF_AUTH_JWT_ENABLED=true, GF_AUTH_JWT_HEADER_NAME=X-Graal-Assertion,
# GF_AUTH_JWT_JWK_SET_URL=<graal-api JWKS>, GF_AUTH_JWT_EXPECT_CLAIMS={"iss":…,"aud":…},
# GF_AUTH_JWT_USERNAME_CLAIM=sub: Grafana verifies the signature itself.
#
# Differences from the base: tini (PID 1); uid/gid 10001 (instead of 472:0); data and logs
# in /tmp/grafana (ephemeral metadata): compatible with readOnlyRootFilesystem;
# telemetry and update checks disabled. curl is in the base (8.22.0-r0,
# frozen by the digest): the build CHECKS this version (apk database) and runs curl.
FROM grafana/grafana:13.2.2@sha256:ac461fb352abc50da10a51c7d02462e9c05488f11f53f14b3ad79a8145f638a0

LABEL org.opencontainers.image.title="graal-runtime/grafana" \
      org.opencontainers.image.licenses="AGPL-3.0-only"

USER root

# OpenShift (arbitrary UID, GID 0): writable paths as 10001:0, g=u (register F9.5, 2026-10-10).
# CVE-2026-111497 (CRITICAL, brotli decoder): the base ships brotli-libs 1.2.0; Alpine publishes 1.2.1-r0
# (checked on 2026-11-08). Same fix as web/apps/console/docker/Dockerfile; remove it when the base
# ships >= 1.2.1-r0. The .trivyignore.yaml exception expires on 2026-11-21.
RUN apk add --no-cache tini=0.19.0-r3 \
    && ln -s /sbin/tini /usr/bin/tini \
    && test "$(awk '/^P:/ { p = substr($0, 3) } /^V:/ && p == "curl" { print substr($0, 3) }' /lib/apk/db/installed)" = "8.22.0-r0" \
    && curl --version >/dev/null \
    && addgroup -g 10001 graal \
    && adduser -D -u 10001 -G graal -h /home/graal -s /bin/bash graal \
    && chown -R 10001:0 /home/graal \
    && chmod -R g=u /home/graal \
    && apk upgrade --no-cache brotli-libs \
    && [ "$(apk version -t "$(apk info -e -v brotli-libs | sed 's/^brotli-libs-//')" 1.2.1-r0)" != "<" ]

COPY --chmod=0755 graal-grafana-start.sh /usr/local/bin/graal-grafana-start

ENV HOME=/home/graal \
    GF_PATHS_DATA=/tmp/grafana/data \
    GF_PATHS_LOGS=/tmp/grafana/logs \
    GF_SERVER_HTTP_ADDR=127.0.0.1 \
    GF_SERVER_HTTP_PORT=3000 \
    GF_ANALYTICS_REPORTING_ENABLED=false \
    GF_ANALYTICS_CHECK_FOR_UPDATES=false \
    GF_ANALYTICS_CHECK_FOR_PLUGIN_UPDATES=false \
    GF_NEWS_NEWS_FEED_ENABLED=false
USER 10001:10001

EXPOSE 3000
ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["/usr/local/bin/graal-grafana-start"]
