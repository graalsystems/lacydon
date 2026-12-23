# Windows SSO in SaaS: your users enter graal through your company's IdP

**Date**: 2026-11-25 · **Lot**: K7 of [ADR 0114](../adr/0114-kerberos-the-customer-kdc-or-one-managed-kdc-per-customer.md) (decision 7, option E-a of `design/kerberos.md` §3.3) · **Audience**: the tenant administrator and the customer company's identity team

This guide is written from the code of `main` as of 2026-11-25 (updated on 2026-11-26). **None of the steps below has been replayed against a real Entra ID, ADFS or Okta**: every untried point is marked "not verified".

> **What has been proven since, and what it does not prove (2026-11-26)**: the test bench `dev/smoke/sso-spnego.sh` (Docker, Keycloak 26.7.5 at the chart's image, Samba AD 4.20.6) runs the SPNEGO **of Keycloak itself** — that is the single-tenant case ([guide](sso-windows-single-tenant.md) §8), **not** the journey of this guide, where your IdP does the SPNEGO. It does however measure the end common to both: the `preferred_username` of the Keycloak token (lowercase) and the principal that `KerberosUserSso.normalise` derives from it (§5). Entra ID, ADFS, Okta and the Edge and Chrome browsers remain **not verified**. On 2026-11-27, the same test bench (`--ldap --kinit`) additionally ran `graal login` approved **in a SPNEGO session** of this Keycloak and `graal kinit` → TGT `<normalise(preferred_username)>@<managed realm>` (including `éloïse.roux` → `eloise.roux`), graal-api being replaced by the CLI's fake: this is still the single-tenant case, not a federated IdP.

## 1. The principle

graal **does no inbound SPNEGO**: it never receives a Kerberos ticket from your workstations. Your tenant's Keycloak realm **federates your identity provider** (OIDC or SAML 2.0). Your IdP is what recognizes the Windows session (Entra ID with Seamless SSO or primary refresh token, ADFS with integrated Windows authentication, Okta with its domain agent…), then returns an assertion or a token to graal.

```
Windows workstation ──(Windows session)──> your IdP ──(OIDC / SAML)──> tenant's Keycloak realm ──> graal
```

Nothing is installed at graal for this, no keytab is handed to graal. What "without typing the password again" is worth depends entirely on the configuration of your IdP and your workstations (intranet zone, domain or Entra join); it is covered by your IdP vendor's documentation and is not described here.

## 2. What exists in graal today

| Item | State | Source in the repository |
|---|---|---|
| A tenant's identity providers: `GET`/`POST /identity-providers`, `GET`/`PATCH`/`DELETE /identity-providers/{id}` (header `X-Tenant`) | exists | `backend/protocol/src/main/resources/merged.yaml`; `IdentityProviderHandler` |
| Accepted types: `oidc`, `keycloak-oidc`, `saml`, `ldap`, `active-directory`, social (`google`, `github`, `gitlab`, `microsoft`, `linkedin-openid-connect`) | exists | `IdentityProviderTypes` |
| Console screens (list, creation, detail) under `/<tenant>/identity-providers`; MCP tool `list_identity_providers` | exists | `web/apps/console/src/routes/$tenant/identity-providers/` |
| Required permission | Tenant Administrator (`/tenant/admin`) or `/identity-provider/read` for reading | `IdentityProviderManager` |
| Client secret sealed in the database, write-only, replaceable by `PATCH` | exists | ADR 0015; registry F8.8 |
| Proof: full SAML browser journey and OIDC brokering against a test Keycloak 26.7.4 | proven on 2026-10-11 (registry F8.8) | `KeycloakFederationLiveTest` |
| Proof against real Entra ID, ADFS, Okta | **not verified** | none |

For a person in your company, the "Seamless" journey is therefore **not** tested end to end by graal. What is proven is the realm's OIDC and SAML brokering.

## 3. Steps on the customer company side

Choose OIDC when your IdP offers it: the `preferred_username` claim (§5) is issued more directly there. SAML works too, with the precautions of §5.

### 3.1 OIDC (Entra ID, Okta, ADFS 2016 and later, Keycloak)

1. In your IdP, register an **application** (Entra: app registration; ADFS: application group "server application"; Okta: OIDC "Web" application).
2. **Redirect URI**: `https://<graal identity host>/realms/<tenant realm>/broker/<provider id>/endpoint`. The `<provider id>` is the identifier graal returns at creation (step 4.1): the Keycloak alias is the graal identifier (`KeycloakFederation`). First create the provider at graal to learn the identifier, then fill in the URI on your side. The name of the tenant's realm is given by `graal login` (see §6) or by your graal contact.
3. Generate a **client secret**. Note the client identifier, the secret, and the address of the discovery document (`…/.well-known/openid-configuration`).
4. Scopes: `openid`, `profile`, `email`. Have the **`preferred_username`** claim issued in the ID token (see §5).

### 3.2 SAML 2.0 (ADFS, Entra ID, Okta)

1. Declare graal as a **relying party** (ADFS) or **SAML enterprise application** (Entra, Okta). The assertion consumer service (ACS) URL and the entity identifier are those Keycloak generates for the provider; they are read from the service metadata that Keycloak publishes for the realm. This way of reading them has not been replayed: **not verified**.
2. Issue as the name identifier (NameID) the email address or the login name, **not** an opaque identifier (see §5).
3. Take the address of the IdP's **federation metadata** (ADFS: `https://<host>/FederationMetadata/2007-06/FederationMetadata.xml`, according to the Microsoft documentation: not re-verified today) or, failing that, the sign-in URL, the entity identifier and the signing certificate.

## 4. Steps on the graal side: a tenant administrator

You must hold the tenant's Tenant Administrator role. The function goes through the console ("Identity providers" screen), the REST contract or the MCP tool. The bodies below are those that `IdentityProviderTypes#problem` validates before any call to Keycloak. An unknown `metadata` key is refused (typo) with the code `IDENTITY_PROVIDER_INVALID`.

### 4.1 OIDC

`POST /identity-providers` (header `X-Tenant: <tenant>`)

```json
{
  "type": "oidc",
  "name": "Company (Entra ID)",
  "client_id": "<identifier client>",
  "client_secret": "<secret client>",
  "metadata": { "discovery_url": "https://login.microsoftonline.com/<directory>/v2.0/.well-known/openid-configuration" }
}
```

Required: `client_id`, `client_secret`, and `metadata.discovery_url` **or** `authorization_url` + `token_url`. Optional keys: `issuer`, `jwks_url`, `userinfo_url`, `logout_url`, `default_scope`, `sync_mode`. Keycloak imports the discovery, explicit keys take precedence; PKCE (S256) is on by default.

### 4.2 SAML

```json
{
  "type": "saml",
  "name": "Company (ADFS)",
  "metadata": {
    "metadata_url": "https://<adfs>/FederationMetadata/2007-06/FederationMetadata.xml",
    "name_id_format": "urn:oasis:names:tc:SAML:1.1:nameid-format:emailAddress"
  }
}
```

Required: `metadata.metadata_url` **or** `sso_url` + `entity_id`. Optional: `slo_url`, `signing_certificate`, `name_id_format` (default set by graal: `persistent`), `principal_type` (`SUBJECT`, `ATTRIBUTE`, `FRIENDLY_ATTRIBUTE`, default `SUBJECT`), `principal_attribute`, `want_assertions_signed`, `validate_signature`, `sync_mode`. As soon as a certificate is known, the signature is verified.

### 4.3 What graal sets in Keycloak

According to `KeycloakFederation`: provider enabled, `first broker login`, **no** trust granted to the email address (`trustEmail` false), IdP token not kept, no automatic redirect (`authenticateByDefault` false), no profile update form at first sign-in. The user therefore sees, on the realm's sign-in page, a button bearing the provider's name. That Keycloak gives a click-free journey there for your Windows session is **not verified**.

SCIM access (advance provisioning of accounts from Entra, linked to the IdP by the `oid`) is described by [ADR 0121](../adr/0121-scim-provisioning-of-tenant-users-and-groups.md), with status "proposed" at the date of this guide; it is optional for SSO.

## 5. Attributes: `preferred_username` and the Kerberos principal

If you have a KDC managed by graal (case 2 of ADR 0114), the user's name becomes their **Kerberos principal**. The rule is that of `KerberosUserSso.normalise`, applied to the `preferred_username` of the token Keycloak issues for your user:

| Step | Rule |
|---|---|
| 1 | lowercase, accents removed |
| 2 | the single `@` of an address becomes `-`: `Alice@Acme.fr` gives `alice-acme.fr` |
| 3 | any other character outside `[a-z0-9._-]` (space, second `@`, non-Latin letter) is **refused**, not rewritten |
| 4 | must match `^[a-z][a-z0-9._-]{0,63}$` and not equal `krbtgt`, `kadmin`, `kiprop`, `changepw`, `history` |
| Otherwise | 400 `KERBEROS_USER_NAME_INVALID` |

Consequences to know:

- **The name is fixed** at the first `graal kinit`, attached to the user's `sub` in the tenant. If the UPN changes later, the principal does not change. A name already taken by another `sub` gives 409 `KERBEROS_USER_NAME_TAKEN`.
- So choose **a stable identifier** (UPN or `sAMAccountName`) and not an opaque one (GUID, `oid`, persistent NameID): a GUID starting with a digit is refused.
- On the IdP side: Entra v2 issues `preferred_username` (usually the UPN). ADFS requires a claim rule to issue it. Okta is configured through its "claims". **Not verified** for each.
- **Measured on 2026-11-26** (test bench `dev/smoke/sso-spnego.sh`, the real class compiled from `backend/`): a `preferred_username` `alice` gives the principal `alice@<managed KDC REALM>`; `Bob.Martin`, which Keycloak returned as `bob.martin`, gives `bob.martin@…`; a `preferred_username` that was a full principal `alice@AD.SSO.TEST` would give `alice-ad.sso.test`. This `preferred_username` came from a Keycloak Kerberos federation, not from an OIDC or SAML IdP.
- Between the IdP and the graal token, Keycloak builds its own username at first sign-in. According to the Keycloak documentation, the OIDC provider takes the `preferred_username` claim, the SAML provider the name identifier (NameID) as configured by `principal_type`; **this derivation has not been checked here** (the page consulted does not detail it): **not verified**. Check with a test account, before any rollout, what `graal whoami` and the token's `preferred_username` say.

## 6. Then obtaining a Kerberos ticket: `graal kinit`

With a managed KDC whose `sso_users` option is enabled, the user obtains a TGT from the managed KDC **through their SSO**, without a Kerberos password (lot KG2, ADR 0114):

```sh
graal login --url https://app.graal.systems --tenant <tenant>   # device flow: opens the browser, goes through your IdP
eval "$(graal kinit)"                                              # TGT of 8 h at most, FILE: cache on the workstation
graal whoami
```

Sign-in happens on the tenant's realm: if that realm federates your IdP, the sign-in page you open takes you there. What is proven (ADR 0114, clarification of 2026-11-09): `graal login` by device flow against a test Keycloak 26.7.4, realm form then consent; **`graal login` through a federated IdP has not been run**: not verified. Run on 2026-11-27 in the neighboring single-tenant case: device flow approved in the SPNEGO session of Keycloak itself, without a password form, then `graal kinit` (fake graal-api, real managed KDC) — [single-tenant guide](sso-windows-single-tenant.md) §9. The workstation must provide MIT Kerberos 1.13 or later with PKINIT.

## 7. Limitations (stated frankly, as of 2026-11-25)

| # | Limitation | Why / workaround |
|---|---|---|
| 1 | **The provider's attribute mappers cannot be configured through graal.** No call of the contract creates a Keycloak mapper (no `IdentityProviderMapper` code in `backend/app/src/main`): neither claim renaming nor username template. | Have the IdP issue the expected claim or attribute (§5). A per-provider attribute function would be an additive change to the contract; it is not announced, hence no line in the registry of gaps. |
| 2 | **A single button, no automatic redirect.** `authenticateByDefault` is set to false. | The user clicks the provider. No `kc_idp_hint` on the tenant side (the console only sends it for the `admin` realm). |
| 3 | **The realm's Keycloak administration page is not open to the tenant.** `/admin` serves the platform's `master` realm. | Everything goes through the graal API; a request outside the API goes through your graal contact. |
| 4 | **No SPNEGO or keytab at graal in SaaS** (ADR 0114, decision 7). | This is intentional: the customer's IdP carries Windows SSO. |
| 5 | **No proof against a real Entra ID, ADFS or Okta**, nor of `graal kinit` through a federated IdP, nor of a real browser (Edge, Chrome). The only SPNEGO run is Keycloak's against Samba AD, in Docker (2026-11-26, single-tenant case). | To be replayed with a pilot customer before committing, even in a quote (`v1-scope.md` §9). |
| 6 | Existing accounts: automatic linking by email address is not open (`trustEmail` false). The exact behavior on the first pass of an already existing user has not been run. | **Not verified**. |

## 8. Sources

| Fact | Source | Consulted |
|---|---|---|
| Routes, permissions, types, keys, explicit refusals | code of `main`: `IdentityProviderTypes`, `IdentityProviderHandler`, `IdentityProviderManager`, `KeycloakFederation`, `merged.yaml` | 2026-11-25 |
| Principal rule | `KerberosUserSso#normalise` | 2026-11-25 |
| `preferred_username` lowercase, principal derived by `normalise` | test bench `dev/smoke/sso-spnego.sh` (Keycloak 26.7.5, Samba AD 4.20.6) | 2026-11-26 |
| `graal login` / `graal kinit` flow | `web/apps/cli/src/cli.ts`; ADR 0114 (clarifications of 2026-11-09 and later) | 2026-11-25 |
| OIDC and SAML brokering, Kerberos "bridge" in Keycloak 26.7.5 | https://www.keycloak.org/docs/26.7.5/server_admin/index.html (sections "Integrating identity providers", "First login flow") | 2026-11-25 |
| Entra ID Seamless SSO / PRT, ADFS, Okta | their vendors' documentation, **not consulted for this guide** | — |
