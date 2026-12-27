# SPDX-License-Identifier: Apache-2.0
# rstudio — RStudio Server workspace as single-user NON-ROOT
# (docs/design/run-orchestrator.md §4.2; catalog §3.27). Base: rocker/rstudio:4.6.1
# (Ubuntu 24.04, R 4.6.1, RStudio Server 2026.09.0+174).
#
# LICENSES: RStudio Server (open-source edition) is under AGPL-3.0; R is under GPL-2|GPL-3;
# pandoc (GPL-2) and quarto are also in the base. Image distributed separately, software
# unmodified: to be stated in runtime-images/README.md, not blocking.
#
# Non-root: the base starts with s6 (/init) AS ROOT, creates the user at run time and
# authenticates through PAM. Here no s6, no PAM, no root: `rserver` runs as 10001 with
# --server-user = the current user; the R session (rsession) is started under the same uid,
# without changing identity. Server data, SQLite database, cookie key and PID in
# /tmp/rstudio-server; logs on stderr (logging.conf); session in HOME and /tmp.
#
# Authentication (ADR 0028): NEVER --auth-none. The login is checked by
# graal-auth-helper (--auth-pam-helper-path), which only admits the container user with
# the derived credential set by graal-api in GRAAL_TOOL_CREDENTIAL; without it, graal-rstudio-start
# refuses to start. graal-api opens the session in place of the browser, on the workspace host.
#
# Contract: `graal-rstudio-start` (rserver --server-daemonize=0, --www-address from
# RSTUDIO_WWW_ADDRESS, default 127.0.0.1, --www-port 8787, non-root and authentication options).
FROM rocker/rstudio:4.6.1@sha256:32446ec3971379748b66639b96e72caed30901f1ebd50b9a38e5ca30d930f6eb

LABEL org.opencontainers.image.title="graal-runtime/rstudio" \
      org.opencontainers.image.licenses="AGPL-3.0-only AND GPL-2.0-or-later"

ARG DEBIAN_FRONTEND=noninteractive
# OpenShift (arbitrary UID, GID 0): writable paths as 10001:0, g=u (register F9.5, 2026-10-10).
# linux-libc-dev (kernel headers of the base, to compile R packages): 6.8.0-139 -> 6.8.0-149 (noble-updates,
# read on 2026-11-08) fixes 7 CRITICAL CVEs without exception (CVE-2026-63886..64007 in 142, CVE-2026-72399 and
# CVE-2026-74345 in 147). Version VERIFIED: clean failure if the Ubuntu repository moves on (read it again then).
# 2026-12-08: 6.8.0-149 removed from noble-updates, only 6.8.0-155.155 published -> bumped; its CRITICAL CVEs
# (headers only, no kernel in the image) are in .trivyignore.yaml, purl linux-libc-dev@6.8.0-155.155
# (39 as of 2026-12-08: 30 + 9 reported by runtime-rstudio-7qkjm).
# 2026-12-27: 6.8.0-155.155 -> 6.8.0-163.163 (noble-updates), six more CRITICAL CVEs were reported in 155.
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-1 \
        curl=8.5.0-2ubuntu10.17 \
        linux-libc-dev=6.8.0-163.163 \
    && test "$(dpkg-query -W -f='${Version}' linux-libc-dev)" = "6.8.0-163.163" \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd -g 10001 graal \
    && useradd -u 10001 -g graal -d /home/graal -m -s /bin/bash graal \
    && chown -R 10001:0 /home/graal \
    && chmod -R g=u /home/graal

COPY rstudio/database.conf rstudio/logging.conf /etc/rstudio/
COPY --chmod=0755 graal-rstudio-start.sh /usr/local/bin/graal-rstudio-start
COPY --chmod=0755 graal-auth-helper /usr/local/bin/graal-auth-helper

ENV HOME=/home/graal \
    USER=graal
WORKDIR /home/graal
USER 10001:10001

EXPOSE 8787
ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["/usr/local/bin/graal-rstudio-start"]
