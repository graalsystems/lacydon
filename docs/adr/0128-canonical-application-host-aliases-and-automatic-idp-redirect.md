# ADR 0128 — Canonical application host and aliases; forced redirect to a tenant's identity provider

**Date**: 2026-12-17 · **Status**: proposed · **Scope**: charts `deploy/graal` and `deploy/keycloak`, backend
(realm reconciliation, identity providers, additive contract) · **Completes**: ADR 0006 (a single host for
the console and the API), ADR 0034 (reconciliation of the platform realm), F8.8 (identity providers, two-factor),
F9.11 (custom domains).

## Context

Diametral's production instance changes host: `app.graal.systems` becomes `data.diametral.com`. Three
obstacles, none visible at rendering:

1. **Machine clients have the old host hard-coded**: Stripe webhook (`/api/v1/stripe/webhook`), KDC proxy
   (`/api/v1/kerberos/kdcproxy/…`), API tokens and CLI (`/api`), edge boxes (`=/mqtt`, websocket), image relay
   of the sites (`/v2/`). Cutting the old host breaks them all.
2. **The new host's certificate does not come from cert-manager**: the namespaced Issuer `graal-issuer` only covers the
   `graal.systems` zone, and an admission rule of the host platform (Kyverno, Enforce) forbids the namespace from
   requesting a certificate for `*.diametral.com`. The platform issues it and copies the Secret into the namespace.
3. **Tenant realms do not follow**: `graal-ui` is created there once, from
   `GRAAL_KEYCLOAK_UI_REDIRECT_URIS`, and never revisited. The new host would be refused (`invalid_redirect_uri`), and
   the code exchange, done by the browser (public client, PKCE), refused by CORS for lack of a web origin.

Diametral also wants its users, once the organization is entered, to arrive DIRECTLY on its corporate
SSO (a Keycloak, OIDC) without seeing the realm form. The product knew how to declare an identity
provider, not how to make it the mandatory passage.

## Decision

1. **One canonical host, aliases** (`api.ingress.host`, `api.ingress.aliases`, VirtualServer only). The alias
   renders the SAME upstreams and routes as the canonical host (`graal.appVsUpstreamsRoutes`), image relay included,
   except `/`: a browser is redirected there with a **301** to the canonical host, same path and same query
   (`${request_uri}`). Machine paths remain served, without redirect (a Stripe POST does not follow a
   301). The image relay challenge names the host the site came through (written list, never the raw header).
2. **Certificate supplied for the canonical host** (`api.ingress.tls.secretName`): the VirtualServer reads it, WITHOUT a
   cert-manager block. The alias keeps cert-manager and `graal-issuer`; the first takes over the Secret
   `graal-app-certificate-secret` of the old host (no reissuance). The standard Ingress profile refuses these two
   settings at rendering: it can neither redirect part of the paths, nor exempt a host from the object's
   cert-manager annotations.
3. **Console URLs** (`GRAAL_KEYCLOAK_UI_REDIRECT_URIS`) are the canonical host THEN the aliases; the email
   link (`GRAAL_CONSOLE_URL`) and the URLs given to new boxes follow the canonical host; the external address of the
   YARN bridge does not move.
4. **Additive convergence of realms** (`UiClientConsoleUrls`, in the `KeycloakRealmSync` loop, leader only,
   every two minutes): on `graal-ui` of each realm other than `master`, for each console URL, the
   redirect `<console>/*`, the web origin, and the post-logout redirect when the client keeps an explicit
   list of them (`+`, Keycloak's default, already follows the redirects). Never a removal (old host, custom
   domain, MCP connector callbacks), never a creation, nothing written when the realm is compliant; a
   client with `*` or a confidential one is not touched. The reconciliation of the `admin` realm from its export takes the union
   with these URLs: a Keycloak chart synced after graal's no longer removes them at each tick.
   `deploy/keycloak` gains `urls.consoleAliases` (redirects, origins, logout of the `admin` realm).
5. **Forced redirect to an identity provider**: `metadata.auto_redirect` (`true`/`false`) of an OIDC, SAML or social
   provider sets `defaultProvider` on the "Identity Provider Redirector" of the realm's `browser` flow and
   of the bound flow if it differs (that of graal's two-factor, which copies it at each recreation). Only one per
   tenant (explicit 400), set BEFORE the database write, removed by `PATCH … false` or deletion of the
   provider. Never on an LDAP federation (no sign-in page to bypass). `kc_idp_hint`
   always prevails: `kc_idp_hint=admin` keeps the platform administrator's sign-in; an
   empty `kc_idp_hint` renders the form (break-glass access). The setting is a `metadata` key: the contract
   stays additive, no new field or route.

## Consequences

- The default values render the same bytes as before (no alias, no supplied Secret): no restart
  or reissuance for existing installations. `deploy/check-charts.sh` (15th layer) renders both cases and the
  guards.
- At deployment, the tenant realms admit the new host at the first tick of the loop (≤ 2 min after the
  leader starts); until that is done, signing in from the new host fails, from the old one it does not
  — but the old one redirects browsers to the new one: switch the new host's DNS AFTER deployment.
- The cert-manager Certificate of the old host remains the property of the canonical VirtualServer (cert-manager does not
  delete anything when the block disappears) and keeps being renewed; the alias, which wants the same name, does not
  rewrite it (refusal to rewrite a Certificate owned by another). Deleting it by hand transfers
  ownership without reissuance (the Secret stays valid for the same name).
- With forced redirect, a LOCAL account of the realm (password) has no form anymore, except through an
  empty `kc_idp_hint`. A local account that already carries the address of an SSO user sees, at its first
  sign-in through SSO, Keycloak's "link the account" step (address not considered verified: `trustEmail`
  false). For a provider DECLARED by the operator and marked as trusted, ADR 0129 links that account automatically.
- What is not done: a toggle in the console (identity providers screen); the standard Ingress
  profile has no alias.
