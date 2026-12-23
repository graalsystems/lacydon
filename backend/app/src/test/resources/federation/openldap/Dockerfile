# TEST OpenLDAP directory (F8.8, 2026-10-10): proves graal's LDAP federation against a real
# slapd, without a third-party image (the workstation's alpine + Alpine's OpenLDAP packages, OpenLDAP Public
# License). No password in the image: the entrypoint receives them through the environment
# (LDAP_ADMIN_PASSWORD, LDAP_USER_PASSWORD), drawn at random by the test.
FROM alpine:3.21
RUN apk add --no-cache openldap openldap-back-mdb openldap-clients openldap-passwd-pbkdf2 \
    && mkdir -p /run/openldap /var/lib/openldap/openldap-data \
    && chown -R ldap:ldap /run/openldap /var/lib/openldap
COPY slapd.conf.tpl /etc/openldap/slapd.conf.tpl
COPY seed.ldif.tpl /etc/openldap/seed.ldif.tpl
COPY entrypoint.sh /entrypoint.sh
RUN chmod 0555 /entrypoint.sh
EXPOSE 389
ENTRYPOINT ["/entrypoint.sh"]
