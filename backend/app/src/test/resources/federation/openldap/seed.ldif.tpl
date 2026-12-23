dn: dc=graal,dc=test
objectClass: top
objectClass: dcObject
objectClass: organization
o: graal test
dc: graal

dn: ou=people,dc=graal,dc=test
objectClass: organizationalUnit
ou: people

dn: uid=lucie,ou=people,dc=graal,dc=test
objectClass: inetOrgPerson
objectClass: organizationalPerson
objectClass: person
uid: lucie
cn: Lucie Directory
sn: Directory
givenName: Lucie
mail: lucie@directory.graal.test
userPassword: @USERPW@

dn: uid=marc,ou=people,dc=graal,dc=test
objectClass: inetOrgPerson
objectClass: organizationalPerson
objectClass: person
uid: marc
cn: Marc Directory
sn: Directory
givenName: Marc
mail: marc@directory.graal.test
userPassword: @USERPW@
