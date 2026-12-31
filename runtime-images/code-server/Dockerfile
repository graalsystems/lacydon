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
# 2026-12-31: 4.141.0 -> 4.151.0 (cross-spawn 7.1.2, CVE-2026-137199, CRITICAL; the base ships the fixed libbrotli1 and shell-quote).
FROM codercom/code-server:4.151.0@sha256:b38b1610d4571f3d63ef45ee6382ec5737fc333224f3e2e5a10e53bcead028ea

USER root

# tini: pinned Debian 13 package (trixie base). curl is already in the base, frozen by its digest
# (8.14.1-2+deb13u7): the build CHECKS this version (dpkg-query) and runs curl.
# OpenShift (arbitrary UID, GID 0): writable paths as 10001:0, g=u (register F9.5, 2026-10-10).
RUN apt-get update \
    && apt-get install -y --no-install-recommends tini=0.19.0-3+b8 \
    && rm -rf /var/lib/apt/lists/* \
    && test "$(dpkg-query -W -f='${Version}' curl)" = "8.14.1-2+deb13u7" \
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
#   - VS Code's shell-quote 1.10.0 (CVE-2026-102422): fixed by the 4.151.0 base (1.12.0);
#   - openssh-client (CVE-2026-60002): "affected" with no Debian 13 fix; dated exception
#     in .trivyignore.yaml (git over SSH from the workspace).

USER 10001:10001
ENV HOME=/home/coder
WORKDIR /home/coder/projects

ENTRYPOINT ["/usr/bin/tini", "-g", "--", "/usr/bin/code-server"]
CMD ["--auth", "none", "--bind-addr", "127.0.0.1:8080", "/home/coder/projects"]
