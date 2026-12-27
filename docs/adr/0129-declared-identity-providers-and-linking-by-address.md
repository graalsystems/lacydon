# ADR 0129 — Identity providers declared by the deployment; linking of existing accounts by address

**Date**: 2026-12-17 · **Status**: proposed · **Scope**: chart `deploy/graal` (`api.declaredIdentityProviders`),
backend (identity providers, tenant realms) · **Completes**: ADR 0128 (forced redirect), F8.8
(identity providers), ADR 0015 (sealed secrets).

## Context

A tenant identity provider was only created through `POST /api/v1/identity-providers` (header `X-Tenant`) with
an administrator token: a manual gesture, outside git, to redo on each environment. Diametral wants the
company SSO ("SSO Diametral", a Keycloak, PUBLIC client `graal-data`, PKCE S256) in its tenant, with forced
redirect (ADR 0128). Its production realm already carries a "Microsoft Entra (Diametral)" provider created by hand,
with attached accounts: at the first sign-in through a NEW provider, Keycloak asks to "link the existing
account" with the same address (flow `first broker login`, address not considered verified).

## Decision

1. **Declaration in the chart values**: `api.declaredIdentityProviders` (list, empty by default → the key is not
   emitted, no change), rendered as JSON into `GRAAL_IAM_DECLARED_IDENTITY_PROVIDERS`
   (`graal.iam.declared-identity-providers`). Fields: `tenant` (id, or failing that name), `name`, `type`
   (`keycloak-oidc` or `oidc`), `clientId`, `discoveryUrl`, `defaultScope`, `autoRedirect`,
   `linkExistingAccountsByEmail`.
2. **Reconciliation** (`DeclaredIdentityProviders`, leader replica, 30 s after startup then every 5 min): the
   tenant's `name` provider is created if missing, its configuration (client id, `discovery_url`,
   `default_scope`, `auto_redirect`) reconciled if it differs — **through the same path as the API**
   (`IdentityProviderManager` under the system identity: same shape checks, Keycloak then the database, a single forced
   redirect per tenant). Nothing is written when everything is compliant. **Nothing is ever deleted**: neither a provider
   made by hand, nor a provider whose entry has been removed. Tenant not found: WARN. A failing entry
   does not stop the others. An existing provider of the same name but another type, or two of the same name: WARN, not
   touched.
3. **No secret through the values**: only `keycloak-oidc`/`oidc` to a public client can be declared; Keycloak's
   broker requires a `client_secret`, it receives the conventional value `public-client-no-secret`, which a public client
   ignores. An entry carrying a `*secret*` key, another type (SAML, social, LDAP: all require a real secret or a
   certificate), an unknown or mistyped field is ignored with a WARN. The secret of an EXISTING provider is never
   rewritten.
4. **`autoRedirect`**: if ANOTHER provider of the tenant already forces the redirect, WARN and the setting is not forced.
5. **`linkExistingAccountsByEmail: true`**: the provider carries `trustEmail: true` and
   `firstBrokerLoginFlowAlias: graal-trusted-broker-login`, a flow created in the realm if missing —
   `idp-create-user-if-unique` (ALTERNATIVE: creation if there is nobody, otherwise the existing account is noted) then
   `idp-auto-link` (ALTERNATIVE: that account is linked without profile review or confirmation), the recipe from
   the Keycloak documentation. `idp-detect-existing-broker-user` is not in it: placed after create-if-unique, it
   finds the account already noted, returns "attempted", and an attempted REQUIRED execution makes the sign-in fail
   ("Invalid username or password", measured on Keycloak 26.7.4). A mapper
   `graal-username-from-email` (`${CLAIM.email}`) makes the imported username the address: Keycloak looks for the existing
   account by address THEN by name, and an SSO `preferred_username` equal to the name of a local account with another address
   would have linked it. A provider of the realm that carries this flow without being (any longer) declared as linking returns to the default flow and to
   `trustEmail: false` at the next tick (except for an incomplete tick: a failing linking entry suspends the removal).
6. **Automatic linking is reserved to the operator.** It is only safe BECAUSE the provider is declared in
   git (human review and merge) and its addresses are verified upstream (Diametral's SSO backed by Entra); on an
   arbitrary provider, it is an account takeover (whoever controls an address at the IdP gets into the local account with the
   same address, administrator included). The public API cannot set it: no `metadata` key asks for it
   (unknown key → 400), the body has no field for it, what the API sends to Keycloak always carries
   `trustEmail: false` and `first broker login`, and the domain's inbound port does not expose the convergence. A PATCH through
   the API of a declared provider therefore removes the linking until the next tick (the safe direction).
7. **A declared provider is not steered through the API.** `PATCH` and `DELETE` on it answer 409
   `IDENTITY_PROVIDER_DECLARED` to everybody but the reconciler, as does creating a provider under a declared name, or
   renaming one to it, whether the name is taken or not. `DELETE` stays open on what stands in the way of the
   reconciler, which touches neither: a provider of another type than the declared one, or several of the declared type
   under that name.
   The reconciler also removes what redirects a sign-in and is never declared
   (`authorization_url`, `token_url`, `issuer`, `jwks_url`, `userinfo_url`, `logout_url`), before it switches any linking
   on; an update rewrites these endpoints in Keycloak from the discovery document and the provider's own keys, never from
   what the realm held. This supersedes the last sentence of point 6 for declared providers.

Along the way, an update of an OIDC/SAML provider through the API REREADS the discovery document (or the descriptor):
a changed URL only carried over to the database, not to the endpoints imported at creation.

## Condition for linking by address (noted on 2026-12-17)

Linking by address is only safe if the **upstream** guarantees the address: a user of the provider's realm must not
be able to change it themselves. Otherwise, they set someone else's address and end up linked to that other
person's account here (account takeover between users of the same upstream).

The Diametral SSO (`sso.shared.diametral.com`, realm `platform`) does NOT meet it today: Keycloak 26's default user
profile (address modifiable by the user), `updateEmailFeatureEnabled: true`,
`verifyEmail` off. `linkExistingAccountsByEmail` therefore stays `false` for it: an existing account confirms
the attachment once by reauthenticating (default `first broker login` flow), which is safe. It is only
switched to `true` after making the address non-modifiable by the user in the upstream realm.

## Consequences

- The default values render the same bytes as before (the key is not emitted).
- The linking state is not in the database: the declaration is the source, Keycloak the live state, compared at each tick.
- Removing the LAST entry of a tenant (or emptying the list) stops the loop for it: a linking that was set stays there. To
  remove it, first set the entry to `linkExistingAccountsByEmail: false`, let one tick pass, then remove it.
- The forced redirect is only reconciled from the database (like the API): a redirector modified by hand in the Keycloak
  console is not restored.
- Proven against a real Keycloak 26.7.4 (`DeclaredIdentityProvidersLiveTest`, Docker required): creation, redirector,
  linked flow, second pass without any administration event, browser journey up to the code without a realm page
  and existing account linked, removal. Without Docker, the unit tests keep the same promises.
