# Keycloak local — contrat du realm

Ce fichier est le **contrat** entre la boucle locale (`dev/`), `graal-api` et la console React :
quels realms existent, quels clients, quels rôles, et quelle propriété `graal-api` reçoit quoi.
Il vaut aussi comme cahier des charges du Keycloak de dev/prod (`deploy/keycloak`).

- URL locale : `http://localhost:8089` (surcharge `GRAAL_KC_PORT`).
- Le port est **identique dedans et dehors** : `KC_HOSTNAME=http://localhost:8089` fige l'`iss`
  quel que soit le chemin d'accès (hôte, `host.k3d.internal`, appel backchannel du broker).
- `admin-realm.json` est importé au premier démarrage (`start-dev --import-realm`,
  stratégie `IGNORE_EXISTING`) ; il ne contient **aucun secret**.
  `bootstrap.sh` pose ensuite les secrets et mots de passe et les écrit dans `dev/.env` (gitignoré).

```sh
docker compose -f dev/compose.yaml up -d --wait   # postgres, keycloak, seaweedfs, mailpit
dev/keycloak/bootstrap.sh                         # secrets → dev/.env, puis vérification par de vrais jetons
dev/keycloak/bootstrap.sh --rotate                # régénère tout ce qui n'est pas imposé par l'environnement
```

