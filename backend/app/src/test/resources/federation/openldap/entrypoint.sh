#!/bin/sh
# Sets the passwords RECEIVED through the environment (never in the image), loads the directory, then
# runs slapd in the foreground on ldap:///.
set -eu
: "${LDAP_ADMIN_PASSWORD:?LDAP_ADMIN_PASSWORD missing}"
: "${LDAP_USER_PASSWORD:?LDAP_USER_PASSWORD missing}"
ROOT_HASH=$(slappasswd -s "$LDAP_ADMIN_PASSWORD")
USER_HASH=$(slappasswd -s "$LDAP_USER_PASSWORD")
sed "s|@ROOTPW@|$ROOT_HASH|" /etc/openldap/slapd.conf.tpl > /etc/openldap/slapd.conf
sed "s|@USERPW@|$USER_HASH|" /etc/openldap/seed.ldif.tpl > /tmp/seed.ldif
slapadd -f /etc/openldap/slapd.conf -l /tmp/seed.ldif
rm -f /tmp/seed.ldif
chown -R ldap:ldap /var/lib/openldap /run/openldap
exec slapd -d 256 -u ldap -g ldap -f /etc/openldap/slapd.conf -h "ldap:///"
