# SPDX-License-Identifier: Apache-2.0
# superset — espace Apache Superset (docs/design/orchestrateur-runs.md §4.2 ; catalogue
# §3.27). Socle : image officielle Apache Superset 6.1.0 (Debian 12, Python 3.10),
# Apache-2.0. curl est dans le socle (7.88.1-10+deb12u15, figé par le digest) : le build
# VÉRIFIE cette version (dpkg-query) et exécute curl, et échoue si le socle change.
#
# Contrat (§4.2) : serveur sur 127.0.0.1:8088 derrière `guard` (8443), métadonnées
# SQLite éphémères, identité par en-tête (AUTH_REMOTE_USER, voir superset_config.py).
#
# Écarts au socle : tini (PID 1) ; uid/gid 10001 (au lieu de superset/1000) ;
# superset_config.py dans PYTHONPATH (/app/pythonpath) ; SUPERSET_HOME dans /tmp :
# compatible readOnlyRootFilesystem.
FROM apache/superset:6.1.0@sha256:16b50bbef6648912a79e3293d418fefa743ce555d36c5af6b85d859119ed7f88

LABEL org.opencontainers.image.title="graal-runtime/superset" \
      org.opencontainers.image.licenses="Apache-2.0"

USER root

ARG DEBIAN_FRONTEND=noninteractive
# OpenShift (UID arbitraire, GID 0) : chemins inscriptibles en 10001:0, g=u (registre F9.5, 2026-10-10).
# libbrotli1 1.0.9-2+deb12u1 (sécurité Debian) : CVE-2026-111497, CRITICAL (débordement du décodeur) ;
# épinglé le 2026-11-07, l'exception de .trivyignore.yaml expire le 2026-11-21.
RUN apt-get update \
    && apt-get install -y --no-install-recommends tini=0.19.0-1+b3 libbrotli1=1.0.9-2+deb12u1 \
    && rm -rf /var/lib/apt/lists/* \
    && test "$(dpkg-query -W -f='${Version}' curl)" = "7.88.1-10+deb12u15" \
    && curl --version >/dev/null \
    && groupadd -g 10001 graal \
    && useradd -u 10001 -g graal -d /home/graal -m -s /bin/bash graal \
    && chown -R 10001:0 /home/graal \
    && chmod -R g=u /home/graal

# CVE CRITICAL du scan bloquant (2026-10-15, PipelineRun runtime-superset-sl2nw), aucune image
# Superset plus récente que 6.1.0 publiée ce jour-là :
#   - PyJWT 2.10.1 du venv (/app/.venv) -> 2.14.0 (CVE-2026-102268), roue vérifiée par son sha256
#     (PyPI), sans dépendance (typing_extensions >= 4.0 est déjà dans le venv), puis `pip check` ;
#   - 2026-11-07 : certifi -> 2026.10.23 (GHSA-6q48-6c7w-9gw2) et brotli -> 1.2.1 (CVE-2026-111497) dans le
#     même venv, par requirements.lock (PyJWT y passe aussi) ; uv 0.12.10 (GHSA-hq85-5cpj-mr62) DÉSINSTALLÉ du
#     Python système : il ne sert qu'à docker-bootstrap.sh en mode développement (root), jamais lancé ici.
#     pillow 11.3.0 reste : la correction est 13.0.0 et Superset 6.1.0 exige Pillow<13 (exception datée) ;
#   - linux-libc-dev (CVE-2026-43185, « affected » sans correctif Debian) PURGÉ avec les deux paquets
#     d'en-têtes qui en dépendent (libc6-dev, libsasl2-dev) : des en-têtes C pour compiler, inutiles à
#     l'exécution (aucun compilateur dans le socle).
COPY requirements.lock /tmp/superset-venv.lock
RUN pip --python /app/.venv/bin/python install --no-cache-dir --no-deps --require-hashes \
        --only-binary=:all: -r /tmp/superset-venv.lock \
    && rm /tmp/superset-venv.lock \
    && /usr/local/bin/python -m pip uninstall -y uv \
    && ! command -v uv \
    && pip --python /app/.venv/bin/python check \
    && test "$(/app/.venv/bin/python -c 'import jwt; print(jwt.__version__)')" = "2.14.0" \
    && test "$(/app/.venv/bin/python -c 'import certifi; print(certifi.__version__)')" = "2026.10.23" \
    && test "$(/app/.venv/bin/python -c 'import importlib.metadata as m; print(m.version("brotli"))')" = "1.2.1" \
    && dpkg --purge linux-libc-dev libc6-dev libsasl2-dev \
    && ! dpkg-query -W linux-libc-dev 2>/dev/null

COPY superset_config.py /app/pythonpath/superset_config.py
COPY --chmod=0755 graal-superset-start.sh /usr/local/bin/graal-superset-start

ENV HOME=/home/graal \
    SUPERSET_HOME=/tmp/superset \
    SUPERSET_BIND_ADDRESS=127.0.0.1 \
    SUPERSET_PORT=8088
WORKDIR /app
USER 10001:10001

EXPOSE 8088
ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["/usr/local/bin/graal-superset-start"]
