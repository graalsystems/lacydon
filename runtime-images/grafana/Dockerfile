# SPDX-License-Identifier: Apache-2.0
# grafana — espace Grafana (docs/design/orchestrateur-runs.md §4.2 ; catalogue §3.27).
# Socle : image officielle Grafana OSS 13.2.2 (Alpine 3.24), NON modifiée dans son code.
#
# LICENCE : Grafana OSS est sous AGPL-3.0. L'image est distribuée à part, sans
# modification du logiciel (seulement uid, tini, chemins de données) : à signaler dans
# runtime-images/README.md, non bloquant.
#
# Contrat (§4.2) : `grafana server` sur 127.0.0.1:3000 (GF_SERVER_HTTP_ADDR), derrière le
# sidecar `guard` (8443). Authentification JWT NATIVE de Grafana, posée au déploiement
# (pas dans l'image) : GF_AUTH_JWT_ENABLED=true, GF_AUTH_JWT_HEADER_NAME=X-Graal-Assertion,
# GF_AUTH_JWT_JWK_SET_URL=<JWKS de graal-api>, GF_AUTH_JWT_EXPECT_CLAIMS={"iss":…,"aud":…},
# GF_AUTH_JWT_USERNAME_CLAIM=sub : Grafana vérifie lui-même la signature.
#
# Écarts au socle : tini (PID 1) ; uid/gid 10001 (au lieu de 472:0) ; données et journaux
# dans /tmp/grafana (métadonnées éphémères) : compatible readOnlyRootFilesystem ;
# télémétrie et vérifications de mise à jour coupées. curl est dans le socle (8.22.0-r0,
# figé par le digest) : le build VÉRIFIE cette version (base apk) et exécute curl.
FROM grafana/grafana:13.2.2@sha256:ac461fb352abc50da10a51c7d02462e9c05488f11f53f14b3ad79a8145f638a0

LABEL org.opencontainers.image.title="graal-runtime/grafana" \
      org.opencontainers.image.licenses="AGPL-3.0-only"

USER root

# OpenShift (UID arbitraire, GID 0) : chemins inscriptibles en 10001:0, g=u (registre F9.5, 2026-10-10).
# CVE-2026-111497 (CRITICAL, décodeur brotli) : le socle porte brotli-libs 1.2.0 ; Alpine publie 1.2.1-r0
# (relevé le 2026-11-08). Même correctif que web/apps/console/docker/Dockerfile ; retirer quand le socle
# embarque >= 1.2.1-r0. L'exception de .trivyignore.yaml expire le 2026-11-21.
RUN apk add --no-cache tini=0.19.0-r3 \
    && ln -s /sbin/tini /usr/bin/tini \
    && test "$(awk '/^P:/ { p = substr($0, 3) } /^V:/ && p == "curl" { print substr($0, 3) }' /lib/apk/db/installed)" = "8.22.0-r0" \
    && curl --version >/dev/null \
    && addgroup -g 10001 graal \
    && adduser -D -u 10001 -G graal -h /home/graal -s /bin/bash graal \
    && chown -R 10001:0 /home/graal \
    && chmod -R g=u /home/graal \
    && apk upgrade --no-cache brotli-libs \
    && [ "$(apk version -t "$(apk info -e -v brotli-libs | sed 's/^brotli-libs-//')" 1.2.1-r0)" != "<" ]

COPY --chmod=0755 graal-grafana-start.sh /usr/local/bin/graal-grafana-start

ENV HOME=/home/graal \
    GF_PATHS_DATA=/tmp/grafana/data \
    GF_PATHS_LOGS=/tmp/grafana/logs \
    GF_SERVER_HTTP_ADDR=127.0.0.1 \
    GF_SERVER_HTTP_PORT=3000 \
    GF_ANALYTICS_REPORTING_ENABLED=false \
    GF_ANALYTICS_CHECK_FOR_UPDATES=false \
    GF_ANALYTICS_CHECK_FOR_PLUGIN_UPDATES=false \
    GF_NEWS_NEWS_FEED_ENABLED=false
USER 10001:10001

EXPOSE 3000
ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["/usr/local/bin/graal-grafana-start"]
