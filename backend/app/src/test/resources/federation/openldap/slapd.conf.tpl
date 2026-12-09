include /etc/openldap/schema/core.schema
include /etc/openldap/schema/cosine.schema
include /etc/openldap/schema/inetorgperson.schema
pidfile /run/openldap/slapd.pid
argsfile /run/openldap/slapd.args
modulepath /usr/lib/openldap
moduleload back_mdb.so
database mdb
maxsize 104857600
suffix "dc=graal,dc=test"
rootdn "cn=admin,dc=graal,dc=test"
rootpw @ROOTPW@
directory /var/lib/openldap/openldap-data
index objectClass eq
index uid eq
access to attrs=userPassword by self write by anonymous auth by dn.exact="cn=admin,dc=graal,dc=test" read by * none
access to * by dn.exact="cn=admin,dc=graal,dc=test" read by users read by * none
