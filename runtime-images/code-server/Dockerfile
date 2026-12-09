# SPDX-License-Identifier: Apache-2.0
# code-server — workspace VS Code dans le navigateur (remplace docker.io/graalsystems/code-server ;
# §4.2 de docs/design/orchestrateur-runs.md). Uid renuméroté 10001 (au lieu de coder/1000 amont).
#
# Démarrage : ENTRYPOINT = /usr/bin/tini -g -- /usr/bin/code-server (PID 1 = tini, §6.4) ;
# CMD par défaut = la commande du §4.2 (`--auth none --bind-addr 127.0.0.1:8080
# /home/coder/projects`) : seul `guard` (8443) joint le serveur. Le scheduler legacy passe en args
# `/home/coder/projects/ --auth none`, qui remplacent CMD : code-server écoute alors sur son
# adresse par défaut, 127.0.0.1:8080, là où l'oauth2-proxy legacy relaie déjà
# (`--upstream=http://127.0.0.1:8080`, workspace.deployment.yaml.ftl).
#
# L'entrypoint amont n'est PLUS utilisé : /usr/bin/entrypoint.sh lance fixuid (setuid root, pour
# corriger l'appartenance au démarrage), sait se donner sudo (DOCKER_USER) et exécute dumb-init.
# Tout cela exige root à l'exécution, contraire à PSA restricted. Ici l'appartenance est corrigée
# au build ; la règle `coder ALL=(ALL) NOPASSWD:ALL` est retirée et fixuid est supprimé.
# Perdu : les scripts de démarrage de ENTRYPOINTD (/entrypoint.d), que graal n'utilise pas.
#
# NOTE : le legacy fait `sudo chown -R coder:coder /home/coder/` dans un initContainer au
# démarrage — inutile ici (appartenance réglée au build) ; seul le volume monté sur
# /home/coder/projects/ reste à la charge du pod (fsGroup ou emptyDir), voir README.md.
# Smoke : smoke.sh.
FROM codercom/code-server:4.141.0@sha256:72ab24b5680ee597dd647b30d82625752f40109b5f61bef90ffbf1ea1f02dbb8

USER root

# tini : paquet Debian 13 épinglé (socle trixie). curl est déjà dans le socle, figé par son digest
# (8.14.1-2+deb13u5) : le build VÉRIFIE cette version (dpkg-query) et exécute curl.
# OpenShift (UID arbitraire, GID 0) : chemins inscriptibles en 10001:0, g=u (registre F9.5, 2026-10-10).
# libbrotli1 1.1.0-2+deb13u1 (sécurité Debian) : CVE-2026-111497, CRITICAL (débordement du décodeur) ;
# épinglé le 2026-11-07, l'exception de .trivyignore.yaml expire le 2026-11-21.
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

# CVE CRITICAL du scan bloquant (2026-10-15, PipelineRun runtime-code-server-xz8nb) :
#   - proxy-addr 2.0.7 : corrigé par le socle 4.141.0 (dernier publié ce jour-là) ;
#   - fixuid (Go 1.20.7, CVE-2024-24790, CVE-2025-68121) : SUPPRIMÉ ci-dessus — l'entrypoint amont
#     qui l'appelait n'est plus utilisé (l'appartenance est réglée au build) ;
#   - shell-quote 1.10.0 de VS Code (CVE-2026-102422) : remplacé par 1.11.0 (même API CommonJS),
#     archive npm vérifiée par son sha256 (intégrité sha512 du registre contrôlée le 2026-10-15) ;
#   - openssh-client (CVE-2026-60002) : « affected » sans correctif Debian 13 ; exception datée
#     dans .trivyignore.yaml (git sur SSH depuis l'espace de travail).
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
