# SPDX-License-Identifier: Apache-2.0
# toolbox — utilities (bash, curl, jq, unzip, aws-cli) for the init containers of the
# run graph (`unseal`, `fetch`, `graal-tools`) and runtime of the `bash` type
# (run-orchestrator.md §3.2, §3.27, §6.4). Replaces dwdraju/alpine-curl-jq and
# amazon/aws-cli. Non-root by default (uid/gid 10001), PSA restricted friendly,
# compatible with readOnlyRootFilesystem (writes to HOME, /tmp, /workspace).
#
# `kubectl` REMOVED (§3.2, §3.27): no run container talks to the Kubernetes API
# any more (automountServiceAccountToken: false, apiserver egress closed).
#
# `krb5` (MIT, `kinit`): the `kinit` init container of a run that references a kerberized HDFS connection (ADR 0105, H1)
# opens the ticket from the keytab of the run Secret; the main container only reads the cache.
#
# `tini-static` and `busybox-static`: STATIC binaries that the `graal-tools` init
# copies (mode 0555) into /opt/graal/bin of the pods whose image is not a
# graal-runtime image (§3.5) — /sbin/tini-static and /bin/busybox.static, paths read
# on Alpine 3.21.8. /usr/bin/tini (PID 1 of this image, §3.27) points to the same
# static binary: a single tini in the image.
FROM alpine:3.21@sha256:ce64758a109eb420d874a118f87920e625e12d3634e03b4a5573fd9f6e5d3507

# Versions frozen at the apk snapshot of alpine:3.21 (3.21.8), re-verified on 2026-09-28;
# curl and ca-certificates bumped on 2026-10-29 (r2 and 20260909 removed from the Alpine repository: broken build).
# Native Alpine packages only: no binary downloaded by hand.
# OpenShift (arbitrary UID, GID 0): writable paths as 10001:0, g=u (register F9.5, 2026-10-10).
RUN apk add --no-cache \
        bash=5.2.37-r0 \
        curl=8.14.1-r3 \
        jq=1.8.2-r0 \
        unzip=6.0-r15 \
        ca-certificates=20261020-r0 \
        aws-cli=2.22.10-r0 \
        tini-static=0.19.0-r3 \
        busybox-static=1.37.0-r15 \
        krb5=1.21.3-r0 \
    && ln -s /sbin/tini-static /usr/bin/tini \
    && addgroup -g 10001 graal \
    && adduser -D -u 10001 -G graal -h /home/graal -s /bin/bash graal \
    && mkdir -p /workspace \
    && chown -R 10001:0 /home/graal /workspace \
    && chmod -R g=u /home/graal /workspace

ENV HOME=/home/graal
WORKDIR /home/graal
USER 10001:10001

# tini as PID 1: forwards SIGTERM to the child’s group (-g), reaps zombies,
# returns the child’s exit code (§6.4). The pod sets its own `command` anyway
# (tini included); this ENTRYPOINT covers `docker run` and bare `args`.
ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["/bin/bash"]
