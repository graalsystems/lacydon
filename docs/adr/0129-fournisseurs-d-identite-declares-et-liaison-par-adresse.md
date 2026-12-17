# ADR 0129 — Fournisseurs d'identité déclarés par le déploiement ; liaison des comptes existants par adresse

**Date** : 2026-12-17 · **Statut** : proposée · **Portée** : chart `deploy/graal` (`api.declaredIdentityProviders`),
backend (fournisseurs d'identité, realms des locataires) · **Complète** : ADR 0128 (renvoi d'office), F8.8
(fournisseurs d'identité), ADR 0015 (secrets scellés).

## Contexte

Un fournisseur d'identité de locataire ne se créait que par `POST /api/v1/identity-providers` (en-tête `X-Tenant`) avec
un jeton d'administrateur : un geste manuel, hors de git, à refaire sur chaque environnement. Diametral veut le SSO de
l'entreprise (« SSO Diametral », un Keycloak, client PUBLIC `graal-data`, PKCE S256) dans son locataire, avec renvoi
d'office (ADR 0128). Son realm de production porte déjà un fournisseur « Microsoft Entra (Diametral) » créé à la main,
avec des comptes rattachés : à la première connexion par un NOUVEAU fournisseur, Keycloak demande de « lier le compte
existant » de même adresse (flux `first broker login`, adresse non tenue pour vérifiée).

## Décision

1. **Déclaration dans les valeurs du chart** : `api.declaredIdentityProviders` (liste, vide par défaut → la clé n'est pas
   émise, aucun changement), rendue en JSON dans `GRAAL_IAM_DECLARED_IDENTITY_PROVIDERS`
   (`graal.iam.declared-identity-providers`). Champs : `tenant` (identifiant, ou à défaut nom), `name`, `type`
   (`keycloak-oidc` ou `oidc`), `clientId`, `discoveryUrl`, `defaultScope`, `autoRedirect`,
   `linkExistingAccountsByEmail`.
2. **Réconciliation** (`DeclaredIdentityProviders`, réplique leader, 30 s après le démarrage puis toutes les 5 min) : le
   fournisseur `name` du locataire est créé s'il manque, sa configuration (identifiant client, `discovery_url`,
   `default_scope`, `auto_redirect`) rapprochée si elle diffère — **par le même chemin que l'API**
   (`IdentityProviderManager` sous l'identité système : mêmes contrôles de forme, Keycloak puis la base, un seul renvoi
   d'office par locataire). Rien n'est écrit quand tout est conforme. **Rien n'est jamais supprimé** : ni un fournisseur
   fait à la main, ni un fournisseur dont l'entrée a été retirée. Locataire introuvable : WARN. Une entrée en échec
   n'arrête pas les autres. Un fournisseur existant de même nom mais d'un autre type, ou deux de même nom : WARN, non
   touchés.
3. **Aucun secret par les valeurs** : seuls `keycloak-oidc`/`oidc` vers un client public sont déclarables ; le courtier de
   Keycloak exige un `client_secret`, il reçoit la valeur de convention `public-client-no-secret`, qu'un client public
   ignore. Une entrée portant une clé `*secret*`, un autre type (SAML, social, LDAP : tous exigent un vrai secret ou un
   certificat), un champ inconnu ou mal typé est ignorée avec un WARN. Le secret d'un fournisseur EXISTANT n'est jamais
   réécrit.
4. **`autoRedirect`** : si un AUTRE fournisseur du locataire renvoie déjà d'office, WARN et le réglage n'est pas forcé.
5. **`linkExistingAccountsByEmail: true`** : le fournisseur porte `trustEmail: true` et
   `firstBrokerLoginFlowAlias: graal-trusted-broker-login`, flux créé dans le realm s'il manque —
   `idp-create-user-if-unique` (ALTERNATIVE : création s'il n'y a personne, sinon le compte existant est noté) puis
   `idp-auto-link` (ALTERNATIVE : ce compte est relié sans revue de profil ni confirmation), la recette de la
   documentation de Keycloak. `idp-detect-existing-broker-user` n'y est pas : placé derrière la création si unique, il
   trouve le compte déjà noté, rend « tenté », et une exécution REQUIRED tentée fait échouer la connexion
   (« Invalid username or password », mesuré sur Keycloak 26.7.4). Un mappeur
   `graal-username-from-email` (`${CLAIM.email}`) fait du nom d'utilisateur importé l'adresse : Keycloak cherche le compte
   existant par adresse PUIS par nom, et un `preferred_username` du SSO égal au nom d'un compte local d'une autre adresse
   l'aurait relié. Un fournisseur du realm qui porte ce flux sans (plus) être déclaré liant revient au flux par défaut et à
   `trustEmail: false` au tour suivant (sauf tour incomplet : une entrée liante en échec suspend le retrait).
6. **La liaison automatique est réservée à l'exploitant.** Elle n'est sûre QUE parce que le fournisseur est déclaré dans
   git (revue et fusion humaines) et que ses adresses sont vérifiées en amont (SSO de Diametral adossé à Entra) ; sur un
   fournisseur quelconque, c'est une prise de compte (qui contrôle une adresse chez l'IdP entre dans le compte local de
   même adresse, administrateur compris). L'API publique ne peut pas la poser : aucune clé de `metadata` ne la demande
   (clé inconnue → 400), le corps n'a aucun champ pour elle, ce que l'API envoie à Keycloak porte toujours
   `trustEmail: false` et `first broker login`, et le port d'entrée du domaine n'expose pas la convergence. Un PATCH par
   l'API d'un fournisseur déclaré retire donc la liaison jusqu'au tour suivant (le sens sûr).

