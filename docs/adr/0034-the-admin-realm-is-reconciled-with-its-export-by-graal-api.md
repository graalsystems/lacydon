# ADR 0034 — The `admin` realm is reconciled with its versioned export by graal-api, on the leader replica

**Date**: 2026-10-06 · **Status**: proposed · **Scope**: `backend/app` (`iam/keycloak/realmsync`),
`deploy/graal` (mounting the realm ConfigMap), `deploy/keycloak` (realm export) · **Closes**: debt 1 of
`deploy/CLAUDE.md`

## Context

`kc.sh start --import-realm` only imports **absent** realms. After the first startup, any
change to `deploy/keycloak/realm-export.admin.json` — a redirect URI, a theme, a role — was
**silently** ignored: the ConfigMap changed, the live realm did not. The only way was the administration
console, which became the source of truth instead of git.

Ophélie solved the same problem with a PostSync Job, in the application's chart, which replays the export through
the administration API with the backend image.

## Options

| | Option | When it applies | What must be added | Verdict |
|---|---|---|---|---|
| A | PostSync Job in `deploy/keycloak` with `keycloak-config-cli` | on every sync of `graal-keycloak` | a third-party image to copy into Harbor (mirror pipeline, scan, signature), and its "managed" mode to be tamed so that it NEVER touches users or secrets | Set aside: one more image in the supply chain, for a reconciliation graal-api can already do |
| B | PostSync Job in `deploy/graal`, graal-api image (Ophélie's model) | on every sync of `graal`… **not** on that of `graal-keycloak` | a Job | Set aside: the export lives in `deploy/keycloak`. A realm change syncs `graal-keycloak`, not `graal`: the Job would not run when needed. Placing it in `deploy/keycloak` would tie that chart to the tag of the graal-api image |
| C | **graal-api, in a loop, on the leader replica**, reading the export mounted from the `deploy/keycloak` ConfigMap | ≈ 1 min (volume update by the kubelet) + at most `interval` (2 min) after ANY sync that changes the export, whichever chart is synced | an `optional` `configMap` mount in `deploy/graal`, a loop in graal-api | **Adopted** |

## Decision

**Option C.**

1. **Source**: the ConfigMap `graal-keycloak-realm-import` (rendered by `deploy/keycloak`, URLs already substituted
   by the chart), mounted in graal-api at `/etc/graal/keycloak-realm`, **without `subPath`** — the kubelet updates the
   file in place, no pod restarts — and `optional`: without the Keycloak chart, graal-api starts
   and says so at WARN. Properties: `keycloak.realm-sync.file` (`GRAAL_KEYCLOAK_REALM_SYNC_FILE`, empty = off),
   `keycloak.realm-sync.interval` (`GRAAL_KEYCLOAK_REALM_SYNC_INTERVAL`, default `PT2M`). Chart:
   `api.keycloak.realmSync`.
2. **Who**: the **leader** replica, with the SAME election as run tracking (`LeaderElection`, PostgreSQL
   advisory lock). graal-api's existing administration client (provisioning account of the
   `master` realm) provides the token; calls go through the REST administration API in raw JSON (the document read back
   is sent back whole: no loss through a Java representation older than the server).
3. **What** (`RealmReconciler`), configuration only:
   - realm settings (display name, themes, languages, login policy, events, `sslRequired`);
   - realm roles: created if missing, description aligned;
   - existing clients: name, description, enablement, URLs (`rootUrl`, `baseUrl`, `adminUrl`),
     **`redirectUris`, `webOrigins`**, flows (`standardFlow`, `implicitFlow`, `directAccessGrants`,
     `serviceAccounts`), `frontchannelLogout`, and the **attributes named by the export** (added or aligned);
   - an absent **public** client is created; an absent **confidential** client is not (its secret and its
     service account come from the initial import): WARN.
4. **Never**: a user, a password, a client secret, the public/confidential type, SMTP, an
   identity provider, a **deletion** (roles, clients, attributes or URIs absent from the export remain). A
   value that still carries a `${…}` (substituted by Keycloak at import, not by the chart) is never pushed.
5. **Idempotent**: nothing is written when the live state matches; each corrected discrepancy is logged at INFO
   (`realm reconciled with the export: client graal-ui: redirectUris`). Keycloak absent or starting up: WARN, the
   next pass retries.

## Consequences

- **git becomes the source of truth again for the `admin` realm** for the above. A setting changed by hand in
  the console on one of these fields is **reverted** at the next pass — this is intended. The `password` grant of the client
  `graal-ui` (opened by hand by the stack A seed) becomes a chart value, `realm.uiDirectAccessGrants`
  (`false` by default, `true` in `dev/k3d/platform/values/keycloak-local.yaml`).
- **Tenant** realms are not concerned: graal-api creates them itself (`GRAAL_KEYCLOAK_*`).
- A confidential client ADDED to the export after the first import does not appear on its own: creating it (with its
  secret in the vault) remains a manual operation. That is the accepted limit of "never a secret".
- No new object in `deploy/` apart from a `configMap` volume; no new image; neither Secret nor Role.

## What would change our mind

- A need to ALSO reconcile the realm's users, secrets or identity providers: that
  is no longer a configuration reconciliation, and a dedicated tool (`keycloak-config-cli`, copied into
  Harbor through the supply chain) would become the right choice.
- graal-api moved out of Keycloak's namespace (the ConfigMap mount does not cross namespaces).
- An export that grows to the point that a pass every two minutes is costly: move to a file digest
  and only reconcile on change.

## Proof

`RealmReconcilerTest` (6: lists of strings compared as sets — Keycloak returns its languages and URIs in its own order, a changed URI that reaches the realm, secrets/SMTP/attributes set by hand intact,
idempotence, roles never deleted, public client created without `id` or `secret`, confidential never created, `${…}`
never pushed), `KeycloakRealmSyncTest` (simulated Keycloak: real paths of the administration API, token carried,
document sent back whole; nothing outside the leader), and the k3d proof described in `deploy/CLAUDE.md` (debt 1).
