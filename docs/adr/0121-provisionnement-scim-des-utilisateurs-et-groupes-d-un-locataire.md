# ADR 0121 — Provisionnement SCIM des utilisateurs et des groupes d'un locataire

**Date** : 2026-11-16 · **Statut** : proposée · **Portée** : backend (IAM, sécurité), console (fournisseurs
d'identité, membres d'un projet), contrat (additif) ·
**Complète** : F8.8 (fournisseurs d'identité d'un locataire, `IdentityProviderTypes`), la fédération
« administrateur plateforme » d'un realm de locataire (2026-11-02).

## Contexte

Demande de Vincent du 2026-11-16 : **donner un rôle sur un projet à un collaborateur AVANT sa première connexion**, depuis
la console, et que les personnes arrivent **par SCIM** depuis l'annuaire du client (Microsoft Entra d'abord).

Ce qui existe : un locataire a son realm Keycloak et ses fournisseurs d'identité (`POST /identity-providers`, types
`oidc`, `saml`, `ldap`, sociaux dont `microsoft`). Un utilisateur graal (`s_iam.user`) n'existe qu'après sa **première
connexion** (`UserManager#findUserByRemoteUserId` → `getAlternate` : importé de Keycloak, `origin = sso`). Le formulaire
« Projet › Membres › Ajouter » (`GrantForm`, `POST /assignments`) ne propose donc que des personnes déjà venues. Les
groupes graal (`s_iam.group`, `group_member`) reçoivent des rôles comme un utilisateur.

Mesuré en prod le 2026-11-15 (locataire `exemple`, projet `client360`) : aucun moyen de préparer l'accès de huit
personnes ; contournement par un script d'exploitation (compte Keycloak créé et **lié** à l'IdP `microsoft` par l'oid
Entra, import par `GET /remote/users/{id}`, puis `POST /assignments`). Ce script prouve le mécanisme ; cet ADR le met
dans le produit.

Deuxième constat : le lead d'un projet (Project Owner, `/project/*` donc `/project/grant`) ne peut pas utiliser le
formulaire : la liste des personnes (`GET /users`) et des groupes exige `/user/read` sur le locataire, qui vient avec
**Tenant Member** — lequel donne aussi la lecture de tout le locataire (jobs, secrets, entrepôts…).

## Décision

1. **Un serveur SCIM 2.0 par locataire** (RFC 7643/7644, profil que Microsoft Entra utilise), sous
   `/api/v1/scim/v2/{tenantId}/` : `Users` (GET liste avec `filter`, `startIndex`, `count` ; GET, POST, PUT, PATCH,
   DELETE par id), `Groups` (idem), `ServiceProviderConfig`, `ResourceTypes`, `Schemas`. Médias
   `application/scim+json` (et `application/json`, accepté en entrée). Erreurs au format SCIM
   (`urn:ietf:params:scim:api:messages:2.0:Error`, `status`, `scimType`, `detail`).
   - **Hors du schéma de sécurité JWT**, comme le webhook d'un déclencheur : la route est publique dans la chaîne
     (`PUBLIC_MATCHER` et `TOKEN_PASSTHROUGH_MATCHER`), et c'est le handler qui exige
     `Authorization: Bearer <jeton SCIM du locataire>`. Tout refus (locataire inconnu, SCIM non armé, jeton absent ou
     faux) rend le **même 401** SCIM, en temps constant. Corps borné (1 Mio), `count` borné (100 par page).
   - Coupé par drapeau (`graal.iam.scim.enabled`, vrai par défaut) : **501 `feature_disabled`** (contrat de coupure).
