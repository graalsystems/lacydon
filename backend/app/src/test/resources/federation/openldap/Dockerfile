# Annuaire OpenLDAP de TEST (F8.8, 2026-10-10) : prouve la fédération LDAP de graal contre un vrai
# slapd, sans image tierce (alpine du poste + paquets OpenLDAP d'Alpine, licence OpenLDAP Public
# License). Aucun mot de passe dans l'image : l'entrypoint les reçoit par l'environnement
# (LDAP_ADMIN_PASSWORD, LDAP_USER_PASSWORD), tirés au hasard par le test.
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
