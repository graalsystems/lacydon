# SPDX-License-Identifier: Apache-2.0
# kdc — le KDC Kerberos MIT GÉRÉ d'un locataire (ADR 0114 révisée : un KDC par client, dans le namespace de son
# infrastructure privée). Sans état : la base est reconstruite en mémoire à chaque démarrage à partir de
#   - une clé racine (Secret du namespace, fichier /etc/graal-kdc/root, 64 caractères hex), dont dérivent la clé
#     maîtresse, la clé du krbtgt et le mot de passe de chaque principal (HMAC-SHA256, voir graal-kdc.sh) ;
#   - la liste des principaux et de leur kvno (GRAAL_KDC_PRINCIPALS), posée par graal-api sur le Deployment.
# PKINIT (lot KG2a, GRAAL_KDC_PKINIT=1) : l'autorité et le certificat du KDC dérivent AUSSI de la clé racine, calculés
# dans le pod au démarrage (openssl) ; le Secret ne porte toujours que la clé racine. Plugin : krb5-pkinit
# (/usr/lib/krb5/plugins/preauth/pkinit.so), même version que krb5.
# Deux répliques construisent donc la MÊME base, et un redémarrage ne change aucune clé : les tickets et keytabs
# déjà délivrés restent valides. Ni kadmind ni kpasswd : aucune administration à distance, la base ne bouge que
# par un nouveau gabarit de pod (rollout).
#
# Non-root (10001), PSA restricted, rootfs en lecture seule : tout s'écrit dans /var/lib/graal-kdc (emptyDir en
# mémoire). Port 8888 (TCP et UDP) : un non-root ne peut pas écouter sur 88, le Service traduit 88 → 8888.
FROM alpine:3.21@sha256:ce64758a109eb420d874a118f87920e625e12d3634e03b4a5573fd9f6e5d3507

# Paquets alpine natifs, versions figées (snapshot apk d'alpine 3.21, relevées le 2026-11-08).
RUN apk add --no-cache \
        bash=5.2.37-r0 \
        krb5=1.21.3-r0 \
        krb5-server=1.21.3-r0 \
        krb5-pkinit=1.21.3-r0 \
        openssl=3.3.7-r2 \
        tini-static=0.19.0-r3 \
    && ln -s /sbin/tini-static /usr/bin/tini \
    && addgroup -g 10001 graal \
    && adduser -D -u 10001 -G graal -h /home/graal -s /bin/bash graal \
    && mkdir -p /var/lib/graal-kdc \
    && chown -R 10001:0 /var/lib/graal-kdc /home/graal \
    && chmod -R g=u /var/lib/graal-kdc /home/graal

COPY --chmod=0555 graal-kdc.sh /usr/local/bin/graal-kdc.sh

ENV HOME=/home/graal
USER 10001:10001
EXPOSE 8888
ENTRYPOINT ["/usr/bin/tini", "-g", "--"]
CMD ["/usr/local/bin/graal-kdc.sh"]
