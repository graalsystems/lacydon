# SPDX-License-Identifier: Apache-2.0
# code-server: VS Code workspace in the browser (replaces docker.io/graalsystems/code-server;
# §4.2 of docs/design/run-orchestrator.md). Uid renumbered 10001 (instead of upstream coder/1000).
#
# Startup: ENTRYPOINT = /usr/bin/tini -g -- /usr/bin/code-server (PID 1 = tini, §6.4);
# default CMD = the command of §4.2 (`--auth none --bind-addr 127.0.0.1:8080
# /home/coder/projects`): only `guard` (8443) reaches the server. The legacy scheduler passes as args
# `/home/coder/projects/ --auth none`, which replace CMD: code-server then listens on its
# default address, 127.0.0.1:8080, where the legacy oauth2-proxy already relays
# (`--upstream=http://127.0.0.1:8080`, workspace.deployment.yaml.ftl).
#
# The upstream entrypoint is NO LONGER used: /usr/bin/entrypoint.sh runs fixuid (setuid root, to
# fix ownership at startup), knows how to give itself sudo (DOCKER_USER) and executes dumb-init.
# All of that requires root at run time, contrary to PSA restricted. Here ownership is fixed
# at build time; the `coder ALL=(ALL) NOPASSWD:ALL` rule is removed and fixuid is deleted.
# Lost: the ENTRYPOINTD startup scripts (/entrypoint.d), which graal does not use.
#
# NOTE: the legacy code does `sudo chown -R coder:coder /home/coder/` in an initContainer at
# startup: useless here (ownership set at build); only the volume mounted on
# /home/coder/projects/ remains the pod's responsibility (fsGroup or emptyDir), see README.md.
# Smoke: smoke.sh.
FROM codercom/code-server:4.141.0@sha256:72ab24b5680ee597dd647b30d82625752f40109b5f61bef90ffbf1ea1f02dbb8

USER root

# tini: pinned Debian 13 package (trixie base). curl is already in the base, frozen by its digest
# (8.14.1-2+deb13u5): the build CHECKS this version (dpkg-query) and runs curl.
# OpenShift (arbitrary UID, GID 0): writable paths as 10001:0, g=u (register F9.5, 2026-10-10).
# libbrotli1 1.1.0-2+deb13u1 (Debian security): CVE-2026-111497, CRITICAL (decoder overflow);
# pinned on 2026-11-07, the .trivyignore.yaml exception expires on 2026-11-21.
RUN apt-get update \
    && apt-get install -y --no-install-recommends tini=0.19.0-3+b8 libbrotli1=1.1.0-2+deb13u1 \
    && rm -rf /var/lib/apt/lists/* \
    && test "$(dpkg-query -W -f='${Version}' curl)" = "8.14.1-2+deb13u5" \
    && curl --version >/dev/null \
    && groupmod -g 10001 coder \
    && usermod -u 10001 -g 10001 coder \
    && chown -R 10001:0 /home/coder \
    && chmod -R g=u /home/coder \
    && mkdir -p /home/coder/projects \
    && chown -R 10001:0 /home/coder/projects \
    && chmod -R g=u /home/coder/projects \
    && rm /etc/sudoers.d/nopasswd \
    && rm /usr/local/bin/fixuid

# CRITICAL CVEs of the blocking scan (2026-10-15, PipelineRun runtime-code-server-xz8nb):
#   - proxy-addr 2.0.7: fixed by the 4.141.0 base (the latest published that day);
#   - fixuid (Go 1.20.7, CVE-2024-24790, CVE-2025-68121): DELETED above; the upstream entrypoint
#     that called it is no longer used (ownership is set at build);
#   - VS Code's shell-quote 1.10.0 (CVE-2026-102422): replaced with 1.11.0 (same CommonJS API),
#     npm archive checked by its sha256 (registry sha512 integrity checked on 2026-10-15);
#   - openssh-client (CVE-2026-60002): "affected" with no Debian 13 fix; dated exception
#     in .trivyignore.yaml (git over SSH from the workspace).
RUN set -eu; \
    d=/usr/lib/code-server/lib/vscode/node_modules/shell-quote; \
    grep -q '"version": "1.10.0"' "$d/package.json"; \
    curl -fsSL -o /tmp/sq.tgz https://registry.npmjs.org/shell-quote/-/shell-quote-1.11.0.tgz; \
    echo "028be526afacb2bf5c6c008a95d5435b5d205135f68bb48afd0bb947610393f1  /tmp/sq.tgz" | sha256sum -c -; \
    rm -rf "$d"; mkdir "$d"; \
    tar -xzf /tmp/sq.tgz -C "$d" --strip-components=1 --no-same-owner \
        package/LICENSE package/index.js package/parse.js package/quote.js package/package.json; \
    rm /tmp/sq.tgz; \
    grep -q '"version": "1.11.0"' "$d/package.json"

USER 10001:10001
ENV HOME=/home/coder
WORKDIR /home/coder/projects

ENTRYPOINT ["/usr/bin/tini", "-g", "--", "/usr/bin/code-server"]
CMD ["--auth", "none", "--bind-addr", "127.0.0.1:8080", "/home/coder/projects"]
