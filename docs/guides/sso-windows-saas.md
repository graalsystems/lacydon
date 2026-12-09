# SSO Windows en SaaS : vos utilisateurs entrent dans graal par l'IdP de votre entreprise

**Date** : 2026-11-25 · **Lot** : K7 de l'[ADR 0114](../adr/0114-kerberos-le-kdc-du-client-ou-un-kdc-gere-par-client.md) (décision 7, option E-a de `design/kerberos.md` §3.3) · **Public** : l'administrateur du locataire et l'équipe identité de l'entreprise cliente

Ce guide est écrit d'après le code de `main` au 2026-11-25 (mis à jour le 2026-11-26). **Aucune des étapes ci-dessous n'a été rejouée contre un Entra ID, un ADFS ou un Okta réels** : chaque point non essayé porte la mention « non vérifié ».

> **Ce qui a été prouvé depuis, et ce que cela ne prouve pas (2026-11-26)** : le banc `dev/smoke/sso-spnego.sh` (Docker, Keycloak 26.7.5 à l'image du chart, Samba AD 4.20.6) joue le SPNEGO **de Keycloak lui-même** — c'est le cas mono-locataire ([guide](sso-windows-mono-locataire.md) §8), **pas** le parcours de ce guide, où c'est votre IdP qui fait le SPNEGO. Il mesure en revanche la fin commune aux deux : le `preferred_username` du jeton de Keycloak (en minuscules) et le principal qu'en tire `KerberosUserSso.normalise` (§5). Entra ID, ADFS, Okta et les navigateurs Edge et Chrome restent **non vérifiés**. Le 2026-11-27, le même banc (`--ldap --kinit`) a joué en plus `graal login` approuvé **dans une session SPNEGO** de ce Keycloak et `graal kinit` → TGT `<normalise(preferred_username)>@<realm géré>` (dont `éloïse.roux` → `eloise.roux`), graal-api étant remplacé par le faux de la CLI : c'est encore le cas mono-locataire, pas un IdP fédéré.

## 1. Le principe

graal **ne fait pas de SPNEGO entrant** : il ne reçoit jamais un ticket Kerberos de vos postes. Le realm Keycloak de votre locataire **fédère votre fournisseur d'identité** (OIDC ou SAML 2.0). C'est votre IdP qui reconnaît la session Windows (Entra ID avec Seamless SSO ou jeton d'actualisation principal, ADFS avec authentification Windows intégrée, Okta avec son agent de domaine…), puis qui renvoie une assertion ou un jeton à graal.

```
Poste Windows ──(session Windows)──> votre IdP ──(OIDC / SAML)──> realm Keycloak du locataire ──> graal
```

Rien n'est installé chez graal pour cela, aucune keytab n'est remise à graal. Ce que « sans ressaisir le mot de passe » vaut dépend entièrement de la configuration de votre IdP et de vos postes (zone intranet, jointure au domaine ou à Entra) ; elle relève de la documentation de l'éditeur de votre IdP et n'est pas décrite ici.

## 2. Ce qui existe aujourd'hui dans graal

| Élément | État | Source dans le dépôt |
|---|---|---|
| Fournisseurs d'identité d'un locataire : `GET`/`POST /identity-providers`, `GET`/`PATCH`/`DELETE /identity-providers/{id}` (en-tête `X-Tenant`) | existe | `backend/protocol/src/main/resources/merged.yaml` ; `IdentityProviderHandler` |
| Types acceptés : `oidc`, `keycloak-oidc`, `saml`, `ldap`, `active-directory`, sociaux (`google`, `github`, `gitlab`, `microsoft`, `linkedin-openid-connect`) | existe | `IdentityProviderTypes` |
| Écrans console (liste, création, détail) sous `/<locataire>/identity-providers` ; outil MCP `list_identity_providers` | existe | `web/apps/console/src/routes/$tenant/identity-providers/` |
| Droit requis | Tenant Administrator (`/tenant/admin`) ou `/identity-provider/read` pour la lecture | `IdentityProviderManager` |
| Secret client scellé en base, en écriture seule, remplaçable par `PATCH` | existe | ADR 0015 ; registre F8.8 |
| Preuve : parcours SAML navigateur complet et courtage OIDC contre un Keycloak 26.7.4 de test | prouvé le 2026-10-11 (registre F8.8) | `KeycloakFederationLiveTest` |
| Preuve contre Entra ID, ADFS, Okta réels | **non vérifié** | aucune |

Pour une personne de votre entreprise, le parcours « Seamless » n'est donc **pas** testé de bout en bout par graal. Ce qui est prouvé est le courtage OIDC et SAML du realm.

## 3. Étapes côté entreprise cliente

Choisissez OIDC quand votre IdP le propose : la revendication `preferred_username` (§5) s'y émet plus directement. Le SAML marche aussi, avec les précautions du §5.

### 3.1 OIDC (Entra ID, Okta, ADFS 2016 et plus, Keycloak)

1. Dans votre IdP, enregistrez une **application** (Entra : inscription d'application ; ADFS : groupe d'applications « application serveur » ; Okta : application OIDC « Web »).
2. **URI de redirection** : `https://<hôte d'identité de graal>/realms/<realm du locataire>/broker/<id du fournisseur>/endpoint`. L'`<id du fournisseur>` est l'identifiant rendu par graal à la création (étape 4.1) : l'alias Keycloak est l'identifiant graal (`KeycloakFederation`). Créez d'abord le fournisseur chez graal pour connaître l'identifiant, puis renseignez l'URI chez vous. Le nom du realm du locataire est donné par `graal login` (voir §6) ou par votre contact graal.
3. Générez un **secret client**. Notez l'identifiant client, le secret, et l'adresse du document de découverte (`…/.well-known/openid-configuration`).
4. Étendues : `openid`, `profile`, `email`. Faites émettre dans le jeton d'identité la revendication **`preferred_username`** (voir §5).

### 3.2 SAML 2.0 (ADFS, Entra ID, Okta)

1. Déclarez graal comme **partie de confiance** (ADFS) ou **application d'entreprise SAML** (Entra, Okta). L'URL de consommation d'assertion (ACS) et l'identifiant d'entité sont ceux que génère Keycloak pour le fournisseur ; ils se lisent dans les métadonnées de service que Keycloak publie pour le realm. Ce chemin de lecture n'a pas été rejoué : **non vérifié**.
2. Émettre en identifiant de nom (NameID) l'adresse électronique ou le nom de connexion, **pas** un identifiant opaque (voir §5).
3. Relevez l'adresse des **métadonnées de fédération** de l'IdP (ADFS : `https://<hôte>/FederationMetadata/2007-06/FederationMetadata.xml`, d'après la documentation Microsoft : non revérifié aujourd'hui) ou, à défaut, l'URL de connexion, l'identifiant d'entité et le certificat de signature.

## 4. Étapes côté graal : un administrateur du locataire

Vous devez porter le rôle Tenant Administrator du locataire. La fonction passe par la console (écran « Fournisseurs d'identité »), le contrat REST ou l'outil MCP. Les corps ci-dessous sont ceux que valide `IdentityProviderTypes#problem` avant tout appel à Keycloak. Une clé de `metadata` inconnue est refusée (faute de frappe) avec le code `IDENTITY_PROVIDER_INVALID`.

### 4.1 OIDC

`POST /identity-providers` (en-tête `X-Tenant: <locataire>`)

```json
{
  "type": "oidc",
  "name": "Entreprise (Entra ID)",
  "client_id": "<identifiant client>",
  "client_secret": "<secret client>",
  "metadata": { "discovery_url": "https://login.microsoftonline.com/<annuaire>/v2.0/.well-known/openid-configuration" }
}
```

Exigé : `client_id`, `client_secret`, et `metadata.discovery_url` **ou** `authorization_url` + `token_url`. Clés facultatives : `issuer`, `jwks_url`, `userinfo_url`, `logout_url`, `default_scope`, `sync_mode`. Keycloak importe la découverte, les clés explicites l'emportent ; PKCE (S256) est actif par défaut.

### 4.2 SAML

```json
{
  "type": "saml",
  "name": "Entreprise (ADFS)",
  "metadata": {
    "metadata_url": "https://<adfs>/FederationMetadata/2007-06/FederationMetadata.xml",
    "name_id_format": "urn:oasis:names:tc:SAML:1.1:nameid-format:emailAddress"
  }
}
```

Exigé : `metadata.metadata_url` **ou** `sso_url` + `entity_id`. Facultatifs : `slo_url`, `signing_certificate`, `name_id_format` (défaut posé par graal : `persistent`), `principal_type` (`SUBJECT`, `ATTRIBUTE`, `FRIENDLY_ATTRIBUTE`, défaut `SUBJECT`), `principal_attribute`, `want_assertions_signed`, `validate_signature`, `sync_mode`. Dès qu'un certificat est connu, la signature est vérifiée.

### 4.3 Ce que graal pose dans Keycloak

D'après `KeycloakFederation` : fournisseur activé, `first broker login`, **pas** de confiance accordée à l'adresse électronique (`trustEmail` faux), jeton de l'IdP non conservé, pas de redirection automatique (`authenticateByDefault` faux), pas de formulaire de mise à jour du profil à la première connexion. L'utilisateur voit donc, sur la page de connexion du realm, un bouton portant le nom du fournisseur. Que Keycloak y rende un parcours sans clic pour votre session Windows est **non vérifié**.

L'accès par SCIM (provisionnement d'avance des comptes depuis Entra, liés à l'IdP par l'`oid`) est décrit par l'[ADR 0121](../adr/0121-provisionnement-scim-des-utilisateurs-et-groupes-d-un-locataire.md), de statut « proposée » à la date de ce guide ; il est facultatif pour le SSO.

## 5. Les attributs : `preferred_username` et le principal Kerberos

Si vous avez un KDC géré par graal (cas 2 de l'ADR 0114), le nom de l'utilisateur devient son **principal Kerberos**. La règle est celle de `KerberosUserSso.normalise`, appliquée au `preferred_username` du jeton que Keycloak émet pour votre utilisateur :

| Étape | Règle |
|---|---|
| 1 | minuscules, accents retirés |
| 2 | le seul `@` d'une adresse devient `-` : `Alice@Acme.fr` donne `alice-acme.fr` |
| 3 | tout autre caractère hors `[a-z0-9._-]` (espace, second `@`, lettre non latine) est **refusé**, pas réécrit |
| 4 | doit correspondre à `^[a-z][a-z0-9._-]{0,63}$` et ne pas valoir `krbtgt`, `kadmin`, `kiprop`, `changepw`, `history` |
| Sinon | 400 `KERBEROS_USER_NAME_INVALID` |

Conséquences à connaître :

- **Le nom est figé** au premier `graal kinit`, rattaché au `sub` de l'utilisateur dans le locataire. Si l'UPN change plus tard, le principal ne change pas. Un nom déjà pris par un autre `sub` donne 409 `KERBEROS_USER_NAME_TAKEN`.
- Choisissez donc **un identifiant stable** (UPN ou `sAMAccountName`) et non un identifiant opaque (GUID, `oid`, NameID persistent) : un GUID commençant par un chiffre est refusé.
- Côté IdP : Entra v2 émet `preferred_username` (en général l'UPN). ADFS exige une règle de revendication pour l'émettre. Okta se configure par ses « claims ». **Non vérifié** pour chacun.
- **Mesuré le 2026-11-26** (banc `dev/smoke/sso-spnego.sh`, la vraie classe compilée depuis `backend/`) : un `preferred_username` `alice` donne le principal `alice@<REALM du KDC géré>` ; `Bob.Martin`, que Keycloak a rendu en `bob.martin`, donne `bob.martin@…` ; un `preferred_username` qui serait un principal complet `alice@AD.SSO.TEST` donnerait `alice-ad.sso.test`. Ce `preferred_username` venait d'une fédération Kerberos de Keycloak, pas d'un IdP OIDC ou SAML.
- Entre l'IdP et le jeton de graal, Keycloak fabrique son propre nom d'utilisateur à la première connexion. D'après la documentation de Keycloak, le fournisseur OIDC reprend la revendication `preferred_username`, le fournisseur SAML l'identifiant de nom (NameID) tel que configuré par `principal_type` ; **cette dérivation n'a pas été contrôlée ici** (la page consultée ne la détaille pas) : **non vérifié**. Vérifiez avec un compte d'essai, avant tout déploiement, ce que dit `graal whoami` et le `preferred_username` du jeton.

## 6. Obtenir ensuite un ticket Kerberos : `graal kinit`

Avec un KDC géré dont l'option `sso_users` est active, l'utilisateur obtient un TGT du KDC géré **par son SSO**, sans mot de passe Kerberos (lot KG2, ADR 0114) :

```sh
graal login --url https://app.graal.systems --tenant <locataire>   # flux d'appareil : ouvre le navigateur, passe par votre IdP
eval "$(graal kinit)"                                              # TGT de 8 h au plus, cache FILE: sur le poste
graal whoami
```

La connexion se fait sur le realm du locataire : si ce realm fédère votre IdP, la page de connexion que vous ouvrez vous y mène. Ce qui est prouvé (ADR 0114, précision du 2026-11-09) : `graal login` par flux d'appareil contre un Keycloak 26.7.4 de test, formulaire du realm puis consentement ; **`graal login` à travers un IdP fédéré n'a pas été joué** : non vérifié. Joué le 2026-11-27 dans le cas voisin, mono-locataire : device flow approuvé dans la session SPNEGO du Keycloak lui-même, sans formulaire de mot de passe, puis `graal kinit` (faux graal-api, vrai KDC géré) — [guide mono-locataire](sso-windows-mono-locataire.md) §9. Le poste doit fournir MIT Kerberos 1.13 ou plus avec PKINIT.

## 7. Limites (honnêtes, au 2026-11-25)

| # | Limite | Pourquoi / contournement |
|---|---|---|
| 1 | **Les mappeurs d'attributs du fournisseur ne se configurent pas par graal.** Aucun appel du contrat ne crée de mappeur Keycloak (aucun code `IdentityProviderMapper` dans `backend/app/src/main`) : ni changement de nom de revendication, ni modèle de nom d'utilisateur. | Faire émettre par l'IdP la revendication ou l'attribut attendu (§5). Une fonction d'attributs par fournisseur serait une évolution additive du contrat ; elle n'est pas annoncée, donc sans ligne au registre des écarts. |
| 2 | **Un seul bouton, pas de redirection automatique.** `authenticateByDefault` est posé à faux. | L'utilisateur clique sur le fournisseur. Pas de `kc_idp_hint` côté locataire (la console ne l'envoie que pour le realm `admin`). |
| 3 | **La page d'administration Keycloak du realm n'est pas ouverte au locataire.** `/admin` sert le realm `master` de la plateforme. | Tout passe par l'API graal ; une demande hors API passe par votre contact graal. |
| 4 | **Pas de SPNEGO ni de keytab chez graal en SaaS** (ADR 0114, décision 7). | C'est voulu : l'IdP du client porte le SSO Windows. |
| 5 | **Aucune preuve contre Entra ID, ADFS ou Okta réels**, ni de `graal kinit` par un IdP fédéré, ni d'un navigateur réel (Edge, Chrome). Le seul SPNEGO joué est celui de Keycloak contre Samba AD, en Docker (2026-11-26, cas mono-locataire). | À rejouer avec un client pilote avant de s'engager, même dans un devis (`perimetre-v1.md` §9). |
| 6 | Comptes déjà existants : la liaison automatique par adresse électronique n'est pas ouverte (`trustEmail` faux). Le comportement exact du premier passage d'un utilisateur déjà présent n'a pas été joué. | **Non vérifié**. |

## 8. Sources

| Fait | Source | Consultée |
|---|---|---|
| Routes, droits, types, clés, refus nommés | code de `main` : `IdentityProviderTypes`, `IdentityProviderHandler`, `IdentityProviderManager`, `KeycloakFederation`, `merged.yaml` | 2026-11-25 |
| Règle du principal | `KerberosUserSso#normalise` | 2026-11-25 |
| `preferred_username` en minuscules, principal tiré par `normalise` | banc `dev/smoke/sso-spnego.sh` (Keycloak 26.7.5, Samba AD 4.20.6) | 2026-11-26 |
| Flux `graal login` / `graal kinit` | `web/apps/cli/src/cli.ts` ; ADR 0114 (précisions des 2026-11-09 et suivantes) | 2026-11-25 |
| Courtage OIDC et SAML, Kerberos « bridge » dans Keycloak 26.7.5 | https://www.keycloak.org/docs/26.7.5/server_admin/index.html (sections « Integrating identity providers », « First login flow ») | 2026-11-25 |
| Entra ID Seamless SSO / PRT, ADFS, Okta | documentation de leurs éditeurs, **non consultée pour ce guide** | — |