2. **Le jeton SCIM d'un locataire** : aléatoire (256 bits), préfixé `graal_scim_`, montré **une seule fois** à sa
   création ; seule son empreinte SHA-256 est gardée (`s_iam.scim_configuration`, une ligne par locataire : empreinte,
   quatre derniers caractères, IdP de liaison, dates de création, de rotation et de dernier usage). Administration par
   le Tenant Administrator (`/tenant/admin`) : `GET /scim/configuration`, `PUT /scim/configuration` (IdP de liaison),
   `POST /scim/configuration/token` (crée ou fait tourner : l'ancien cesse aussitôt), `DELETE /scim/configuration`
   (désarme : plus aucun jeton accepté ; les comptes provisionnés restent).
3. **Un utilisateur SCIM est un vrai compte du locataire, prêt avant sa connexion** :
   - compte Keycloak du realm, **sans mot de passe**, `emailVerified`, et — si un IdP de liaison est choisi —
     **lien fédéré** `(alias de l'IdP, externalId)`. Pour l'IdP `microsoft`, l'identité que Keycloak reçoit de Graph
     (`/v1.0/me`, champ `id`) est l'**objectId** Entra : l'`externalId` SCIM doit le porter (mappage Entra
     `objectId → externalId`, documenté dans la console). La première connexion ouvre alors CE compte, sans étape de
     liaison ;
   - fiche graal `s_iam.user` créée aussitôt, `origin = scim`, `externalId` dans `metadata` ;
   - **adoption** : un `POST /Users` dont le `userName` ou l'adresse correspond à un compte existant du locataire
     (venu par SSO ou préparé à la main) l'adopte au lieu d'un doublon — sauf s'il est déjà lié à une AUTRE identité
     de l'IdP de liaison (409 `uniqueness`) ;
   - `active: false` → compte Keycloak désactivé et fiche `locked` ; `DELETE` → compte supprimé, ses affectations
     de rôle oubliées (`forgetPrincipal`).
4. **Un groupe SCIM est un groupe graal géré par l'annuaire** : `metadata.origin = scim`, `externalId` gardé ; ses
   membres sont posés par SCIM (`PATCH` `add`/`remove`/`replace` de `members`, formes d'Entra comprises :
   opérations en majuscules, `members[value eq "…"]`). Il reçoit des rôles comme tout groupe. Il est **en lecture
   seule** hors SCIM : renommer, supprimer, ajouter ou retirer un membre par l'API graal rend 409
   `GROUP_MANAGED_BY_SCIM`. Un nom déjà pris par un groupe interne → 409 `uniqueness` (pas d'adoption de groupe).
5. **Le lead d'un projet lit l'annuaire, pas le locataire** : `GET /users` et `GET /groups` (fiches anonymisées
   comme aujourd'hui) sont ouverts à qui détient `/project/grant` sur **au moins un** projet du locataire, en plus de
   `/user/read` / `/group/read`. Aucun autre droit ne change. Le formulaire « Projet › Membres › Ajouter » devient
   donc utilisable par un Project Owner.
6. **Console** : section « Provisionnement SCIM » dans « Fournisseurs d'identité » (URL du locataire, jeton montré une
   fois avec copie, rotation, désarmement, IdP de liaison, dernier usage, consigne de mappage Entra) ; badge « SCIM »
   sur les membres et les groupes provisionnés ; groupe SCIM en lecture seule ; « Ajouter un membre » d'un projet
   propose personnes et groupes, y compris ceux qui ne se sont jamais connectés.
7. **Audit** : chaque écriture SCIM est une action d'audit du locataire, acteur `scim`.

## Conséquences

- Un locataire branche Entra (ou tout client SCIM) : application d'entreprise, provisionnement automatique, URL
  `https://<console>/api/v1/scim/v2/<tenantId>`, jeton secret ; portée « utilisateurs et groupes affectés ».
- Une personne retirée de l'annuaire est désactivée (Entra envoie `active: false`) puis supprimée.
- Un compte préparé reste sans mot de passe : il ne s'ouvre QUE par l'IdP lié.
- Le formulaire de partage d'un Project Owner montre les noms et adresses du locataire : c'est l'annuaire, déjà
  visible de tout Tenant Member ; rien d'autre du locataire ne s'ouvre.

## Rejeté

- **Créer la fiche graal à la première connexion seulement** (l'état actuel) : interdit de préparer un accès.
- **Liaison par adresse à la première connexion** (flux Keycloak « Automatically set existing user ») : dépend d'un
  attribut modifiable et d'un flux d'authentification modifié hors de graal ; l'oid est stable.
- **Donner Tenant Member au lead** : ouvre la lecture de tout le locataire pour un besoin d'annuaire.
- **Jeton SCIM = jeton OIDC d'une identité machine** : Entra n'envoie qu'un jeton porteur long, pas de flux OAuth.

## Mise en œuvre backend (2026-11-16, branche `feat/scim-locataire`)

Contrat additif (`merged.yaml`, tag `scim`) : 4 opérations d'administration (`getScimConfiguration`,
`updateScimConfiguration`, `deleteScimConfiguration`, `rotateScimToken`) et 15 opérations publiques (`security: []`) du
serveur SCIM ; 14 schémas `Scim*` ; `SCIM` ajouté aux énumérations `AuditPrincipalType` et `AuditActor` (§7). Table
`s_iam.scim_configuration` (changeset `iam-updates-1.12-scim`, le `1.11` était pris). Drapeau `graal.iam.scim.enabled`
(`IdentityModule.IamScim`). Précisions apportées en écrivant le code, que l'ADR ne tranchait pas :

- **L'API d'administration de Keycloak 26.7 laisse lier une identité déjà liée à un AUTRE compte** (seule l'unicité
  compte × fournisseur est tenue ; mesuré contre un vrai Keycloak). L'adaptateur cherche d'abord le titulaire par
  `idpAlias`/`idpUserId` et refuse (`FEDERATED_IDENTITY_TAKEN` → 409 `uniqueness`) : deux comptes pour une même personne
  rendraient sa connexion ambiguë.
- **Une mise à jour de profil ne réactive plus un compte** : `updateUser` posait `enabled: true` à chaque appel, si bien
  qu'une retouche de fiche dans graal aurait rouvert un compte désactivé par l'annuaire.
- **Un compte verrouillé ne s'adopte pas** (409 `uniqueness`) : c'est l'administrateur d'une souscription, que l'API
  graal refuse de supprimer ; l'annuaire ne doit pas pouvoir l'adopter puis le supprimer.
- `GET /Users` liste TOUS les utilisateurs du locataire (Entra rapproche un compte existant par `userName` avant de le
  créer ; `userName eq` compare aussi l'adresse) ; un `PATCH`/`PUT` sur un compte non provisionné l'adopte de même (lien
  et `origin = scim`). `GET /Groups` ne montre que les groupes SCIM : un groupe interne n'est ni lisible, ni modifiable,
  ni supprimable par SCIM.
- `active: true` sur une adoption ne déverrouille pas une fiche ; sur un compte provisionné désactivé, il le réactive
  et le déverrouille.
- Attributs que graal ne garde pas (titre, téléphones, adresses, extension entreprise) : ignorés, pas refusés (sinon
  tout le cycle d'Entra échoue). Filtres : une seule comparaison `eq` ; tout autre filtre est refusé en 400
  `invalidFilter`. Les points de découverte exigent aussi le jeton.
- Marques posées : `User.origin = scim`, `metadata.external_id`, `metadata.scim_user_name`, `metadata.scim_active`,
  `metadata.scim_display_name` ; groupe : `metadata.origin = scim`, `metadata.external_id`. L'API graal retire
  `metadata.origin = scim` d'un groupe qu'elle crée ou modifie (seul le serveur SCIM la pose).
- Audit : `principal_type` et `actor` valent `SCIM`, `principal_name` vaut `scim` (le handler note l'acteur APRÈS la
  vérification du jeton, `AuditTrail.markActor` ; la chaîne de sécurité laisse ces requêtes anonymes).
- La configuration SCIM part avec le locataire (`TenantDataPurge`) : un identifiant réutilisé n'hérite d'aucun jeton.

## Preuves (2026-11-16)

- `ScimContextTest` (vrai contexte, PostgreSQL Testcontainers, Keycloak simulé par le port) : 401 identique sur 10 refus
  (sans jeton, jeton faux ou tronqué, JWT du locataire, jeton mal formé, `Basic`, locataire inconnu, SCIM non armé chez B,
  découverte sans jeton), seule l'empreinte en base ; administration sous `/tenant/admin` seul, rotation (l'ancien
  refusé), désarmement, IdP inconnu ou LDAP refusé ; test de connexion d'Entra ; cycle complet d'un utilisateur aux
  formes d'Entra (booléen en chaîne, `Replace`, sans `path`, `emails[type eq "work"].value`, extension ignorée), ses
  affectations oubliées et la ligne d'audit `SCIM` ; adoption (en base, depuis le seul realm), refus d'un compte lié à
  une autre identité, d'un compte verrouillé, d'une identité déjà liée ; groupes (membres add/remove/replace,
  `members[value eq …]`, membre inconnu 400, nom pris 409, groupe interne invisible) et 409 `GROUP_MANAGED_BY_SCIM` sur
  les quatre écritures de l'API graal ; 413 et 400 `invalidSyntax`.
- `ScimCutContextTest` et la ligne `graal.iam.scim.enabled` de `flags/drapeaux.tsv` : coupé, 501 `feature_disabled`
  sur l'administration et sur le serveur public, avec ou sans jeton.
- `DirectoryReadContextTest#aProjectLeadReadsTheDirectory` (§5) : un Project Owner sans Tenant Member lit `/users`,
  `/groups`, `/groups/{id}`, directement ou par un groupe ; la fiche d'un autre reste fermée ; un Project Contributor
  non.
- `KeycloakScimProvisioningLiveTest` (Keycloak 26.7.4 réel, Docker) : un compte provisionné SANS mot de passe et lié à
  `(entra, identité)` est celui qu'ouvre la PREMIÈRE connexion par le courtier OIDC (le `sub` du jeton est l'identifiant
  du compte provisionné, aucun second compte) ; désactivé, il ne se connecte plus, et une mise à jour du profil ne le
  réactive pas ; une identité ne se lie qu'à un compte.

- Les 8 écritures publiques du serveur SCIM sont déclarées dans `rbac/ecritures-sans-droit.tsv` (401 à un JWT sans
  affectation, comme le webhook d'un déclencheur) ; `flags/drapeaux.tsv`, `inventory/bean-definitions.txt`,
  `contract/creations-201.tsv` et la référence des sommes Liquibase (381 changesets) sont mis à jour.
- `./mvnw -T1C verify` sur le poste (2026-11-16) : suite ordinaire 3 649 tests, 3 rouges, tous de
  `HttpConnectionProbeOAuthTest`, qui échoue À L'IDENTIQUE sur un worktree d'`origin/main` sur ce poste (adresse IPv4
  du poste injoignable) ; gardes (`-Dgroups=garde`) 500 tests, 0 rouge.

## Mise en œuvre console (2026-11-16, même branche)

- **Section « Provisionnement SCIM »** sous la liste des fournisseurs d'identité (`features/access/scim/`), gardée par
  `Can` sur `/tenant/admin` : sans ce droit elle n'existe pas et `GET /scim/configuration` n'est pas demandé ; un 403
  malgré tout est dit en une ligne, un 501 `feature_disabled` dit « désactivé sur cette installation ». État (armé /
  non armé), URL du locataire à copier (`url` du serveur, sinon origine de la console + `path` : même hôte, ADR 0006),
  quatre derniers caractères et date de rotation, dernier usage, IdP de liaison (les fournisseurs du locataire SAUF
  LDAP / Active Directory ; « Aucun » avertit qu'un compte provisionné ne s'ouvre alors par aucune connexion), consigne
  Entra en cinq étapes (application hors galerie, mode automatique, URL + jeton secret, `objectId → externalId`,
  étendue « utilisateurs et groupes affectés »).
- **Le jeton** n'est montré qu'une fois, dans l'état LOCAL de la section (`SecretOnce` partagé avec les jetons d'agent) :
  la mutation ne rend que la `configuration`, rien du jeton n'entre dans le cache (prouvé par
  `scim-section.test.tsx`). Premier jeton sans confirmation ; rotation et désarmement confirmés.
- **Marques** : badge « SCIM » (`origin = scim` d'un utilisateur, `metadata.origin = scim` d'un groupe) dans les listes
  et les détails ; `metadata.external_id` montré au détail d'un membre. Un groupe SCIM n'offre pas la suppression (seule
  écriture de groupe que la console expose) et le dit ; un 409 `GROUP_MANAGED_BY_SCIM` est traduit
  (`delete-messages.ts`). Audit : acteur et type de principal `SCIM` (« Annuaire (SCIM) »).
- **§5** : `GrantForm` ne conditionne `GET /users` / `GET /groups` à aucun droit (preuve : `scim-marks.test.tsx`) ;
  rien à changer côté console.

## Non vérifié

- Un vrai Microsoft Entra : le dialecte est celui documenté par Microsoft et reproduit par les tests ; aucun cycle de
  provisionnement réel n'a tourné contre graal. Le courtier `microsoft` (Graph `/v1.0/me`, champ `id` = objectId) est
  remplacé dans la preuve live par un courtier OIDC dont le `sub` joue l'objectId ; le mécanisme `microsoft` lui-même
  est celui du script d'exploitation du 2026-11-15.
- La console (§6) contre le VRAI graal-api : seuls les mocks MSW (`scim-handlers.ts`, validés contre le contrat) et
  les tests de la console l'ont exercée. Le contrat ne déclare pas le 409 `GROUP_MANAGED_BY_SCIM` sur
  `deleteGroupById` / `updateGroup` / `addGroupMember` / `removeGroupMember` (écart nommé dans
  `handlers.contract.test.ts`, à ajouter côté backend).
- Statut laissé à « proposée » : il passe à « acceptée (backend) » quand `verify` est vert de bout en bout (la CI, où
  `HttpConnectionProbeOAuthTest` n'a pas le défaut d'environnement de ce poste).
