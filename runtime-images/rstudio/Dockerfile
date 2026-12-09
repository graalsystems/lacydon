# SPDX-License-Identifier: Apache-2.0
# rstudio — espace RStudio Server en mono-utilisateur NON-ROOT
# (docs/design/orchestrateur-runs.md §4.2 ; catalogue §3.27). Socle : rocker/rstudio:4.6.1
# (Ubuntu 24.04, R 4.6.1, RStudio Server 2026.09.0+174).
#
# LICENCES : RStudio Server (édition libre) est sous AGPL-3.0 ; R est sous GPL-2|GPL-3 ;
# pandoc (GPL-2) et quarto sont aussi dans le socle. Image distribuée à part, logiciels
# non modifiés : à signaler dans runtime-images/README.md, non bloquant.
#
# Non-root : le socle démarre par s6 (/init) EN ROOT, crée l'utilisateur à l'exécution et
# authentifie par PAM. Ici ni s6, ni PAM, ni root : `rserver` tourne sous 10001 avec
# --server-user = l'utilisateur courant ; la session R (rsession) est lancée sous le même uid,
# sans changement d'identité. Données serveur, base SQLite, clé de cookie et PID dans
# /tmp/rstudio-server ; journaux sur stderr (logging.conf) ; session dans HOME et /tmp.
#
# Authentification (ADR 0028) : JAMAIS --auth-none. La connexion est vérifiée par
# graal-auth-helper (--auth-pam-helper-path), qui n'admet que l'utilisateur du conteneur avec
# l'identifiant dérivé posé par graal-api dans GRAAL_TOOL_CREDENTIAL ; sans lui, graal-rstudio-start
# refuse de démarrer. graal-api ouvre la session à la place du navigateur, sur l'hôte de l'espace.
#
# Contrat : `graal-rstudio-start` (rserver --server-daemonize=0, --www-address de
# RSTUDIO_WWW_ADDRESS, défaut 127.0.0.1, --www-port 8787, options non-root et d'authentification).
FROM rocker/rstudio:4.6.1@sha256:32446ec3971379748b66639b96e72caed30901f1ebd50b9a38e5ca30d930f6eb

LABEL org.opencontainers.image.title="graal-runtime/rstudio" \
      org.opencontainers.image.licenses="AGPL-3.0-only AND GPL-2.0-or-later"

ARG DEBIAN_FRONTEND=noninteractive
# OpenShift (UID arbitraire, GID 0) : chemins inscriptibles en 10001:0, g=u (registre F9.5, 2026-10-10).
# linux-libc-dev (en-têtes du noyau du socle, pour compiler des paquets R) : 6.8.0-139 -> 6.8.0-149 (noble-updates,
# relevé le 2026-11-08) corrige 7 CVE CRITICAL sans exception (CVE-2026-63886..64007 en 142, CVE-2026-72399 et
# CVE-2026-74345 en 147). Version VÉRIFIÉE : échec franc si le dépôt Ubuntu avance (à relever alors).
# 2026-12-08 : 6.8.0-149 retirée de noble-updates, seule 6.8.0-155.155 publiée -> relevée ; ses CVE CRITICAL
# (en-têtes seuls, aucun noyau dans l'image) sont dans .trivyignore.yaml, purl linux-libc-dev@6.8.0-155.155
# (39 au 2026-12-08 : 30 + 9 relevées par runtime-rstudio-7qkjm).
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        tini=0.19.0-1 \
        curl=8.5.0-2ubuntu10.16 \
        linux-libc-dev=6.8.0-155.155 \
    && test "$(dpkg-query -W -f='${Version}' linux-libc-dev)" = "6.8.0-155.155" \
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
