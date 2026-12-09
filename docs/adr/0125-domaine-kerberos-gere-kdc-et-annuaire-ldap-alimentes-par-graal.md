# ADR 0125 — Un domaine Kerberos géré : le KDC du locataire et un annuaire LDAP en lecture seule, alimentés par graal

**Date** : 2026-12-04 · **Statut** : proposée (demande de Vincent du 2026-12-04, option A retenue par l'orchestrateur ;
à accepter par Vincent) · **Portée** : KDC géré (`runtime-images/kdc`, `ManagedKdcManager`), nouvel annuaire géré
(`runtime-images/ldap`, à créer), IAM (SCIM, utilisateurs, groupes), contrat (additif), console, MCP (lecture) ·
**Complète** : [ADR 0114](0114-kerberos-le-kdc-du-client-ou-un-kdc-gere-par-client.md) (décision 1, lots KG1 à KG3,
K2) et [ADR 0121](0121-provisionnement-scim-des-utilisateurs-et-groupes-d-un-locataire.md) (SCIM) · **Amenderait, une
fois livrée** : l'addendum KG2 de l'ADR 0114 (principal d'utilisateur « créé au premier `graal kinit` ») ·
**Suit le patron de** : [ADR 0100](0100-entrepots-geres-dans-le-namespace-du-client.md) (service géré dans le namespace
de l'infrastructure privée du locataire) · **Dossier** : `docs/design/kerberos.md`

## Contexte

Demande de Vincent (2026-12-04) : « une feature dans graal qui lance une instance Kerberos qui sync un AD distant ou,
dans notre cas, alimentée par les users/identities de graal ».

**Ce qui existe** (relu le 2026-12-04 dans `main` et dans l'ADR 0114) :

| Pièce | État | Preuve |
|---|---|---|
| KDC MIT 1.21.3 par locataire, sans état (clé racine scellée, base reconstruite en mémoire, liste des principaux sur le Deployment), dans le namespace de l'infrastructure privée (KG1) | en dev et prod (image `kdc:5d8108f9`) | banc k3d ; `kg2f-dev.sh` 29/29 sur dev (2026-11-09) |
| Tickets des utilisateurs par SSO : `graal login` + `graal kinit`, PKINIT avec un certificat de 5 min, relais KKDCP par l'edge (KG2) | dev et prod ; prouvé sur dev | `kg2f-dev.sh` 29/29 |
| Principal d'utilisateur `<nom>@REALM` (`:sso`, `-nokey`) | **créé au premier certificat** (`POST /kerberos/kdc/me/certificate`), nom figé au `sub` (`s_system.kerberos_user_binding`), 500 au plus par KDC | `ManagedKdcSsoUsersTest`, `ManagedKdcK3dLiveTest` |
| Révocation | à la main par l'administrateur, ou par le rapprochement QUOTIDIEN `ManagedKdcUserReconciliation` (utilisateur supprimé de Keycloak : 404) ; **rien à la désactivation** (`active: false` de SCIM, fiche verrouillée) | `ManagedKdcProxyTest` |
| Confiance de l'AD du client vers le KDC géré, sens « in » seul (KG3) | prouvée sur dev contre MIT (37/37) et Samba AD 4.20.6 (39/39) ; Windows Server non joué | `kg3-dev.sh` |
| SCIM 2.0 par locataire : comptes prêts avant la première connexion, groupes gérés par l'annuaire du client (ADR 0121) | code fusionné (`ScimContextTest`) ; statut « proposée » ; aucun vrai Entra | ADR 0121 « Non vérifié » |
| SSO entrant : AD → Keycloak (fédération LDAP + Kerberos, SPNEGO) → `graal kinit` → TGT du KDC géré (K7) | banc Docker seul, faux graal-api | `sso-spnego.sh --ldap --kinit` 26/26 (#979, 2026-11-27), `sso-spnego.sh` 11/11 (#967, 2026-11-26) |
| `+requires_preauth` | **déjà posé sur tous les principaux** (`runtime-images/kdc/graal-kdc.sh`, lignes 262 et 264, relu le 2026-12-04) | `runtime-images/kdc/smoke.sh` |
| Groupes en Kerberos ou en LDAP | **rien** : un service kerbérisé (namenode, Hive, Ranger) qui reçoit `alice@REALM` n'a aucun moyen de connaître ses groupes, sauf des comptes Unix posés à la main sur ses hôtes | — |

La chaîne d'identité d'un locataire est donc déjà : annuaire du client (AD, Entra) → Keycloak (fédération, ou SCIM) →
graal (utilisateurs, groupes) → KDC géré (principaux). Il lui manque trois choses pour faire un **domaine** utilisable par
un parc Hadoop ou des outils qui ne parlent que Kerberos et LDAP :

1. les principaux d'utilisateur n'existent qu'après un premier `graal kinit` : un service ne peut rien préparer pour eux
   (ACL HDFS, politique Ranger), et le premier certificat de chaque utilisateur coûte un rollout du KDC ;
2. une personne désactivée par l'annuaire du client garde son principal jusqu'au rapprochement quotidien, qui ne voit
   que les suppressions ;
3. **les groupes ne sont publiés nulle part** : `hadoop.security.group.mapping` (Hadoop, Hive, HBase), l'`usersync` de
   Ranger et SSSD attendent un annuaire LDAP.

## Décision

**Option A — un « domaine Kerberos géré » : le KDC géré du locataire, complété d'un ANNUAIRE LDAP géré, en lecture seule
pour ses consommateurs, tous deux alimentés par graal.** graal est la seule source de vérité ; rien n'est écrit dans le
domaine autrement que par graal-api ; aucun mot de passe d'utilisateur n'existe.

### 1. Sources et périmètre

| Publié | Source dans graal | KDC | Annuaire |
|---|---|---|---|
| Personnes | fiches `s_iam.user` HUMAINES du locataire (venues par SSO, par SCIM ou par `POST /users`), non verrouillées ; jamais un administrateur de la plateforme, un agent, une Application, une identité de job (la règle de KG2b) | principal `<nom>@REALM` `:sso` créé D'AVANCE | `ou=people` |
| Groupes | `s_iam.group` du locataire (internes et SCIM), membres humains publiés seulement ; un groupe vide n'est pas publié | — | `ou=groups` |
| Comptes des runs | `run/<projet>` (source `managed` des identités, KG1/K2) | inchangé | `ou=services`, `uid = run-<projet>` (la règle `auth_to_local` du banc K0, donnée par le guide) |
| Comptes de service | principaux de service déclarés par l'administrateur avec l'option `account: true` | inchangé (keytab ; mot de passe sur option, §5) | `ou=services` |

Périmètre facultatif : un **groupe de périmètre** (`scope_group_id`) limite les personnes publiées et pré-créées à ses
membres ; vide = toutes les personnes du locataire. Le plafond de 500 principaux d'utilisateur par KDC (KG2b) reste :
au-delà, la mise en marche est refusée (409 `KERBEROS_DIRECTORY_TOO_LARGE`) et le groupe de périmètre est la parade.

### 2. Le composant LDAP : OpenLDAP (`slapd`) d'Alpine, sans état, en lecture seule

| Point | Choix |
|---|---|
| Implémentation | **OpenLDAP 2.6** (paquets d'Alpine 3.21, versions figées comme `krb5=1.21.3-r0` du KDC) : l'implémentation de référence, celle que les clients visés (`LdapGroupsMapping` de Hadoop, `usersync` de Ranger, SSSD) supposent ; déjà construite dans le dépôt pour les tests de fédération (`backend/app/src/test/resources/federation/openldap/`, F8.8, prouvé le 2026-10-10). On achète le serveur, on ne construit que la colle (même règle que le KDC) |
| Image | `runtime-images/ldap` : Alpine 3.21 épinglée par empreinte, `openldap`, `openldap-back-mdb`, modules de hachage, un `graal-ldap.sh` ; non-root (10001), rootfs en lecture seule, aucune capacité, seccomp `RuntimeDefault` (PSA restricted) ; port 8636 (un non-root n'écoute pas sous 1024, le Service traduit 636 → 8636). Construite par la CI Tekton comme `runtime-images/kdc`, poussée sur Harbor, signée ; référencée par le ConfigMap de graal-api (`GRAAL_KERBEROS_LDAP_IMAGE`). Vide : **501 `feature_disabled` `kerberos.directory`** |
| Sans état | même patron que le KDC : au démarrage, `slapadd` charge en `back-mdb` sur un `emptyDir` en mémoire le LDIF que graal-api a rendu, puis `slapd` sert la base avec `readonly on`. Même LDIF = même annuaire ; ni volume, ni sauvegarde, ni réplication ; deux répliques possibles |
| Changement | le LDIF vit dans une **ConfigMap immuable par version**, nommée par l'empreinte de son contenu ; graal-api la crée, pose son nom sur le gabarit du Deployment (rollout sans coupure, `RollingUpdate` 0/1, `minReadySeconds`, comme le KDC), puis supprime l'ancienne. Le Role de référence de graal-api (`deploy/graal-runtime/templates/runtime-rbac.yaml`, celui que vérifie une infrastructure, ADR 0088 §2) a déjà `create` et `delete` sur `configmaps`, `services` et `secrets`, et ce qu'il faut sur `deployments` et `networkpolicies` (le KDC les crée) : **aucun droit Kubernetes de plus**, aucun `patch` de Secret ni de ConfigMap, pas d'`exec` |
| Aucune écriture | ni `rootpw` (le `rootdn` n'a aucun mot de passe : personne ne s'y lie), ni `ldapmodify`, ni `ppolicy`, ni `back-config` exposé (`slapd.conf` en lecture seule) ; liaison anonyme refusée (`disallow bind_anon`, `require authc`) |
| La clé racine | **jamais montée dans le pod de l'annuaire**. graal-api dérive ce dont il a besoin (empreintes des mots de passe de liaison, clé TLS) ; une compromission de `slapd` ne donne ni le realm, ni un ticket |
| Transport | **LDAPS seul** (pas de LDAP clair ni de StartTLS facultatif : l'AD du banc K7 refusait déjà la liaison simple en clair). Autorité dérivée de la clé racine (`secret("ldap-ca\|REALM")`, ECDSA déterministe comme `KdcPkinit`, distincte de l'autorité PKINIT) ; certificat du serveur au nom DNS du Service ; clé et certificat dans un Secret `<ldap>-tls` créé une fois (déterministe : une recréation donne les mêmes octets ; rotation = version de l'autorité + 1, suppression et recréation du Secret, rollout) |
| Ressources | demandes 10m / 32Mi, limites 200m / 128Mi (à mesurer au banc pour 500 personnes) |

### 3. Schéma et identifiants

- **Base** : les labels du realm en `dc=` (`ACME.GRAAL` → `dc=acme,dc=graal`) ; `ou=people`, `ou=groups`, `ou=services`,
  `ou=binds`.
- **Personnes** : `inetOrgPerson` + `posixAccount` ; `uid` = **le nom du principal** (`KerberosUserSso#normalise`, figé
  au `sub` par `kerberos_user_binding`), de sorte que la règle `auth_to_local` par défaut (`alice@REALM` → `alice`) tombe
  sur l'entrée ; `cn`, `sn`, `givenName`, `displayName` ; `uidNumber`, `gidNumber` (groupe primaire du locataire
  `graal-users`), `homeDirectory` `/home/<uid>`, `loginShell` `/usr/sbin/nologin`. **`mail` non publié par défaut**
  (interrupteur `publish_mail`). Jamais publiés : le `sub`, l'`externalId` SCIM, les attributs de Keycloak, un
  `userPassword`.
- **Groupes** : schéma **RFC 2307bis** (`posixGroup` auxiliaire, fichier de schéma livré dans l'image) : `groupOfNames` +
  `posixGroup`, `cn` = nom du groupe graal normalisé comme un nom de principal (collision : groupe non publié, nommé),
  `gidNumber`, `member` (DN) **et** `memberUid` (nom court) — le mode POSIX de `LdapGroupsMapping` lit `memberUid`,
  `usersync` de Ranger lit `member`. `memberOf` sur les personnes : overlay `dynlist` d'OpenLDAP 2.6 (calculé à la
  lecture, rien d'écrit) ; repli : l'attribut écrit au chargement.
- **`uidNumber` / `gidNumber` stables** : candidat **dérivé** (SHA-256 de `locataire|uid|sub` pour une personne,
  `locataire|gid|id du groupe` pour un groupe, ramené dans [1 000 000 ; 2^31 − 1], loin des UID des conteneurs 10001 et
  10002), puis **figé à la première publication** dans la table de liaison (colonnes ajoutées à
  `s_system.kerberos_user_binding`, et une table sœur pour les groupes et les comptes de service), unique par locataire,
  sonde linéaire sur collision, **jamais réattribué**, même après suppression — comme le nom. Un KDC ou un annuaire
  recréé rend à chacun son numéro.

### 4. Ce qui change dans le KDC

| Point | Avant | Après |
|---|---|---|
| Création des principaux d'utilisateur | au premier `me/certificate` | **d'avance**, dès que la personne entre dans le périmètre (SCIM `POST /Users`, `POST /users`, première connexion SSO, ajout au groupe de périmètre), si `sso_users` est vrai. Le premier `graal kinit` ne fait plus de rollout (fin du 503 `Retry-After` du premier certificat) |
| Nom en conflit | 409 `KERBEROS_USER_NAME_TAKEN` au `kinit` | même règle (premier arrivé), décidée à la pré-création ; la personne en conflit n'est publiée ni au KDC ni dans l'annuaire, et l'écran d'administration le dit |
| `+requires_preauth` | posé sur tous les principaux | inchangé, **figé par un test de l'image** (aucun principal sans pré-authentification : pas d'AS-REP roasting) |
| Désactivation | rien avant le rapprochement quotidien, et seulement à la suppression | **révocation immédiate** à `active: false` (SCIM) ou au verrouillage de la fiche : principal retiré (`retired`, raison `directory`), entrée retirée de l'annuaire, un seul rollout regroupé. `active: true` rétablit un principal révoqué par l'annuaire, jamais un principal révoqué par l'administrateur (raison `admin`) |
| Suppression | rapprochement quotidien (404 de Keycloak) | inchangé, plus la suppression SCIM (`DELETE /Users`) traitée comme une désactivation |

Un ticket déjà émis vaut jusqu'à sa fin (8 h au plus pour une personne) : Kerberos ne révoque pas un ticket. C'est dit,
pas résolu (voir « Ce qui ferait changer d'avis »).

### 5. Mots de passe : seulement sur option, seulement pour un compte de service

- Une **personne n'a jamais de mot de passe Kerberos** : PKINIT par `graal kinit` seulement (`-nokey`, décision KG2).
- Un **principal de service** déclaré avec `password_login: true` peut se connecter par mot de passe (outil BI, client
  qui ne lit pas de keytab). Ce mot de passe **n'est stocké nulle part** : c'est celui que le KDC dérive déjà de la clé
  racine (`secret("principal|<nom>@REALM|<kvno>")`, 64 caractères hexadécimaux), **rendu une fois** par
  `POST …/principals/{id}/password` (`Cache-Control: no-store`), jamais par un `GET`, jamais en base ni au journal —
  la règle du mot de passe de confiance de KG3. Perdu ou divulgué : rotation (`kvno` + 1, rollout). Jamais choisi par un
  humain (pas de `kpasswd`) : 256 bits d'entropie, le kerberoasting n'a rien à casser.
- **Alternative recommandée** : la keytab (`GET …/principals/{id}/keytab`, existante), qui ne passe pas par un clavier.
- **Mots de passe de liaison à l'annuaire** (`ou=binds`) : même mécanisme — `secret("ldap-bind|REALM|<nom>|<version>")`,
  rendu une fois à la création ou à la rotation ; le LDIF ne porte que son empreinte `{PBKDF2-SHA512}`. Un compte de
  liaison est créé par l'administrateur du locataire, un par consommateur (namenode, Ranger…).

### 6. Rapprochement : graal est la source, le domaine suit

- **À l'événement** : chaque écriture qui change le périmètre (SCIM, utilisateurs, groupes et membres, verrouillage,
  principaux, comptes de liaison) marque le domaine du locataire « à rendre ».
- **Rendu regroupé** sur le leader (`LeaderElection`, comme `ManagedKdcUserReconciliation` et `CliClientSync`) : au plus
  un rendu par domaine et par minute ; l'état voulu (principaux, LDIF) est calculé depuis la base de graal, comparé par
  empreinte à ce que portent le Deployment et la ConfigMap ; rollout seulement s'il diffère. Les patchs du KDC restent en
  série sous le verrou consultatif de KG3.
- **Rattrapage périodique** (15 min) : le même calcul, pour un événement perdu ou un redémarrage de graal-api.
- **Garde contre le retrait en masse** (celle de KG2c) : un rapprochement qui retirerait plus de max(5, 1/5) des entrées
  sans événement explicite (realm recréé, panne de Keycloak) ne retire rien et avertit. Une désactivation SCIM explicite
  passe.
- Le rapprochement quotidien avec Keycloak (KG2c) reste.

### 7. Réseau et accès

- L'annuaire vit **à côté du KDC**, dans le namespace de l'infrastructure privée et fiable du locataire (règle de lieu
  de l'ADR 0100), un annuaire par KDC, jamais partagé.
- **Entrée** : TCP 8636 seulement, depuis les mêmes pods que le KDC (`kdc.network-policy.yaml.ftl`) : runs du locataire
  (`tenant_id`), pods du locataire marqués **`graal.systems/kerberos-client`** (le même label : être « membre du
  domaine » ouvre le KDC et l'annuaire), graal-api (sonde de santé). **Sortie : aucune.** Keycloak n'y est pas admis :
  l'annuaire géré ne peut pas devenir une source de fédération du realm (boucle).
- **Lecture seule par liaison de service** : une liaison lit `ou=people`, `ou=groups`, `ou=services` et les seuls
  attributs publiés ; `userPassword` de `ou=binds` n'est lisible par personne (`by anonymous auth`) ; `sizelimit`
  borné (plafond du locataire + marge).

### 8. Contrat, console, MCP (additifs)

- `GET`/`PUT`/`DELETE /kerberos/kdc/directory` (mise en marche, `scope_group_id`, `publish_mail`, état lu du cluster,
  URL `ldaps://`, base, autorité) ; `GET`/`POST /kerberos/kdc/directory/binds`, `DELETE …/{id}`, `POST …/{id}/rotate` ;
  `POST /kerberos/kdc/principals/{id}/password` ; champ `account` et `password_login` d'un principal de service. Droit
  `/tenant/admin`, avant le corps. Image absente : 501 `feature_disabled` `kerberos.directory`.
- `GET /kerberos/kdc/directory/client-config` rend les fragments à poser chez le consommateur, **sans mot de passe** :
  `core-site.xml` de `LdapGroupsMapping` (URL, base, filtres POSIX, `memberUid`, fichier du mot de passe à fournir),
  `sssd.conf` (schéma `rfc2307bis`), `usersync` de Ranger, et la règle `auth_to_local` des comptes de run.
- Console : section « Annuaire » de `/$tenant/kerberos` (état, périmètre, comptes de liaison avec mot de passe montré
  une fois, conflits de noms). MCP : **une lecture** (`kerberos_directory_status`) ; aucun outil ne crée une liaison, ne
  rend un mot de passe ni ne touche au périmètre.

## Options écartées

| Option | Pourquoi non |
|---|---|
| **B — Samba AD géré par locataire** (un vrai contrôleur de domaine) | mesuré au banc K0 : le DC Samba tourne **en root**, avec six capacités, dans un namespace PSA **baseline** — contraire à l'invariant d'installation (PSA restricted) ; il porte un **état** lourd (`sam.ldb`, sysvol, réplication, sauvegarde), stocke des **mots de passe** (clés NT et AES de chaque compte, kerberoastables si faibles), et doublonne le KDC géré déjà en production. Un client qui veut joindre des postes Windows à un domaine installe son AD ; graal s'y raccorde (cas 1 de l'ADR 0114) |
| **C — Synchroniser un AD distant** (copier ses comptes et leurs clés dans le KDC géré) | copier les clés exige le droit de réplication **DCSync** (« Replicating Directory Changes All »), équivalent à un administrateur du domaine, et ferait de graal le détenteur des clés NT de tout l'AD du client. La voie propre existe : la **confiance KG3** (l'AD reste maître des mots de passe, ses utilisateurs obtiennent des tickets du realm géré) et la **fédération LDAP de Keycloak** ou **SCIM** pour les identités, qui alimentent l'option A |
| lldap | une base à état (SQLite ou PostgreSQL), une interface d'administration et un changement de mot de passe intégrés : un annuaire **inscriptible** à côté d'une source de vérité qui est graal ; attributs POSIX partiels |
| glauth | sans état (configuration en fichier) et en lecture seule par nature : le plus proche du besoin, mais un projet plus petit, un LDAP partiel (schéma, contrôles, ACL) et aucune preuve avec Ranger ni SSSD. **Repli** si OpenLDAP non-root échoue au banc |
| 389-ds, FreeIPA | conçus à état et répliqués (le contraire du patron sans état), images lourdes, FreeIPA root et systemd ; écartés pour les mêmes raisons qu'É-c dans le dossier §3.4 |
| Un point LDAP servi par graal-api | du code de protocole dans le processus multi-locataire (l'objection d'É-b), et un chemin réseau des pods du locataire vers graal-api |

## Conséquences

- Un locataire sans annuaire obtient, sans configuration, un domaine Kerberos + LDAP où ses personnes, ses groupes et ses
  comptes de run existent **avant** leur premier usage : un namenode ou un Ranger peut poser des ACL et résoudre les
  groupes de `alice@REALM`.
- Un locataire **avec** AD garde son AD maître : confiance KG3 pour les tickets, fédération Keycloak ou SCIM pour les
  identités ; l'annuaire géré publie les noms et groupes tels que graal les voit.
- Un **pod de plus** par locataire qui l'active (dans le namespace de son infrastructure, pas dans le quota de la
  plateforme), et un rollout regroupé de l'annuaire (et du KDC si un principal change) à chaque changement du périmètre.
- La liste des principaux reste sur le Deployment du KDC ; à 500 personnes elle tient (≈ 20 Kio). **Au-delà de ≈ 3 000**,
  une variable d'environnement dépasse la limite de 128 Kio par chaîne de Linux (`MAX_ARG_STRLEN`) : la liste devra
  passer, elle aussi, par une ConfigMap immuable.
- Les noms et groupes des personnes sont recopiés dans le namespace du locataire (données personnelles minimales, purgées
  avec la personne, le KDC ou le locataire).

## Sécurité (revue attendue de `security-reviewer` avant le premier lot de code)

| Risque | Parade |
|---|---|
| Surface de `slapd` (un démon réseau de plus, historique de CVE d'OpenLDAP) | LDAPS seul, liaison authentifiée obligatoire, base en lecture seule sans `rootpw`, aucune sortie réseau, entrée limitée aux pods du locataire, non-root, rootfs en lecture seule, image reconstruite sur les correctifs d'Alpine et passée à Trivy par la CI ; la clé racine n'est pas dans le pod |
| Énumération | c'est la fonction d'un annuaire (Ranger énumère) ; bornée aux comptes de liaison que l'administrateur du locataire crée, aux pods admis par la NetworkPolicy, à un jeu d'attributs minimal (`mail` éteint par défaut), et au périmètre choisi. L'énumération des principaux par le relais KKDCP (décision du 2026-11-11 de l'ADR 0114) n'est pas aggravée : les noms publiés sont ceux du KDC |
| Isolation entre locataires | un KDC et un annuaire par locataire, dans le namespace de SON infrastructure ; NetworkPolicy par `tenant_id` ; mots de passe de liaison et autorité TLS dérivés de la clé racine du locataire ; aucune base, aucun DN ni aucun processus partagé ; contrôlé au banc par un pod d'un autre locataire |
| Mot de passe de liaison ou de service divulgué | dérivé, rendu une fois, jamais en base ; empreinte PBKDF2 seulement dans la ConfigMap ; rotation par version ; suppression d'une liaison = rollout |
| Intégrité (un consommateur écrit dans l'annuaire) | aucun chemin d'écriture : `readonly on`, aucun `rootpw`, `back-config` non exposé |
| Confusion de noms avec un AD en confiance (KG3) | `alice@AD` réduit à `alice` par un `auth_to_local` trop large recevrait les groupes de l'`alice` de graal : le guide ancre les règles sur `@<REALM géré>` ; une règle pour `@<AD>` n'est sûre que si les noms de graal viennent de CET AD (fédération Keycloak ou SCIM) |
| Désactivé mais encore muni d'un ticket | jusqu'à 8 h (ticket d'utilisateur) ; l'annuaire retire ses groupes au rollout suivant |
| Tempête de rollouts (SCIM en masse) | un rendu par minute et par domaine au plus ; garde contre le retrait en masse ; le nouvel essai du relais KKDCP pendant un rollout (2026-11-26) reste |

## Plan de lots

| Lot | Contenu | Taille | Preuve attendue |
|---|---|---|---|
| **DK1** (codé le 2026-12-06, voir la précision) | KDC : pré-création des principaux d'utilisateur (SCIM, `POST /users`, première connexion), révocation à la désactivation et rétablissement (raisons `directory` / `admin`), conflits nommés, test d'image « tous les principaux en `+requires_preauth` », rendu regroupé et rattrapage sur le leader | S | `mvnw verify` + tests (`ManagedKdcSsoUsersTest`, `ScimContextTest`) ; **k3d** : un utilisateur SCIM a son principal AVANT tout `kinit`, premier `graal kinit` sans rollout, `active: false` → 409 `KERBEROS_USER_REVOKED` et AS-REQ refusé, `active: true` → rétabli |
| **DK2** | Annuaire : image `runtime-images/ldap` (`smoke.sh` : anonyme refusé, LDAP clair absent, écriture refusée, même LDIF = même base, `memberOf`), création par graal-api, schéma, numéros figés, comptes de liaison, contrat additif, 501 `kerberos.directory`, `client-config` | M | `smoke.sh` vert ; `mvnw verify`, `TemplateComplianceTest` (PSA restricted) ; **banc k3d** (`dev/smoke/kerberos-k0.sh --etapes annuaire`) : namenode HDFS 3.4.1 kerbérisé sur le realm géré avec `LdapGroupsMapping` → `hdfs groups alice` rend le groupe SCIM ; ACL de groupe appliquée ; groupe retiré → accès refusé après le rollout ; pod d'un autre locataire et pod non marqué : connexion refusée ; 0 lecture ratée pendant un rollout |
| **DK3** | Mots de passe des comptes de service : `password_login`, rendu une fois, rotation | S | test de contexte (absent du `GET`, de la base, du journal ; `no-store`) ; `kinit` par stdin contre la VRAIE image du KDC, ancien `kvno` refusé après rotation |
| **DK4** | Console (section « Annuaire »), MCP en lecture, guide (Hadoop, Ranger, SSSD, `auth_to_local`) | S | typecheck, lint, smoke Playwright de la route (0 erreur de console) + captures ; `contract.test.ts` du MCP (aucune émission) |
| **DK5** | Preuve sur DEV à travers l'API publique (`dev/smoke/dk-dev.sh`, comme `kg2f-dev.sh`) : utilisateur temporaire provisionné par SCIM → entrée LDAP et principal avant connexion, `ldapsearch` et `hdfs groups` depuis un pod marqué de `graal-client360`, désactivation, nettoyage sans reste | S | N/N verts, deux passages ; prod non faite (sync prod par Vincent) |

Ordre : DK1 seul apporte déjà la préparation des accès et la révocation ; DK2 puis DK3 et DK4 ; DK5 clôt. Une preuve
sur k3d ne vaut pas preuve sur dev : rien n'entre au registre des écarts ni dans un appel d'offres avant DK5 (décision 8
de l'ADR 0114).

## Ce qui ferait changer d'avis

- Un client qui exige un annuaire **inscriptible** (changement de mot de passe, connexion Linux par mot de passe sur ses
  hôtes, jonction de postes Windows) : ce n'est plus un domaine alimenté par graal ; on lui recommande FreeIPA ou son AD,
  et graal s'y raccorde (cas 1 de l'ADR 0114).
- Plus de ≈ 3 000 personnes par locataire, ou des changements de périmètre si fréquents que les rollouts gênent : un
  annuaire à état (`back-mdb` sur volume) mis à jour par `ldapmodify` de graal-api, avec un compte d'écriture — autre
  sécurité, autre ADR.
- `LdapGroupsMapping`, `usersync` de Ranger ou SSSD incompatibles au banc avec RFC 2307bis ou `dynlist` : schéma
  RFC 2307 pur (`memberUid` seul), ou glauth.
- Une exigence de révocation plus courte que 8 h : réduire `maxlife` des principaux `:sso` (au prix de `graal kinit`
  plus fréquents).
- Une exigence de liaison sans mot de passe (SASL GSSAPI ou EXTERNAL) : `slapd` avec Cyrus SASL et une keytab
  `ldap/<hôte>`, que `LdapGroupsMapping` ne sait pas utiliser.

## Précision du 2026-12-06 — lot DK1 codé : principaux d'utilisateur créés d'avance, révoqués et rétablis par l'annuaire

Le statut de la fiche ne change pas (« proposée » : c'est Vincent qui l'accepte). DK1 est codé, prouvé en test de
contexte et sur k3d ; rien de DK2 à DK5. Choix faits dans le cadre du §4 et du §6, sans les rouvrir :

| Point | Choix |
|---|---|
| Qui | les fiches `s_iam.user` du locataire qui ont un compte dans son realm (`remote_user_id` = le `sub` de leurs jetons), lues par le pont iam (`UserRepositoryAdapter`, identité de l'ancien appel interne). Un agent, une Application, une identité de job n'ont pas de fiche ; le locataire du realm `admin` n'est jamais suivi. Pas de groupe de périmètre dans DK1 (`scope_group_id` : DK2) |
| Création d'avance | si `sso_users` est vrai, chaque personne ACTIVE sans principal en reçoit un, par les règles de KG2b : le nom figé à son `sub` dans le locataire, sinon `KerberosUserSso.normalise(username)` figé à ce moment ; le plafond de 500 compté sous le verrou du KDC (`createUserPrincipal`). Le chemin `me/certificate` reste : un nouvel arrivant entre deux tours obtient son principal à son premier certificat, que le tour suivant ne recrée pas. Une personne venue par SSO sans fiche (fédération Keycloak jamais connectée) n'est vue qu'après sa première connexion |
| Conflits | premier arrivé = fiche la plus ancienne (`created`, puis id) ; un nom figé à un autre `sub` (même parti) ou tenu par un principal de run ou de service : `name_taken` ; un nom d'utilisateur que `normalise` refuse : `name_invalid` ; le plafond : `limit`. Aucun échec global : la personne n'est pas publiée, nommée UNE fois au journal (id de la fiche et raison, jamais le nom) et lue par l'administrateur (`GET /kerberos/kdc` → `user_sync.issues`, table `s_system.kerberos_user_issue`, remplacée à chaque tour, « depuis » gardé). Son `graal kinit` rend le refus de KG2b (409 `KERBEROS_USER_NAME_TAKEN`, `KERBEROS_USER_LIMIT`, 400 `KERBEROS_USER_NAME_INVALID`). Le 409 global `KERBEROS_DIRECTORY_TOO_LARGE` du §1 n'est PAS utilisé : la fiche le réservait à la mise en marche de l'annuaire (DK2) |
| Révocation | personne verrouillée (`locked` : SCIM `active: false`, verrouillage de la fiche — graal pose aussi `enabled=false` dans Keycloak) ou retirée de graal (SCIM `DELETE /Users`, `DELETE /users`) : principal révoqué, raison `directory` (colonne `retired_reason` de `s_system.kerberos_principal`). Le DELETE de l'administrateur pose `admin` ; le rapprochement quotidien avec Keycloak (KG2c) pose `deleted`. Une révocation d'avant DK1 (raison nulle) se lit `admin`. Lecture admin : `revoked_by` des principaux `?include_retired=true` |
| Rétablissement | une personne de nouveau active : seul un principal révoqué par l'ANNUAIRE est rétabli (même nom, sous le plafond) — par le tour, ou dès son certificat (`me/certificate`) si elle le demande avant le tour. `admin` et `deleted` restent révoqués : seul `POST …/restore` les rétablit. Un `restore` de l'administrateur pour une personne encore verrouillée est défait au tour suivant (la fiche fait foi) |
| Garde contre le retrait en masse | celle de KG2c pour les personnes ABSENTES de graal : au-delà de max(5, 1/5 des principaux d'utilisateur actifs) en un tour, aucun retrait et un avertissement. Un verrouillage est un événement explicite : il passe, même nombreux |
| Rendu regroupé | `ManagedKdcUserReconciliation` porte désormais deux boucles sur le leader : la quotidienne de KG2c et celle de DK1, **toutes les minutes** (`graal.kerberos.kdc.user-sync.interval`, `GRAAL_KERBEROS_USER_SYNC_INTERVAL`, `PT1M` ; `…enabled` / `GRAAL_KERBEROS_USER_SYNC_ENABLED`). Un tour = les lignes d'abord, puis **au plus UN patch du Deployment par KDC** (sous le verrou du patch de KG3), seulement si un principal a changé ou si le patch du tour précédent a été refusé ; aucun appel au cluster sinon. Écart au §6 : pas de marquage « à rendre » à l'événement ni de rattrapage à 15 min — le calcul complet chaque minute coûte, par KDC, trois lectures en base (fiches, principaux, personnes non publiées) et une écriture (`users_synced_at`) ; il couvre les événements perdus et les redémarrages sans état à tenir. Délai de révocation : ≤ 1 tour + le rollout (6-7 s mesurés) |
| Contrat (additif) | `ManagedKdc.user_sync` (`synced_at`, `issues[]` : `user_id`, `name`, `reason`, `since` — jamais le `sub`) et `KerberosPrincipal.revoked_by` (`admin` / `directory` / `deleted`), en lecture seule, absents quand vides. Ni chemin, ni opération, ni schéma nommé de plus |
| Image | `+requires_preauth` sur tout principal de la liste figé par `ManagedKdcImageSettingsTest#everyListedPrincipalRequiresPreauthentication` (lit `graal-kdc.sh` ; seuls les `krbtgt` inter-realms n'en portent pas) et mesuré sur k3d (ci-dessous) |

Preuves :

- `ManagedKdcUserSyncTest` (9 tests, dépôt en mémoire, vrai `ManagedKdcManager`) : trois créations en UN patch, rien
  au second tour ; rien sans `sso_users` ; `name_taken` (deux `sub` qui se rejoignent, nom figé d'une personne partie),
  `name_invalid`, « depuis » gardé ; 501 personnes → 500 créées et la 501e nommée `limit`, un patch, puis une place
  libérée → créée au tour suivant ; verrouillage → `directory`, déverrouillage → rétabli, `admin` et `deleted` jamais
  rétablis ; retrait et retour ; garde (7 absents d'un coup → rien ; 7 verrouillés → 7 révoqués) ; patch refusé rejoué ;
  certificat d'un nouvel arrivant puis tour sans repatch ; rétablissement au certificat ; `plan()` pur.
- `ManagedKdcUserSyncContextTest` (VRAI graal-api : base, Liquibase, SCIM, RBAC ; Keycloak en mémoire, ordonnanceur
  simulé) : `POST /Users` SCIM → principal au tour suivant (un patch), `active: false` → `directory` (lu par l'admin),
  `active: true` → rétabli, DELETE de l'administrateur → `admin` gardé après désactivation et réactivation, conflit nommé
  dans `GET /kerberos/kdc` (sans `sub`), `DELETE /Users` → `directory`.
- **k3d, le 2026-12-06** (`ManagedKdcUserSyncK3dLiveTest`, cluster jetable `graal-kdc-dk1` créé puis supprimé, vrai
  adaptateur sous le Role `graal-scheduler`, VRAIE image `graal-rt-test/kdc:1.21.3`, `ManagedKdcManager` réel, lignes
  en mémoire ; `dev/verrou.sh pile-a 50m -- … GRAAL_TEST_K3D_KDC_TESTS=ManagedKdcUserSyncK3dLiveTest
  dev/smoke/kdc-gere-k3d.sh graal-kdc-dk1`) : vert, 103 s de test (186 s de banc). KDC prêt (PKINIT) en 10 s. AVANT le
  tour, un AS-REQ sans pré-authentification pour `alice`, `bob.martin` (`Bob.Martin`) et `eloise.roux` (`Éloïse.Roux`)
  → « Client … not found in Kerberos database » ; tour (+3) : **un patch**, rollout prêt en 7 s, **34 TGS ok / 0 refusé**
  avec un TGT de run émis avant ; APRÈS le tour et avant tout `kinit` des personnes, le même AS-REQ → « Pre-authentication
  failed: No pkinit_anchors supplied » (le KDC demande la pré-authentification PKINIT : le principal existe, en
  `+requires_preauth`) ; premier certificat par `me/certificate` du vrai gestionnaire : **aucun rollout** (toujours 1
  patch), `kinit -X` → TGT `alice@KDC-PREUVE.GRAAL` puis ticket de service ; deux désactivations dans le même tour (−2) :
  **un patch**, 6 s, **31 ok / 0 refusé** ; AS-REQ PKINIT d'alice avec un certificat VALIDE signé par l'autorité → « Client
  'alice@KDC-PREUVE.GRAAL' not found in Kerberos database » ; réactivation (~2) : un patch, 7 s, **32 ok / 0 refusé**,
  nouveau certificat sans rollout, TGT de nouveau ; 3 patchs pour tout le banc ; démontage sans reste.
- **Mesuré, à savoir** : le TGT d'alice émis AVANT sa désactivation obtient encore un NOUVEAU ticket de service après
  (`kvno` → kvno 1, sortie 0) — MIT ne relit pas le client à un TGS-REQ. La révocation coupe les nouveaux TGT, pas ceux
  déjà émis (8 h au plus, `maxlife` des principaux `:sso`) : c'est la ligne « Désactivé mais encore muni d'un ticket » de
  la section Sécurité, désormais mesurée.

Risque aggravé, **corrigé par la revue du même jour (un `proxyId` par utilisateur : voir « Précision du 2026-12-06 (revue) »)** : avant DK1, le relais KKDCP (risque accepté le 2026-11-11, ADR 0114) ne laissait
énumérer que les personnes qui avaient déjà fait `graal kinit` ; avec DK1, **toutes les personnes actives du locataire**
ont un principal dès que `sso_users` est vrai, donc leurs noms (tirés de leur adresse de courriel, `bob-acme.fr`)
s'énumèrent par qui détient le `proxyId` (dans le `krb5.conf` de chaque utilisateur, révoqué compris). Parades possibles :
la rotation du `proxyId` (non faite), le groupe de périmètre de DK2. Revue `security-reviewer` du diff : non lancée depuis
la session de DK1 (pas d'outil d'agent dans ce contexte) — à faire.

Non vérifié pour DK1 : dev et prod ; le chemin complet par l'API avec un VRAI Keycloak (le banc k3d utilise le vrai
gestionnaire et le vrai KDC, mais ses lignes en mémoire et ses personnes simulées ; le test de contexte, la vraie base et
le vrai SCIM, mais un ordonnanceur simulé) ; un vrai Entra ; une désactivation faite DIRECTEMENT dans la console Keycloak
(hors graal : la fiche n'est pas verrouillée, le principal reste jusqu'au rapprochement quotidien s'il est supprimé — la
personne ne peut de toute façon plus obtenir de jeton, donc de certificat) ; la console (l'écran n'affiche ni
`user_sync` ni `revoked_by`, DK4) ; la durée d'un tour pour 500 personnes en base réelle.

## Précision du 2026-12-06 (revue) — revue sécurité de DK1 : correctifs avant toute mise en prod

Le statut ne change pas. DK1 est sur dev seulement (#1031) ; une revue sécurité du diff a trouvé un bloquant et cinq
majeurs, corrigés par la branche `fix/dk1-revue` AVANT toute mise en prod de DK1. Ce qui précède reste vrai sauf les
lignes reprises ici.

| # | Constat | Correctif |
|---|---|---|
| 1 (bloquant) | Le `DELETE` de l'administrateur d'un principal DÉJÀ révoqué par l'annuaire ne faisait rien (`and not retired`, et la route le cherchait parmi les actifs : 404) : au déverrouillage, le tour le rétablissait, contre le contrat (`revoked_by: admin` … « only POST …/restore puts it back ») | `deletePrincipal` le trouve (`findPrincipalIncludingRetired`), la mise à jour n'exige plus `not retired` et pose `admin` — sauf `deleted`, qui reste `deleted` ; aucun patch (déjà hors du KDC). Une révocation `directory` suivie du DELETE de l'administrateur n'est plus défaite que par `POST …/restore` |
| 2 | Le nom du principal créé d'avance venait de `s_iam.user.username` (modifiable localement par un PATCH), pas du compte Keycloak que portent les jetons | Le nom est celui du compte KEYCLOAK du realm du locataire (`KerberosUserDirectoryAdapter#accounts`, `users/<sub>` de l'API d'administration, lu pour les SEULES personnes qu'un tour doit créer). KG2b ne retombe plus sur la fiche quand le jeton n'a pas de `preferred_username` (400 `KERBEROS_USER_NAME_INVALID`). Noms réservés étendus (`KerberosUserSso.RESERVED` : comptes Unix — `root`, `admin`, `nobody`… —, comptes de service de l'écosystème Hadoop — `hdfs`, `yarn`, `mapred`, `hive`, `spark`, `trino`, `kafka`, `zookeeper`, `postgres`, `hbase`, `impala`, `livy`, `oozie`, `ranger`, `knox`, `http`, `nn`, `dn`… —, `run`, `host`, `ldap`…) → `name_invalid` ; un nom égal à la partie avant le « / » d'un principal de run ou de service EXISTANT du KDC (règle `auth_to_local` DEFAULT : `etl/hôte@REALM` → utilisateur `etl`) → `name_taken` (`nameShadowsAServicePrincipal`, insensible à la casse), et réciproquement un principal de service ne prend pas le nom d'une personne du KDC (409 `KERBEROS_KDC_INVALID`) |
| 3 | « Patch raté » tenu en mémoire seulement : un patch raté puis un changement de leader laissait le KDC servir un révoqué sans alerte | Colonne additive `s_system.kerberos_kdc.principals_pending_since` (changelog `job-updates-2026-12-06-kerberos-dk1-revue`) : posée par un tour dont les lignes ont changé AVANT son patch (un leader qui s'arrête là est couvert) et par TOUT patch refusé (route de l'administrateur comprise) ; lue par chaque tour de chaque leader, qui repousse la liste ; effacée après un patch réussi jusqu'à l'instant pris AVANT la lecture de la liste (une marque plus récente, pour un changement que ce patch ne porte peut-être pas, reste). Journal : INFO, puis WARN « un principal révoqué peut encore y être servi » au 3e patch refusé de suite |
| 4 | Un patch bloqué arrêtait le tour de tous les locataires ; `limit` retenté à chaque tour ; problèmes effacés puis réinsérés | Chaque KDC borné à `graal.kerberos.kdc.user-sync.kdc-timeout` (`GRAAL_KERBEROS_USER_SYNC_KDC_TIMEOUT`, PT30S), sa liste restant « à pousser » ; une personne déjà `limit` n'est plus essayée (ni Keycloak ni verrou) tant que le KDC sert 500 utilisateurs ; `replaceUserIssues` en diff (une ligne inchangée n'est pas réécrite). Le groupe de périmètre reste une décision de Vincent pour DK2 |
| 5 | Énumération par le relais KKDCP (le risque aggravé ci-dessus) | Un `proxyId` PAR UTILISATEUR, renouvelé à chaque révocation et rétablissement ; un AS-REQ doit nommer le principal de ce `proxyId` (`cname` lu dans le DER), sinon le même 404 ; l'ancien `proxyId` du KDC ne relaie plus que des TGS-REQ. Détail : [ADR 0114](0114-kerberos-le-kdc-du-client-ou-un-kdc-gere-par-client.md), « Précision du 2026-12-06 — un `proxyId` du relais KKDCP par utilisateur » |
| 6 | Mineurs | `deleted` l'emporte sur `directory` (une personne désactivée dans graal puis supprimée de Keycloak n'est jamais rétablie par sa réactivation ; le rapprochement quotidien relit aussi les principaux révoqués `directory`) ; deux fiches d'un même `sub` regroupées (une verrouillée suffit ; l'id est celui de la plus ancienne) ; le compte d'un administrateur de la PLATEFORME dans le realm du locataire (lien à l'IdP `admin`, broker de `TenantBasedReactiveAuthenticationManagerResolver`) et un compte désactivé dans Keycloak ne reçoivent jamais de principal d'avance — dans le chemin ordinaire un tel administrateur n'a d'ailleurs pas de fiche dans le locataire (la sienne est celle du locataire de la plateforme), la doc de `Person` le dit ; journaux : classe de l'exception seule (`ManagedKdcUserReconciliation`), conflits nouveaux résumés par raison avec leur nombre, une ligne par KDC ; `me/certificate` RELIT les fiches juste avant de rétablir un principal `directory` (un jeton antérieur au verrou → 409 `KERBEROS_USER_REVOKED`) |
| — | **Non fait, documenté** | Un compte désactivé DIRECTEMENT dans la console Keycloak (hors graal : la fiche n'est pas verrouillée) n'est pas révoqué par DK1 : la personne ne peut plus obtenir de jeton, donc de certificat, et un TGT déjà émis vit jusqu'à sa fin ; supprimé, le rapprochement quotidien le révoque (`deleted`). Lire `enabled` au rapprochement quotidien aurait exigé une quatrième raison (sinon le tour de la minute, qui voit la fiche active, le rétablirait) : écarté de ce correctif |

**Constat sur DEV (graal-api f08e349c, 2026-12-06 19:38 et 19:39 UTC)** — deux « utilisateurs non synchronisés ce tour-ci
(DataAccessResourceFailureException) » pendant les preuves kg2f/k2/kg3. Journal de PostgreSQL :
`ERROR 55P03 canceling statement due to lock timeout … update s_system.kerberos_kdc set users_synced_at`, en attente
d'un `ShareLock` tenu par une transaction de l'AUTRE réplique ; à ces instants cette réplique lançait un run à connexion
`kerberos_managed` (`POST /jobs/{id}/runs`, 12,8 s et 10,0 s). Cause : `ManagedKdcManager#patch` (appelé par
`runIdentity → served`) mettait à jour `kerberos_kdc.updated` (`touchKdc`) DANS la transaction du lancement du run, qui
garde le verrou de la ligne jusqu'à son commit. Correctif : `touchKdc` retiré de `patch()` (`updated` = un changement du
KDC lui-même, `sso_users`, plus de sa liste) ; un échec transitoire (55P03, 57014, 40001, 40P01, 53300, classe 08, délai
du tour, 503 d'un verrou de KDC) n'est plus qu'un INFO jusqu'au 3e tour de suite ; un KDC supprimé pendant son tour est
sauté sans un mot (et rien n'est écrit derrière lui : `kerberos_user_issue` inséré sous `where exists`). Le verrou
consultatif du patch reste tenu par la transaction d'un lancement (KG3, inchangé) : un tour qui tombe dessus attend
`lock_timeout` (5 s), sa liste reste « à pousser », le tour suivant la pousse.

**Durée des tickets (b)** — `graal.kerberos.kdc.user-max-life` (`GRAAL_KERBEROS_KDC_USER_MAX_LIFE`, **PT8H inchangé**)
→ `GRAAL_KDC_USER_MAXLIFE` du Deployment (posée seulement si elle diffère de 8 h : aucun rollout à la montée de version)
→ `-maxlife` des seuls principaux `:sso` de l'image. De 5 min à 10 h en minutes entières, sinon graal-api et l'image
refusent de démarrer. **Recommandation : 1 h** (au prix d'un `graal kinit` par heure), parce que la mesure ci-dessous
fait de `maxlife` le vrai délai d'une révocation. Image : `runtime-images/kdc/graal-kdc.sh` ; `smoke.sh` 32/32 sur
l'image locale (défaut 8 h ; `1h` appliquée à `alice`, pas à `run/p1` ; `11h`, `4m`, `90s`, `0h`, `abc` refusées).

**Mesuré, MIT 1.21.3 (k3d, 2026-12-06)** — TGT `alice@KDC-PREUVE.GRAAL` obtenu par PKINIT, puis alice désactivée, tour,
rollout terminé (6-7 s) : le NOUVEAU pod, dont la base n'a plus alice, **délivre** un ticket d'un service qu'elle n'avait
jamais demandé (`kvno run/<projet>` → `kvno = 1`, sortie 0 ; journal du KDC : `TGS_REQ … ISSUE … alice@KDC-PREUVE.GRAAL for
run/…@KDC-PREUVE.GRAAL`). MIT ne vérifie pas l'existence du client à un TGS-REQ : seule la clé du `krbtgt`, inchangée,
compte. La révocation coupe les nouveaux TGT (AS-REQ PKINIT avec un certificat VALIDE : « Client … not found in Kerberos
database »), pas les TGT déjà émis, qui servent jusqu'à leur fin — d'où la recommandation d'une heure.

Preuves de la revue :

- `ManagedKdcUserSyncTest` (19 tests, 10 nouveaux : DELETE de l'administrateur d'un révoqué `directory` jamais défait ni
  par le tour ni par le certificat, `deleted` gardé ; `deleted` l'emporte sur `directory` ; nom du compte Keycloak et non
  de la fiche, noms réservés, partie avant le « / » d'un service, service refusé au nom d'une personne ; broker `admin` et
  compte désactivé jamais créés, fiches regroupées par `sub` ; patch refusé trois fois puis NOUVEAU leader (même dépôt,
  mémoire vide) → poussé, marque effacée ; patch bloqué d'un KDC → l'autre locataire servi en < 5 s, poussé au tour
  suivant ; `limit` non retenté tant que le KDC est plein ; KDC supprimé pendant son tour → sauté, rien derrière lui ;
  échecs transitoires reconnus ; certificat d'un jeton antérieur au verrou → 409 ; `client-config` rend le `proxyId` de
  l'utilisateur, renouvelé) ; `ManagedKdcUserProxyTest` (7) ; `ManagedKdcTemplateComplianceTest#userMaxLife`.
- `ManagedKdcUserSyncContextTest#reviewOfDk1OnTheRealDatabase` (VRAI graal-api, vraie base, SCIM) : `DELETE` d'un révoqué
  `directory` → 204 et `admin`, gardé après réactivation, `restore` seul ; `proxy_id` renouvelé (révocation,
  rétablissement), l'ancien → 404 par la vraie route ; patch refusé → `principals_pending_since` posé en base, poussé et
  effacé au tour suivant ; ligne d'un conflit non réécrite d'un tour à l'autre (même `ctid`).
- **k3d, le 2026-12-06** (`ManagedKdcUserSyncK3dLiveTest` étendu, cluster JETABLE `graal-kdc-dk1r` créé puis supprimé,
  NOUVELLE image locale `graal-rt-test/kdc:dk1r`, `dev/verrou.sh pile-a … dev/smoke/kdc-gere-k3d.sh`) : vert, 224 s de
  banc, 5 patchs du Deployment en tout, **0 TGS refusé** pendant chacun (32, 33, 30, 32, 29 ok). Ajouts : par le `proxyId`
  d'alice et le relais de graal-api (TCP réel, port-forward vers le pod), son AS-REQ atteint le VRAI KDC (KRB-ERROR 25,
  PREAUTH_REQUIRED) ; l'AS-REQ de `bob.martin`, `eloise.roux` ou d'un inconnu par ce `proxyId` → 404, alors que le même
  AS-REQ envoyé directement au KDC distingue `bob.martin` (25) d'un inconnu (6) : l'oracle fermé ; alice désactivée →
  son ancien `proxyId` et le renouvelé → 404 ; `DELETE` de l'administrateur de sa ligne déjà révoquée → `admin`,
  déverrouillée : aucun patch, AS-REQ PKINIT toujours refusé ; bob verrouillé, patch REFUSÉ → le KDC le sert ENCORE
  (« pre-authentication »), marque posée ; NOUVEAU leader → la liste est poussée, bob « not found », marque effacée.

Non vérifié : dev et prod (aucune image de cette branche n'y est), `dev/smoke/kg2f-dev.sh` étendu non rejoué, un vrai
Keycloak pour `accounts` (le banc k3d et le test de contexte simulent l'annuaire), la durée d'un tour pour 500 personnes
en base réelle, l'image du KDC publiée par la CI. Revue `security-reviewer` du correctif : non lancée (pas d'outil d'agent
dans cette session).

## Précision du 2026-12-07 — seconde revue de DK1 (#1034) : durée des tickets, horloge de la base, nom non choisi

Revue sécurité de #1034, rien de bloquant, branche `fix/dk1-revue-2`, avant toute mise en prod de DK1. Les points du
relais (ancien `proxyId` du KDC, FAST, ordre du contrôle du nom) sont dans l'[ADR 0114](0114-kerberos-le-kdc-du-client-ou-un-kdc-gere-par-client.md),
« Précision du 2026-12-07 ».

| # | Constat | Correctif |
|---|---|---|
| 3 | `GRAAL_KERBEROS_KDC_USER_MAX_LIFE` valait 8 h par défaut, alors qu'un TGT émis vaut jusqu'à sa fin (MIT ne relit pas le client à un TGS-REQ, mesuré le 2026-12-06) : une révocation mettait jusqu'à 8 h à mordre | **Défaut `PT1H`** (`application.yml`, `KubernetesManagedKdcSchedulerAdapter#setUserMaxLife`). `GRAAL_KDC_USER_MAXLIFE=60m` est donc posé sur chaque KDC au premier patch qui suit la montée de version (premier `graal kinit` ou run `kerberos_managed` : `served` patche puis attend, ≤ 60 s ; ou un tour qui change sa liste) — un rollout sans coupure (RollingUpdate 0/1 de KG1). **Effet utilisateur** : un TGT d'une heure ; `graal kinit` refait le PKINIT ; la session de la CLI (30 min d'inactivité, 8 h au plus) aura en général expiré entre deux, `graal kinit` demande alors `graal login` (device flow, approuvé dans la session SSO du navigateur). `web/apps/cli/CLAUDE.md` mis à jour. Un TGT de 8 h déjà émis vit jusqu'à sa fin |
| 4 | `principals_pending_since` était posé et effacé avec l'heure de la RÉPLIQUE : une réplique en retard de quelques secondes effaçait une marque posée après la lecture de la liste par son patch | La marque (`markPrincipalsPending`, `clock_timestamp()` de PostgreSQL) et l'horizon d'un patch (`databaseNow()`, lu avant que le patch lise la liste) viennent de la MÊME horloge, celle de PostgreSQL ; plus aucune heure de réplique dans ce mécanisme |
| 6 | Le nom d'un compte d'un realm de locataire était ÉDITABLE au premier passage par un fournisseur d'identité (« Review Profile » du flux `first broker login`) : Keycloak 26 décide l'édition du nom en contexte `IDP_REVIEW` par `registrationEmailAsUsername` seul, pas par `editUsernameAllowed` (faux par défaut, il ne couvre que la console du compte). **Mesuré sur Keycloak 26.7.4** (`KeycloakFederationLiveTest#theUsernameIsNotChosenAtTheFirstBrokerLogin`) : une personne venue d'un IdP SAML choisit `usurpe-carol` et le compte porte ce nom — or c'est le nom de son principal Kerberos (KG2b, DK1), donc par `auth_to_local` DEFAULT un compte LOCAL Hadoop : elle pouvait prendre le nom d'une personne pas encore arrivée dans Keycloak (un compte existant, lui, déclenche le flux de liaison) | `UsernameNotEditable` : la permission d'ÉDITION de l'attribut `username` du profil utilisateur déclaratif est réservée à `admin` (Keycloak l'ajoute aux conditions du nom intégré : lecture seule en `IDP_REVIEW`, `ACCOUNT`, `UPDATE_PROFILE` ; l'API d'administration de graal-api et du SCIM crée toujours un compte sous le nom qu'elle choisit — la renommer était déjà refusé, `editUsernameAllowed` faux, mesuré, inchangé). Posée à la création du realm (`KeycloakTenantIdentityAdapter#createTenant`) et rapprochée sur les realms EXISTANTS par le tour du leader de `CliClientSync` (10 min, même avec `keycloak.cli-client-id` vide). Le nom pris est celui que donne le fournisseur d'identité. **Non corrigé rétroactivement** : un compte déjà créé sous un nom choisi garde ce nom (à relire par l'administrateur du locataire : `GET /users`, origine IdP) |

Preuves : `KeycloakFederationLiveTest#theUsernameIsNotChosenAtTheFirstBrokerLogin` (vrai Keycloak 26.7.4 : le trou
mesuré avant le correctif, puis `dave` garde son nom malgré `usurpe-dave` posté (formulaire rendu de nouveau, `error-user-attribute-read-only`), l'administration crée toujours `erin.admin`, renommer refusé avant comme après,
`ensure` idempotent) ; `ManagedKdcUserSyncContextTest#formerKdcProxyIdDeadlineOnTheRealDatabase` (marque et horizon à
l'horloge de PostgreSQL) ; `ManagedKdcTemplateComplianceTest#userMaxLife` inchangé (la variable suit le réglage).
Non vérifié : dev et prod, un vrai Entra (son `preferred_username`, l'UPN, devient le nom), le rollout de chaque KDC à la
montée de version sur un vrai cluster.

## Non vérifié

Rien de cette fiche n'est codé ni joué au 2026-12-04 (DK1 : voir la précision du 2026-12-06 ci-dessus). En particulier : OpenLDAP 2.6 d'Alpine 3.21 non-root avec
`back-mdb` sur un `emptyDir` en mémoire et un rootfs en lecture seule ; le temps de `slapadd` pour 500 personnes ; la
mémoire réelle du pod ; l'émulation de `memberOf` par `dynlist` sur des groupes statiques ; les noms exacts des clés de
`LdapGroupsMapping` en mode POSIX (à relire dans `core-default.xml` de Hadoop 3.4.1) ; l'`usersync` de Ranger sur
`member` et SSSD en `rfc2307bis` ; la confiance du JDK et de SSSD dans l'autorité dérivée ; la vitesse du rendu regroupé
sous un provisionnement SCIM en masse ; un vrai Microsoft Entra en SCIM (ADR 0121) ; la chaîne AD → Keycloak → graal →
KDC avec le VRAI graal-api (le banc K7 utilise un faux) ; un Windows Server.
