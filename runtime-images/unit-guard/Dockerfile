# SPDX-License-Identifier: Apache-2.0
# unit-guard — `guard` sidecar of every exposed unit (run-orchestrator.md §4.1,
# §4.2, §4.3, §3.27): Envoy, `jwt_authn` filter. Listens on 0.0.0.0:8443, verifies the
# short-lived JWT signed by the application gateway (X-Graal-Assertion header,
# ES256, iss/aud/exp, graal-api’s public JWKS), strips the assertion, recreates
# the identity header from `sub` and forwards to 127.0.0.1:<application port>.
# Without a valid token: 401.
#
# NO configuration in the image: it is rendered by graal-api into the unit’s ConfigMap
# and mounted at /etc/envoy/envoy.yaml (reference template, exercised by the
# smoke: envoy.example.yaml). No secret either: an audience and the address
# of a public JWKS.
#
# Build: the `envoy` binary is copied from the official image, pinned by
# digest (hence verified), onto a Debian 13 slim — and the image is not taken as is: the official
# image starts as root and drops to uid 101 through `su-exec` in its
# docker-entrypoint.sh, something PSA restricted forbids. Here USER 10001 from the start,
# tini as PID 1, curl present (§3.27).
FROM envoyproxy/envoy:v1.39.1@sha256:57e14a549d7bd43c8d3f6d03e8cfa653e037d4b38e133acd9b54f38c524401b4 AS envoy

FROM debian:trixie-slim@sha256:a99cfc517144bc59b1978475ec53b46ecabec7e43635402ee5b77cc54cd1b20a

# Pinned Debian 13 packages (read on 2026-09-28 on this digest).
# OpenShift (arbitrary UID, GID 0): writable paths as 10001:0, g=u (register F9.5, 2026-10-10).
# libbrotli1 1.1.0-2+deb13u1 (Debian security): CVE-2026-111497, CRITICAL (decoder overflow);
# pinned on 2026-11-07, the .trivyignore.yaml exception expires on 2026-11-21.
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-3+b8 \
        curl=8.14.1-2+deb13u7 \
        libbrotli1=1.1.0-2+deb13u1 \
        ca-certificates=20250419+deb13u1 \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd -g 10001 guard \
    && useradd -u 10001 -g guard -d /home/guard -m -s /usr/sbin/nologin guard \
    && mkdir -p /etc/envoy \
    && chown -R 10001:0 /home/guard \
    && chmod -R g=u /home/guard

COPY --from=envoy /usr/local/bin/envoy /usr/local/bin/envoy

ENV HOME=/home/guard
WORKDIR /home/guard
USER 10001:10001
EXPOSE 8443

# --disable-hot-restart: no shared memory in /dev/shm (useless under
# Kubernetes, which replaces the pod). --concurrency 2: without it, Envoy starts one
# worker per HOST core (it does not read the cgroup CPU limit) — too many for a
# sidecar. The pod can override `args`.
ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["envoy", "-c", "/etc/envoy/envoy.yaml", "--disable-hot-restart", "--concurrency", "2"]
