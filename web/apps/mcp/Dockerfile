# SPDX-License-Identifier: Apache-2.0
# Image of the graal MCP server: ONE JavaScript file run by Node, with no shell, no package
# manager, no node_modules, under a non-root user with a fixed UID.
#
# Expected build context: web/apps/mcp, with dist/ already produced by the standalone form of the build
# (everything is inlined, third-party package licenses included):
#
#   pnpm -C web/apps/mcp build:standalone
#   docker build -t graal-mcp:dev web/apps/mcp
#   docker run --rm --read-only --cap-drop ALL --security-opt no-new-privileges -p 17332:7332 \
#     -e GRAAL_MCP_ALLOWED_HOSTS=localhost,127.0.0.1 \
#     -e GRAAL_MCP_TENANTS='[{"tenant":"energie-demo","realm":"energie-demo","clientId":"agent-mcp"}]' \
#     graal-mcp:dev
#
# Pinned BY DIGEST like the other Dockerfiles of the repository: two builds of the same commit give
# the same image. Distroless "nonroot": no /bin/sh, no apt, no npm; Node 24 and its libraries.
# To upgrade: `crane digest gcr.io/distroless/nodejs24-debian13:nonroot`.
# Debian 13 since 2026-10-15: nodejs24-debian12 was no longer rebuilt (same digest, libssl3
# 3.0.18, CVE-2026-31789 CRITICAL and five HIGH fixed in 3.0.19/3.0.20); debian13: 0 CRITICAL/HIGH.
FROM gcr.io/distroless/nodejs24-debian13:nonroot@sha256:59c479c9b8c123e66047315c968aa2d35e31ae5149c856e4110a79c8b3563f0b

# NUMERIC and fixed UID:GID (65532 = distroless "nonroot"): Kubernetes' `runAsNonRoot` can
# only check a numeric user. No capability and no writable file is required:
# the image holds under PSA "restricted" (runAsNonRoot, allowPrivilegeEscalation: false,
# capabilities.drop: [ALL], seccompProfile RuntimeDefault) and on a read-only rootfs.
#
# The code and its directory belong to root, the file is only readable: even on a writable
# rootfs, the process can neither rewrite nor replace what it executes. Three traps
# measured on 2026-09-27: the base image is ALREADY in `USER 65532`, so a WORKDIR inherits that
# user and /app belongs to it (it could rename the file); a `COPY --chmod=0444` that
# creates /app itself also gives it 0444, and Node can no longer enter it (MODULE_NOT_FOUND). Hence
# `USER 0:0` for the time it takes to create /app and copy into it, then back to 65532.
USER 0:0
WORKDIR /app
COPY --chown=0:0 --chmod=0444 dist/graal-mcp.standalone.mjs /app/graal-mcp.mjs
COPY --chown=0:0 --chmod=0444 dist/graal-mcp.standalone.licenses.txt /app/THIRD-PARTY-LICENSES.txt
USER 65532:65532

# In a container, we listen on all interfaces — so NEVER with the server's credentials: the
# caller's token is required (GRAAL_MCP_REQUIRE_BEARER=1). The names allowed in the
# Host header (GRAAL_MCP_ALLOWED_HOSTS, e.g. mcp.<domain>) are specific to each installation and
# have no default here: without them, the server REFUSES to start (guard against DNS rebinding).
ENV NODE_ENV=production \
    GRAAL_MCP_HOST=0.0.0.0 \
    GRAAL_MCP_PORT=7332 \
    GRAAL_MCP_REQUIRE_BEARER=1

EXPOSE 7332

# No shell for a `wget`: the probe is written in Node. `/healthz` says nothing about the
# configuration and escapes the Host guard (Kubernetes probes target the pod IP).
HEALTHCHECK --interval=30s --timeout=3s CMD ["/nodejs/bin/node", "-e", "fetch('http://127.0.0.1:' + (process.env.GRAAL_MCP_PORT || 7332) + '/healthz').then((r) => process.exit(r.ok ? 0 : 1), () => process.exit(1))"]

ENTRYPOINT ["/nodejs/bin/node", "/app/graal-mcp.mjs"]
CMD ["--http"]