Pour repartir de zéro (le realm n'est réimporté que sur une base vide) :
`docker compose -f dev/compose.yaml down -v && docker compose -f dev/compose.yaml up -d --wait`.

## 1. Les trois niveaux de realm

| Realm | Origine | Rôle |
|---|---|---|
| `master` | natif Keycloak | Provisionnement : c'est de là que `graal-api` crée et supprime les realms tenants. |
| `admin` | `admin-realm.json` (import) | Realm **plateforme**. Côté base de données il correspond au tenant `graal-admin`. Porte la console d'admin, les comptes de service et le client de fédération. |
| `<tenant>` | créé à chaud par `graal-api` | **Un realm par tenant** (modèle repris du legacy). Rien n'est importé ici : voir §5. |

## 2. Realm `master` — provisionnement

| Sujet | Type | Droits | Créé par |
|---|---|---|---|
| `admin` (utilisateur) | utilisateur | rôle realm `admin` | Keycloak au 1er démarrage (`KC_BOOTSTRAP_ADMIN_*`) |
| `graal-api-admin` | client confidentiel, service account, tous flux désactivés | rôle realm `admin` | `bootstrap.sh` |

Deux chemins sont donc ouverts, **au choix de l'agent backend** :

- **chemin legacy** — `admin-cli` + grant `password` avec `keycloak.admin.username` / `keycloak.admin.password`
  (c'est ce que fait `KeycloakConfiguration` dans l'ancien monorepo) ;
- **chemin cible** — `client_credentials` avec `graal-api-admin` (`KeycloakBuilder.grantType(CLIENT_CREDENTIALS)`),
  qui évite de promener un mot de passe humain dans la configuration.

`bootstrap.sh` renseigne les deux dans `dev/.env`. Le rôle `admin` du realm `master` est requis parce que
le provisionnement crée des **realms** (`create-realm`), puis dans chaque realm des clients, des client scopes,
des rôles, des utilisateurs et des fournisseurs d'identité (`realm-management: manage-realm, manage-clients,
manage-users, manage-identity-providers, manage-events, view-*`).

> En dev on garde le rôle `admin` global. En prod, resserrer : un compte de service par realm cible
> avec seulement les `realm-management` nécessaires — **question ouverte, cf. §7**.

## 3. Realm `admin` — contenu exact

### Clients

| clientId | Type | Flux | Redirect / origines | Secret dans `dev/.env` | À quoi ça sert |
|---|---|---|---|---|---|
| `graal-ui` | **public** | code flow, **PKCE `S256` imposé** ; implicit, direct grant et device flow coupés — sauf `bootstrap.sh --direct-grants` (**dev seulement**), qui ouvre le grant `password` pour que seed, smoke et MCP obtiennent un jeton d'utilisateur (`azp=graal-ui`) sans navigateur : `user_token admin graal-ui platform-admin …` de `dev/lib/common.sh` | `${GRAAL_CONSOLE_URL}/*` (défaut `http://localhost:5173/*`), webOrigin `${GRAAL_CONSOLE_URL}` ; plus `http://localhost:${GRAAL_APP_PORT:-8090}/*` (console de la pile compose `app`), **ajoutée par `bootstrap.sh`** et non par l'import | — | Console React, connexion d'un administrateur **plateforme**. Un client de même nom existe dans chaque realm tenant (§5). |
| `graal-seed` | confidentiel | `client_credentials` seulement | — | `GRAAL_SEED_CLIENT_SECRET` | Compte de service des scripts `dev/seed/` et `dev/smoke/`. Rôle realm `platform-admin`. |
| `graal-internal` | confidentiel | `client_credentials` seulement | — | `GRAAL_INTERNAL_CLIENT_SECRET` | Remplace à lui seul les 15 clients `*-api` du legacy (`code-api`, `iam-api`, `system-api`…) : jeton des appels loopback résiduels (`internal.*`). Rôle realm `platform-admin`. |
| `graal-broker` | confidentiel | code flow | `${GRAAL_KC_URL}/realms/*` (endpoint broker de tous les realms) | `KEYCLOAK_FEDERATED_CLIENT_SECRET` | Équivalent de `federated-client` : c'est le client « amont » du fournisseur d'identité que `graal-api` pose dans chaque realm tenant (§5). Permet `kc_idp_hint` et `/broker/<alias>/token`. |

### Rôles

| Rôle | Portée | Porté par |
|---|---|---|
| `platform-admin` | realm `admin` | utilisateur `platform-admin`, `service-account-graal-seed`, `service-account-graal-internal` |

**Écart assumé vs legacy** : l'ancien backend ne lisait **aucun** rôle dans le jeton — toute l'autorisation
venait des tables Postgres (`role`, `permission`, `role_assignment`), et un jeton client d'un realm tenant
obtenait tout (`AbstractRbacService.hasPermission`, `TODO` connu, correctif S3 du plan). On introduit donc
`platform-admin` comme **rôle d'accès à l'API d'administration** : `graal-api` doit l'exiger sur les jetons
du realm `admin` une fois le correctif fait. Les rôles métier (`Tenant Administrator`, `Project Contributor`…)
**restent en base**, pas dans Keycloak.

### Utilisateurs

| Utilisateur | Mot de passe | Rôles |
|---|---|---|
| `platform-admin` (`platform-admin@graal.test`) | `PLATFORM_ADMIN_PASSWORD` dans `dev/.env` | `platform-admin` |

### Réglages du realm

`fr` par défaut (`fr`, `en`), inscription fermée, réinitialisation de mot de passe ouverte,
brute-force activé (`failureFactor: 10`), events activés (`jboss-logging`, 7 j) + admin events,
SMTP → `mailpit:1025` (`no-reply@graal.test`), donc **tous les mails de dev arrivent sur http://localhost:8025**.

## 4. Propriétés `graal-api` ↔ clés `dev/.env`

`bootstrap.sh` écrit tout ce tableau dans `dev/.env`. Pour lancer `graal-api` sur l'hôte :
`set -a; . dev/.env; set +a`.

| Propriété `graal-api` | Clé `dev/.env` | Valeur en local |
|---|---|---|
| `keycloak.auth-endpoint` | `KEYCLOAK_URL` | `http://localhost:8089` (sans `/` final) |
| `keycloak.auth-endpoint-internal` | `KEYCLOAK_URL_INTERNAL` | `http://host.k3d.internal:8089` (vu depuis un pod k3d) |
| `keycloak.issuers` | `KEYCLOAK_ISSUERS` | `http://localhost:8089` — liste CSV d'origines ; l'`iss` attendu est `<origine>/realms/<realm>` |
| `keycloak.admin.realm` | `KEYCLOAK_ADMIN_REALM` | `master` |
| `keycloak.admin.client-id` | `KEYCLOAK_ADMIN_CLIENT_ID` | `admin-cli` (chemin legacy, grant `password`) |
| `keycloak.admin.username` | `KEYCLOAK_ADMIN_USERNAME` | `admin` (défaut `KC_ADMIN_USER`) |
| `keycloak.admin.password` | `KEYCLOAK_ADMIN_PASSWORD` | défaut `KC_ADMIN_PASSWORD` |
| `keycloak.admin.client-secret` *(à créer si chemin cible)* | `KEYCLOAK_ADMIN_CLIENT_SECRET` | secret de `master/graal-api-admin` |
| — *(id du chemin cible)* | `KEYCLOAK_ADMIN_SERVICE_CLIENT_ID` | `graal-api-admin` |
| `keycloak.ui-client-id` | `KEYCLOAK_UI_CLIENT_ID` | `graal-ui` |
| `keycloak.proxy-client-id` | `KEYCLOAK_PROXY_CLIENT_ID` | `proxy` |
| `keycloak.federated-client-id` | `KEYCLOAK_FEDERATED_CLIENT_ID` | `graal-broker` |
| `keycloak.federated-client-secret` | `KEYCLOAK_FEDERATED_CLIENT_SECRET` | secret de `admin/graal-broker` |
| `internal.client-id` | `GRAAL_INTERNAL_CLIENT_ID` | `graal-internal` |
| `internal.client-secret` | `GRAAL_INTERNAL_CLIENT_SECRET` | secret de `admin/graal-internal` |
| `internal.access-token-uri` | `INTERNAL_ACCESS_TOKEN_URI` | `http://localhost:8089/realms/admin/protocol/openid-connect/token` |
| *(realm plateforme)* | `GRAAL_ADMIN_REALM` | `admin` — tenant `graal-admin` en base |
| `smtp.host` / `smtp.port` | *(non générées)* | `mailpit` / `1025` en réseau compose, `localhost` / `1025` depuis l'hôte |

`keycloak.auto-load` du legacy (**supprime puis recrée tous les realms au démarrage**) n'a pas d'équivalent ici :
la boucle locale importe `admin-realm.json` une fois et laisse `dev/seed/` créer les tenants. Le laisser à `false`.

Console React (`web/apps/console`) : issuer `http://localhost:8089/realms/<realm>`, `client_id=graal-ui`,
`response_type=code` + PKCE `S256`, `redirect_uri=http://localhost:5173/*`. Le realm vient du **lookup public
tenant → realm** de `graal-api`, pas d'une variable de build.

## 5. Ce que `graal-api` doit créer dans chaque realm tenant

Rien de tout ceci n'est dans `admin-realm.json` : c'est le provisionnement (`KeycloakTenantIdentityAdapter` porté).
Repris du legacy, à conserver pour que l'authentification fonctionne de bout en bout :

1. le realm lui-même : SMTP, brute-force, thème, `resetPasswordAllowed`, events (`LOGIN`, `LOGIN_ERROR`,
   `LOGOUT`, `UPDATE_PASSWORD`, `RESET_PASSWORD` sont lus par les journaux d'audit) ;
2. client **`graal-ui`** public — code flow ; **ajouter `pkce.code.challenge.method: S256`**, que le legacy
   ne posait pas ; resserrer `redirectUris` / `webOrigins` sur l'URL réelle de la console (le legacy mettait `*`) ;
3. client **`proxy`** confidentiel (oauth2-proxy des workspaces), avec les mappers `groups`
   (`oidc-group-membership-mapper`, `full.path=true`) et audience (`oidc-audience-mapper` sur `proxy`) ;
   son secret est stocké dans les métadonnées du tenant ;
4. client scope **`broker_read_token`** (mapper `oidc-usermodel-client-role-mapper` sur le client `broker`),
   ajouté aux scopes par défaut de `graal-ui` ;
5. fournisseur d'identité **alias `admin`** (`providerId: keycloak-oidc`, `storeToken: true`,
   `addReadTokenRoleOnCreate: true`, `syncMode: IMPORT`, `hideOnLoginPage: true`) pointant sur
   `graal-broker` du realm `admin` → c'est lui qui alimente `/realms/<realm>/broker/<alias>/token`
   et l'élévation « administrateur plateforme » ;
6. rôle realm `require_otp_role` (le flux OTP est resté un TODO dans le legacy).

## 6. Ce qu'un jeton doit porter

| Élément | Attendu |
|---|---|
| `iss` | `<origine de keycloak.issuers>/realms/<realm>` |
| `azp` | `graal-ui` pour un utilisateur ; l'id du client pour un appel machine |
| `X-Tenant` (en-tête HTTP) | l'identifiant du tenant — **c'est lui** qui choisit le realm, pas le sous-domaine |
| `realm_access.roles` | `platform-admin` pour les appels d'administration (nouveau, cf. §3) |

Deux émetteurs sont acceptés sur une même requête : celui du realm du tenant et celui du realm `admin`
(le legacy le fait via `CompositeJwtDecoder` / `JwtMultiIssuersValidator`).

## 7. Points ouverts

- Faut-il passer le provisionnement de `admin-cli` + mot de passe à `client_credentials` sur
  `graal-api-admin` ? (les deux sont prêts dans `dev/.env`) ;
- périmètre exact de `platform-admin` : rôle realm unique, ou un rôle par domaine (`tenants`, `capacity`, `runtimes`) ;
- en prod, remplacer le rôle `admin` du realm `master` par des rôles `realm-management` ciblés ;
- realms tenants : un realm par tenant (legacy) ou des groupes dans un realm unique ? Le portage à l'identique
  garde un realm par tenant.

### Questions posées à l'agent backend au J1 (en attente de réponse au S1/S2)

Au-delà des points ci-dessus, la boucle locale attend quatre arbitrages du backend :

- **`internal.*`** : un seul client `graal-internal` pour tous les appels loopback résiduels (c'est
  ce qui est créé), ou plusieurs ? Il remplace à lui seul les 15 clients `*-api` du legacy.
- **`keycloak.issuers`** : `KC_HOSTNAME` fige l'`iss` sur `http://localhost:8089` quel que soit le
  chemin d'accès, donc une seule origine suffit. À confirmer que le backend ne s'appuie pas sur un
  `iss` différent vu depuis un pod k3d.
- **Schémas Postgres** : `dev/postgres/init/` crée `s_system, s_tenant, s_iam, s_support,
  s_billing, s_notification, s_code, s_meta, s_firewall, s_lowcode` (10, contrôlés par le smoke I1).
  En manque-t-il ? Rappel du plan : forcer `drop-first: false`, et
  `R2DbcInvoiceRepositoryAdapterImpl` pointe sur `s_system` au lieu de `s_billing`.
- **Verbes Kubernetes** : le Role `graal-scheduler` est volontairement limité à `graal-run` — pas de
  `create namespaces`, pas de `serviceaccounts`, pas de `rolebindings`, pas de `update jobs`. Si un
  adaptateur porté a besoin d'un verbe refusé, le dire : le contrôle RBAC de `up.sh` échouera
  sinon, et c'est voulu.

Deux livrables restent à attribuer : les contrôles **A1–A9 / R1–R3** du smoke (emplacements
réservés dans `dev/smoke/smoke.sh`, comptés comme échecs sous `--strict`) attendent du backend les
URLs et les codes exacts ainsi que le port du management ; et **`dev/seed/seed.py`**, qui a besoin
qu'un tenant puisse être créé.
