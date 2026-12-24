# SPDX-License-Identifier: Apache-2.0
# kdc: the MANAGED MIT Kerberos KDC of a tenant (revised ADR 0114: one KDC per customer, in the namespace of its
# private infrastructure). Stateless: the database is rebuilt in memory at each startup from
#   - a root key (Secret of the namespace, file /etc/graal-kdc/root, 64 hex characters), from which derive the
#     master key, the krbtgt key and the password of each principal (HMAC-SHA256, see graal-kdc.sh);
#   - the list of principals and their kvno (GRAAL_KDC_PRINCIPALS), set by graal-api on the Deployment.
# PKINIT (lot KG2a, GRAAL_KDC_PKINIT=1): the authority and the KDC certificate ALSO derive from the root
# key, computed in the pod at startup (openssl); the Secret still only carries the root key. Plugin: krb5-pkinit
# (/usr/lib/krb5/plugins/preauth/pkinit.so), same version as krb5.
# Two replicas therefore build the SAME database, and a restart changes no key: the tickets and keytabs
# already issued stay valid. Neither kadmind nor kpasswd: no remote administration, the database only changes
# through a new pod template (rollout).
#
# Non-root (10001), PSA restricted, read-only rootfs: everything is written to /var/lib/graal-kdc (in-memory
# emptyDir). Port 8888 (TCP and UDP): a non-root cannot listen on 88, the Service translates 88 → 8888.
FROM alpine:3.21@sha256:ce64758a109eb420d874a118f87920e625e12d3634e03b4a5573fd9f6e5d3507

# Native alpine packages, frozen versions (alpine 3.21 apk snapshot, checked on 2026-11-08).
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
