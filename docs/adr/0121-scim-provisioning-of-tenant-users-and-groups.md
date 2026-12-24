# ADR 0121 — SCIM provisioning of a tenant's users and groups

**Date**: 2026-11-16 · **Status**: proposed · **Scope**: backend (IAM, security), console (identity providers,
project members), contract (additive) ·
**Completes**: F8.8 (identity providers of a tenant, `IdentityProviderTypes`), the "platform administrator"
federation of a tenant realm (2026-11-02).

## Context

Vincent's request of 2026-11-16: **give a collaborator a role on a project BEFORE their first sign-in**, from
the console, and have people arrive **through SCIM** from the customer's directory (Microsoft Entra first).

What exists: a tenant has its Keycloak realm and its identity providers (`POST /identity-providers`, types
`oidc`, `saml`, `ldap`, social ones including `microsoft`). A graal user (`s_iam.user`) only exists after their **first
sign-in** (`UserManager#findUserByRemoteUserId` → `getAlternate`: imported from Keycloak, `origin = sso`). The
"Project › Members › Add" form (`GrantForm`, `POST /assignments`) therefore only offers people who have already come. graal
groups (`s_iam.group`, `group_member`) receive roles like a user.

Measured in prod on 2026-11-15 (tenant `example`, project `client360`): no way to prepare access for eight
people; worked around by an operations script (Keycloak account created and **linked** to the `microsoft` IdP by the Entra
oid, import through `GET /remote/users/{id}`, then `POST /assignments`). This script proves the mechanism; this ADR puts it
into the product.

Second observation: the lead of a project (Project Owner, `/project/*` hence `/project/grant`) cannot use the
form: the list of people (`GET /users`) and of groups requires `/user/read` on the tenant, which comes with
**Tenant Member** — which also grants reading the whole tenant (jobs, secrets, warehouses…).

## Decision

1. **A SCIM 2.0 server per tenant** (RFC 7643/7644, the profile Microsoft Entra uses), under
   `/api/v1/scim/v2/{tenantId}/`: `Users` (GET list with `filter`, `startIndex`, `count`; GET, POST, PUT, PATCH,
   DELETE by id), `Groups` (same), `ServiceProviderConfig`, `ResourceTypes`, `Schemas`. Media types
   `application/scim+json` (and `application/json`, accepted as input). Errors in SCIM format
   (`urn:ietf:params:scim:api:messages:2.0:Error`, `status`, `scimType`, `detail`).
   - **Outside the JWT security scheme**, like a trigger's webhook: the route is public in the chain
     (`PUBLIC_MATCHER` and `TOKEN_PASSTHROUGH_MATCHER`), and the handler is what requires
     `Authorization: Bearer <tenant SCIM token>`. Any refusal (unknown tenant, SCIM not armed, token missing or
     wrong) returns the **same SCIM 401**, in constant time. Bounded body (1 MiB), bounded `count` (100 per page).
   - Switched off by a flag (`graal.iam.scim.enabled`, true by default): **501 `feature_disabled`** (cut contract).
2. **A tenant's SCIM token**: random (256 bits), prefixed `graal_scim_`, shown **only once** at its
   creation; only its SHA-256 fingerprint is kept (`s_iam.scim_configuration`, one row per tenant: fingerprint,
   last four characters, linking IdP, creation, rotation and last-use dates). Administered by
   the Tenant Administrator (`/tenant/admin`): `GET /scim/configuration`, `PUT /scim/configuration` (linking IdP),
   `POST /scim/configuration/token` (creates or rotates: the old one stops immediately), `DELETE /scim/configuration`
   (disarms: no token accepted anymore; provisioned accounts remain).
3. **A SCIM user is a real account of the tenant, ready before sign-in**:
   - Keycloak account in the realm, **without a password**, `emailVerified`, and — if a linking IdP is chosen —
     **federated link** `(IdP alias, externalId)`. For the `microsoft` IdP, the identity Keycloak receives from Graph
     (`/v1.0/me`, field `id`) is the Entra **objectId**: the SCIM `externalId` must carry it (Entra mapping
     `objectId → externalId`, documented in the console). The first sign-in then opens THIS account, without a linking
     step;
   - graal record `s_iam.user` created right away, `origin = scim`, `externalId` in `metadata`;
   - **adoption**: a `POST /Users` whose `userName` or address matches an existing account of the tenant
     (come through SSO or prepared by hand) adopts it instead of creating a duplicate — unless it is already linked to
     ANOTHER identity of the linking IdP (409 `uniqueness`);
   - `active: false` → Keycloak account disabled and record `locked`; `DELETE` → account deleted, its role
     assignments forgotten (`forgetPrincipal`).
4. **A SCIM group is a graal group managed by the directory**: `metadata.origin = scim`, `externalId` kept; its
   members are set by SCIM (`PATCH` `add`/`remove`/`replace` of `members`, Entra forms included:
   uppercase operations, `members[value eq "…"]`). It receives roles like any group. It is **read-only**
   outside SCIM: renaming, deleting, adding or removing a member through the graal API returns 409
   `GROUP_MANAGED_BY_SCIM`. A name already taken by an internal group → 409 `uniqueness` (no group adoption).