Au passage, une mise à jour d'un fournisseur OIDC/SAML par l'API RELIT le document de découverte (ou le descripteur) :
une URL changée ne reportait que la base, pas les points d'accès importés à la création.

## Condition de la liaison par adresse (relevée le 2026-12-17)

La liaison par adresse n'est sûre que si l'**amont** garantit l'adresse : un utilisateur du realm du fournisseur ne
doit pas pouvoir la changer lui-même. Sinon, il pose l'adresse d'un autre et se retrouve relié au compte de cet
autre ici (prise de compte entre utilisateurs du même amont).

Le SSO Diametral (`sso.shared.diametral.com`, realm `platform`) ne la remplit PAS aujourd'hui : profil
utilisateur par défaut de Keycloak 26 (adresse modifiable par l'utilisateur), `updateEmailFeatureEnabled: true`,
`verifyEmail` coupé. `linkExistingAccountsByEmail` reste donc à `false` pour lui : un compte existant confirme
une fois le rattachement en se réauthentifiant (flux `first broker login` par défaut), ce qui est sûr. On ne
le passe à `true` qu'après avoir rendu l'adresse non modifiable par l'utilisateur dans le realm amont.

## Conséquences

- Les valeurs par défaut rendent les mêmes octets qu'avant (la clé n'est pas émise).
- L'état de la liaison n'est pas en base : la déclaration est la source, Keycloak l'état vivant, comparé à chaque tour.
- Retirer la DERNIÈRE entrée d'un locataire (ou vider la liste) arrête la boucle pour lui : une liaison posée y reste. Pour
  la retirer, passer d'abord l'entrée à `linkExistingAccountsByEmail: false`, laisser passer un tour, puis la retirer.
- Le renvoi d'office n'est rapproché que depuis la base (comme l'API) : un redirecteur modifié à la main dans la console
  Keycloak n'est pas rétabli.
- Prouvé contre un Keycloak 26.7.4 réel (`DeclaredIdentityProvidersLiveTest`, Docker requis) : création, redirecteur,
  flux lié, second passage sans aucun événement d'administration, parcours de navigateur jusqu'au code sans page du realm
  et compte existant relié, retrait. Sans Docker, les tests unitaires tiennent les mêmes promesses.
