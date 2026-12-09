# SPDX-License-Identifier: Apache-2.0
# unit-guard — sidecar `guard` de toute unité exposée (orchestrateur-runs.md §4.1,
# §4.2, §4.3, §3.27) : Envoy, filtre `jwt_authn`. Écoute 0.0.0.0:8443, vérifie le
# JWT court signé par la passerelle d'applications (en-tête X-Graal-Assertion,
# ES256, iss/aud/exp, JWKS publique de graal-api), retire l'assertion, recrée
# l'en-tête d'identité depuis `sub` et relaie vers 127.0.0.1:<port de l'application>.
# Sans jeton valide : 401.
#
# AUCUNE configuration dans l'image : elle est rendue par graal-api dans la ConfigMap
# de l'unité et montée en /etc/envoy/envoy.yaml (gabarit de référence, exercé par le
# smoke : envoy.example.yaml). Aucun secret non plus : une audience et l'adresse
# d'une JWKS publique.
#
# Construction : le binaire `envoy` est copié depuis l'image officielle, épinglée par
# digest (donc vérifiée), sur une Debian 13 slim — et non pris tel quel : l'image
# officielle démarre en root et descend en uid 101 par `su-exec` dans son
# docker-entrypoint.sh, geste interdit sous PSA restricted. Ici USER 10001 d'emblée,
# tini en PID 1, curl présent (§3.27).
FROM envoyproxy/envoy:v1.39.1@sha256:57e14a549d7bd43c8d3f6d03e8cfa653e037d4b38e133acd9b54f38c524401b4 AS envoy

FROM debian:trixie-slim@sha256:a99cfc517144bc59b1978475ec53b46ecabec7e43635402ee5b77cc54cd1b20a

# Paquets Debian 13 épinglés (relevés le 2026-09-28 sur ce digest).
# OpenShift (UID arbitraire, GID 0) : chemins inscriptibles en 10001:0, g=u (registre F9.5, 2026-10-10).
# libbrotli1 1.1.0-2+deb13u1 (sécurité Debian) : CVE-2026-111497, CRITICAL (débordement du décodeur) ;
# épinglé le 2026-11-07, l'exception de .trivyignore.yaml expire le 2026-11-21.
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

# --disable-hot-restart : pas de mémoire partagée dans /dev/shm (inutile sous
# Kubernetes, qui remplace le pod). --concurrency 2 : sans lui, Envoy lance un
# worker par cœur de l'HÔTE (il ne lit pas la limite CPU du cgroup) — trop pour un
# sidecar. Le pod peut surcharger `args`.
ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["envoy", "-c", "/etc/envoy/envoy.yaml", "--disable-hot-restart", "--concurrency", "2"]
