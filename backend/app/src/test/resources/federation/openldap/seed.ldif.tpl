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
cn: Lucie Annuaire
sn: Annuaire
givenName: Lucie
mail: lucie@annuaire.graal.test
userPassword: @USERPW@

dn: uid=marc,ou=people,dc=graal,dc=test
objectClass: inetOrgPerson
objectClass: organizationalPerson
objectClass: person
uid: marc
cn: Marc Annuaire
sn: Annuaire
givenName: Marc
mail: marc@annuaire.graal.test
userPassword: @USERPW@