5. **A project lead reads the directory, not the tenant**: `GET /users` and `GET /groups` (records anonymized
   as today) are open to whoever holds `/project/grant` on **at least one** project of the tenant, in addition to
   `/user/read` / `/group/read`. No other permission changes. The "Project › Members › Add" form thus becomes
   usable by a Project Owner.
6. **Console**: "SCIM provisioning" section in "Identity providers" (tenant URL, token shown once
   with copy, rotation, disarming, linking IdP, last use, Entra mapping instructions); "SCIM" badge
   on provisioned members and groups; SCIM group read-only; "Add a member" of a project
   offers people and groups, including those who have never signed in.
7. **Audit**: every SCIM write is a tenant audit action, actor `scim`.

## Consequences

- A tenant plugs in Entra (or any SCIM client): enterprise application, automatic provisioning, URL
  `https://<console>/api/v1/scim/v2/<tenantId>`, secret token; scope "assigned users and groups".
- A person removed from the directory is disabled (Entra sends `active: false`) then deleted.
- A prepared account stays without a password: it ONLY opens through the linked IdP.
- A Project Owner's sharing form shows the tenant's names and addresses: that is the directory, already
  visible to any Tenant Member; nothing else of the tenant opens.

## Rejected

- **Creating the graal record at first sign-in only** (current state): forbids preparing access.
- **Linking by address at first sign-in** (Keycloak flow "Automatically set existing user"): depends on a
  modifiable attribute and on an authentication flow modified outside graal; the oid is stable.
- **Giving Tenant Member to the lead**: opens reading of the whole tenant for a directory need.
- **SCIM token = OIDC token of a machine identity**: Entra only sends a long-lived bearer token, no OAuth flow.

## Backend implementation (2026-11-16, branch `feat/scim-locataire`)

Additive contract (`merged.yaml`, tag `scim`): 4 administration operations (`getScimConfiguration`,
`updateScimConfiguration`, `deleteScimConfiguration`, `rotateScimToken`) and 15 public operations (`security: []`) of the
SCIM server; 14 `Scim*` schemas; `SCIM` added to the `AuditPrincipalType` and `AuditActor` enums (§7). Table
`s_iam.scim_configuration` (changeset `iam-updates-1.12-scim`, `1.11` was taken). Flag `graal.iam.scim.enabled`
(`IdentityModule.IamScim`). Clarifications made while writing the code, which the ADR did not settle:

- **The Keycloak 26.7 administration API allows linking an identity already linked to ANOTHER account** (only the
  account × provider uniqueness is enforced; measured against a real Keycloak). The adapter first looks for the holder by
  `idpAlias`/`idpUserId` and refuses (`FEDERATED_IDENTITY_TAKEN` → 409 `uniqueness`): two accounts for the same person
  would make their sign-in ambiguous.
- **A profile update no longer reactivates an account**: `updateUser` set `enabled: true` on every call, so
  that a touch-up of a record in graal would have reopened an account disabled by the directory.
- **A locked account is not adopted** (409 `uniqueness`): it is the administrator of a subscription, which the graal
  API refuses to delete; the directory must not be able to adopt it and then delete it.
- `GET /Users` lists ALL the users of the tenant (Entra matches an existing account by `userName` before
  creating it; `userName eq` also compares the address); a `PATCH`/`PUT` on a non-provisioned account adopts it likewise (link
  and `origin = scim`). `GET /Groups` only shows SCIM groups: an internal group is neither readable, nor modifiable,
  nor deletable through SCIM.
- `active: true` on an adoption does not unlock a record; on a disabled provisioned account, it reactivates
  and unlocks it.
- Attributes graal does not keep (title, phones, addresses, enterprise extension): ignored, not refused (otherwise
  the whole Entra cycle fails). Filters: a single `eq` comparison; any other filter is refused with 400
  `invalidFilter`. The discovery endpoints also require the token.
- Marks set: `User.origin = scim`, `metadata.external_id`, `metadata.scim_user_name`, `metadata.scim_active`,
  `metadata.scim_display_name`; group: `metadata.origin = scim`, `metadata.external_id`. The graal API removes
  `metadata.origin = scim` from a group it creates or modifies (only the SCIM server sets it).
- Audit: `principal_type` and `actor` are `SCIM`, `principal_name` is `scim` (the handler records the actor AFTER
  the token check, `AuditTrail.markActor`; the security chain leaves these requests anonymous).
- The SCIM configuration goes away with the tenant (`TenantDataPurge`): a reused id inherits no token.

## Evidence (2026-11-16)

