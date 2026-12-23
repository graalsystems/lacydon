# SPDX-License-Identifier: Apache-2.0
# lowcode — image of the `lowcode` init (run-orchestrator.md §3.4, §3.27; review
# 2026-09-27 C11.3). The init does `GET $GRAAL_API/api/v1/runs/self/code` with the
# run token, then unpacks the archive into /workspace; the run continues with
# the image of the translated mode (python, spark, …). No compilation, no online
# pip install, no more `chmod --recursive` (which BusyBox rejects: that is what made
# the legacy init on the toolbox fail).
#
# Contents = those of the toolbox useful to this init (bash, curl, jq, unzip, tini),
# on the SAME Alpine 3.21 base, pinned to the same digest and with the same package
# versions. Two accepted deviations from "toolbox + unzip" (§3.27):
# - no `FROM toolbox`: the toolbox is in no registry, so there is no digest to
#   pin (runtime-images convention); to be reconsidered once Harbor serves it;
# - no aws-cli and no busybox-static: the init only talks to graal-api (no S3
#   access), and copying static tools is the role of the `graal-tools` init (toolbox,
#   §3.5). Measured on 2026-09-28: 17 MB here, 193 MB for the toolbox (aws-cli and its
#   Python make up most of the difference).
FROM alpine:3.21@sha256:ce64758a109eb420d874a118f87920e625e12d3634e03b4a5573fd9f6e5d3507

# Versions frozen at the apk snapshot of alpine:3.21 (3.21.8), read on 2026-09-28.
# OpenShift (arbitrary UID, GID 0): writable paths as 10001:0, g=u (register F9.5, 2026-10-10).
RUN apk add --no-cache \
        bash=5.2.37-r0 \
        curl=8.14.1-r3 \
        jq=1.8.2-r0 \
        unzip=6.0-r15 \
        ca-certificates=20261020-r0 \
        tini-static=0.19.0-r3 \
    && ln -s /sbin/tini-static /usr/bin/tini \
    && addgroup -g 10001 graal \
    && adduser -D -u 10001 -G graal -h /home/graal -s /bin/bash graal \
    && mkdir -p /workspace \
    && chown -R 10001:0 /home/graal /workspace \
    && chmod -R g=u /home/graal /workspace

ENV HOME=/home/graal
WORKDIR /workspace
# The human-readable version of the image. CI publishes SHA tags only
# (registry.example.com/graal-runtime/<name>:<commit SHA>): this is where to read it.
LABEL org.opencontainers.image.version="3.21" \
      org.opencontainers.image.title="graal lowcode init" \
      org.opencontainers.image.source="https://github.com/graalsystems/lacydon"

USER 10001:10001

ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["/bin/sh"]