- `ScimContextTest` (real context, PostgreSQL Testcontainers, Keycloak mocked through the port): identical 401 on 10 refusals
  (no token, wrong or truncated token, tenant JWT, malformed token, `Basic`, unknown tenant, SCIM not armed for B,
  discovery without token), only the fingerprint in the database; administration under `/tenant/admin` only, rotation (the old one
  refused), disarming, unknown or LDAP IdP refused; Entra's connection test; full cycle of a user in Entra's
  forms (boolean as string, `Replace`, without `path`, `emails[type eq "work"].value`, extension ignored), their
  assignments forgotten and the `SCIM` audit line; adoption (in the database, from the realm only), refusal of an account
  linked to another identity, of a locked account, of an identity already linked; groups (members add/remove/replace,
  `members[value eq …]`, unknown member 400, name taken 409, internal group invisible) and 409 `GROUP_MANAGED_BY_SCIM` on
  the four writes of the graal API; 413 and 400 `invalidSyntax`.
- `ScimCutContextTest` and the `graal.iam.scim.enabled` line of `flags/flags.tsv`: cut, 501 `feature_disabled`
  on the administration and on the public server, with or without a token.
- `DirectoryReadContextTest#aProjectLeadReadsTheDirectory` (§5): a Project Owner without Tenant Member reads `/users`,
  `/groups`, `/groups/{id}`, directly or through a group; someone else's record stays closed; a Project Contributor
  does not.
- `KeycloakScimProvisioningLiveTest` (real Keycloak 26.7.4, Docker): an account provisioned WITHOUT a password and linked to
  `(entra, identity)` is the one opened by the FIRST sign-in through the OIDC broker (the token's `sub` is the id
  of the provisioned account, no second account); disabled, it no longer signs in, and a profile update does not
  reactivate it; an identity is linked to only one account.

- The 8 public writes of the SCIM server are declared in `rbac/writes-without-permission.tsv` (401 to a JWT without
  assignment, like a trigger's webhook); `flags/flags.tsv`, `inventory/bean-definitions.txt`,
  `contract/creations-201.tsv` and the Liquibase checksum reference (381 changesets) are updated.
- `./mvnw -T1C verify` on the workstation (2026-11-16): ordinary suite 3,649 tests, 3 red, all from
  `HttpConnectionProbeOAuthTest`, which fails IDENTICALLY on a worktree of `origin/main` on this workstation (the
  workstation's IPv4 address unreachable); guards (`-Dgroups=guard`) 500 tests, 0 red.

## Console implementation (2026-11-16, same branch)

- **"SCIM provisioning" section** under the list of identity providers (`features/access/scim/`), guarded by
  `Can` on `/tenant/admin`: without this permission it does not exist and `GET /scim/configuration` is not requested; a 403
  despite everything is stated in one line, a 501 `feature_disabled` says "disabled on this installation". State (armed /
  not armed), tenant URL to copy (the server's `url`, otherwise console origin + `path`: same host, ADR 0006),
  last four characters and rotation date, last use, linking IdP (the tenant's providers EXCEPT
  LDAP / Active Directory; "None" warns that a provisioned account then cannot be opened by any sign-in), Entra
  instructions in five steps (non-gallery application, automatic mode, URL + secret token, `objectId → externalId`,
  scope "assigned users and groups").
- **The token** is shown only once, in the LOCAL state of the section (`SecretOnce` shared with agent tokens):
  the mutation only returns the `configuration`, nothing of the token enters the cache (proven by
  `scim-section.test.tsx`). First token without confirmation; rotation and disarming confirmed.
- **Marks**: "SCIM" badge (`origin = scim` for a user, `metadata.origin = scim` for a group) in lists
  and details; `metadata.external_id` shown in a member's detail. A SCIM group does not offer deletion (the only
  group write the console exposes) and says so; a 409 `GROUP_MANAGED_BY_SCIM` is translated
  (`delete-messages.ts`). Audit: actor and principal type `SCIM` ("Directory (SCIM)").
- **§5**: `GrantForm` does not condition `GET /users` / `GET /groups` on any permission (evidence: `scim-marks.test.tsx`);
  nothing to change on the console side.

## Not verified

- A real Microsoft Entra: the dialect is the one documented by Microsoft and reproduced by the tests; no real
  provisioning cycle has run against graal. The `microsoft` broker (Graph `/v1.0/me`, field `id` = objectId) is
  replaced in the live proof by an OIDC broker whose `sub` plays the objectId; the `microsoft` mechanism itself
  is that of the operations script of 2026-11-15.
- The console (§6) against the REAL graal-api: only the MSW mocks (`scim-handlers.ts`, validated against the contract) and
  the console tests have exercised it. The contract does not declare the 409 `GROUP_MANAGED_BY_SCIM` on
  `deleteGroupById` / `updateGroup` / `addGroupMember` / `removeGroupMember` (gap named in
  `handlers.contract.test.ts`, to be added on the backend side).
- Status left as "proposed": it moves to "accepted (backend)" when `verify` is green from end to end (CI, where
  `HttpConnectionProbeOAuthTest` does not have this workstation's environment defect).
