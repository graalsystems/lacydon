# Local Keycloak — realm contract

This file is the **contract** between the local loop (`dev/`), `graal-api` and the React console:
which realms exist, which clients, which roles, and which property `graal-api` receives what.
It also serves as the specification of the dev/prod Keycloak (`deploy/keycloak`).

- Local URL: `http://localhost:8089` (override `GRAAL_KC_PORT`).
- The port is **the same inside and outside**: `KC_HOSTNAME=http://localhost:8089` pins the `iss`
  whatever the access path (host, `host.k3d.internal`, broker backchannel call).
- `admin-realm.json` is imported at first startup (`start-dev --import-realm`,
  `IGNORE_EXISTING` strategy); it contains **no secret**.
  `bootstrap.sh` then sets the secrets and passwords and writes them into `dev/.env` (gitignored).

```sh
docker compose -f dev/compose.yaml up -d --wait   # postgres, keycloak, seaweedfs, mailpit
dev/keycloak/bootstrap.sh                         # secrets → dev/.env, then verification with real tokens
dev/keycloak/bootstrap.sh --rotate                # regenerates everything not imposed by the environment
```

To start from scratch (the realm is only reimported on an empty database):
`docker compose -f dev/compose.yaml down -v && docker compose -f dev/compose.yaml up -d --wait`.

## 1. The three realm levels

| Realm | Origin | Role |
|---|---|---|
| `master` | native Keycloak | Provisioning: it is from there that `graal-api` creates and deletes tenant realms. |
| `admin` | `admin-realm.json` (import) | **Platform** realm. On the database side it corresponds to the `graal-admin` tenant. Holds the admin console, the service accounts and the federation client. |
| `<tenant>` | created at run time by `graal-api` | **One realm per tenant** (model taken from the legacy). Nothing is imported here: see §5. |

## 2. `master` realm — provisioning

| Subject | Type | Permissions | Created by |
|---|---|---|---|
| `admin` (user) | user | `admin` realm role | Keycloak at 1st startup (`KC_BOOTSTRAP_ADMIN_*`) |
| `graal-api-admin` | confidential client, service account, all flows disabled | `admin` realm role | `bootstrap.sh` |

So two paths are open, **at the backend agent's choice**:

- **legacy path** — `admin-cli` + `password` grant with `keycloak.admin.username` / `keycloak.admin.password`
  (this is what `KeycloakConfiguration` does in the old monorepo);
- **target path** — `client_credentials` with `graal-api-admin` (`KeycloakBuilder.grantType(CLIENT_CREDENTIALS)`),
  which avoids carrying a human password around in the configuration.

`bootstrap.sh` fills in both in `dev/.env`. The `admin` role of the `master` realm is required because
provisioning creates **realms** (`create-realm`), then in each realm clients, client scopes,
roles, users and identity providers (`realm-management: manage-realm, manage-clients,
manage-users, manage-identity-providers, manage-events, view-*`).

> In dev we keep the global `admin` role. In prod, tighten it: one service account per target realm
> with only the necessary `realm-management` roles — **open question, cf. §7**.

## 3. `admin` realm — exact content

### Clients

| clientId | Type | Flows | Redirect / origins | Secret in `dev/.env` | What it is for |
|---|---|---|---|---|---|
| `graal-ui` | **public** | code flow, **PKCE `S256` enforced**; implicit, direct grant and device flow off — except `bootstrap.sh --direct-grants` (**dev only**), which opens the `password` grant so that seed, smoke and MCP obtain a user token (`azp=graal-ui`) without a browser: `user_token admin graal-ui platform-admin …` from `dev/lib/common.sh` | `${GRAAL_CONSOLE_URL}/*` (default `http://localhost:5173/*`), webOrigin `${GRAAL_CONSOLE_URL}`; plus `http://localhost:${GRAAL_APP_PORT:-8090}/*` (console of the `app` compose stack), **added by `bootstrap.sh`** and not by the import | — | React console, sign-in of a **platform** administrator. A client of the same name exists in each tenant realm (§5). |
| `graal-seed` | confidential | `client_credentials` only | — | `GRAAL_SEED_CLIENT_SECRET` | Service account of the `dev/seed/` and `dev/smoke/` scripts. `platform-admin` realm role. |
| `graal-internal` | confidential | `client_credentials` only | — | `GRAAL_INTERNAL_CLIENT_SECRET` | Replaces by itself the 15 `*-api` clients of the legacy (`code-api`, `iam-api`, `system-api`…): token of the remaining loopback calls (`internal.*`). `platform-admin` realm role. |
| `graal-broker` | confidential | code flow | `${GRAAL_KC_URL}/realms/*` (broker endpoint of all realms) | `KEYCLOAK_FEDERATED_CLIENT_SECRET` | Equivalent of `federated-client`: it is the "upstream" client of the identity provider that `graal-api` sets in each tenant realm (§5). Enables `kc_idp_hint` and `/broker/<alias>/token`. |

### Roles

| Role | Scope | Held by |
|---|---|---|
| `platform-admin` | `admin` realm | user `platform-admin`, `service-account-graal-seed`, `service-account-graal-internal` |

**Deliberate difference from the legacy**: the old backend read **no** role from the token — all authorization
came from the Postgres tables (`role`, `permission`, `role_assignment`), and a client token of a tenant realm
obtained everything (`AbstractRbacService.hasPermission`, known `TODO`, S3 fix of the plan). We therefore introduce
`platform-admin` as the **access role of the administration API**: `graal-api` must require it on the tokens
of the `admin` realm once the fix is made. Business roles (`Tenant Administrator`, `Project Contributor`…)
**stay in the database**, not in Keycloak.

### Users

| User | Password | Roles |
|---|---|---|
| `platform-admin` (`platform-admin@graal.test`) | `PLATFORM_ADMIN_PASSWORD` in `dev/.env` | `platform-admin` |

### Realm settings

`fr` by default (`fr`, `en`), registration closed, password reset open,
brute-force protection enabled (`failureFactor: 10`), events enabled (`jboss-logging`, 7 d) + admin events,
SMTP → `mailpit:1025` (`no-reply@graal.test`), so **all dev mail arrives at http://localhost:8025**.

## 4. `graal-api` properties ↔ `dev/.env` keys

`bootstrap.sh` writes this whole table into `dev/.env`. To run `graal-api` on the host:
`set -a; . dev/.env; set +a`.

| `graal-api` property | `dev/.env` key | Local value |
|---|---|---|
| `keycloak.auth-endpoint` | `KEYCLOAK_URL` | `http://localhost:8089` (no trailing `/`) |
| `keycloak.auth-endpoint-internal` | `KEYCLOAK_URL_INTERNAL` | `http://host.k3d.internal:8089` (seen from a k3d pod) |
| `keycloak.issuers` | `KEYCLOAK_ISSUERS` | `http://localhost:8089` — CSV list of origins; the expected `iss` is `<origin>/realms/<realm>` |
| `keycloak.admin.realm` | `KEYCLOAK_ADMIN_REALM` | `master` |
| `keycloak.admin.client-id` | `KEYCLOAK_ADMIN_CLIENT_ID` | `admin-cli` (legacy path, `password` grant) |
| `keycloak.admin.username` | `KEYCLOAK_ADMIN_USERNAME` | `admin` (default `KC_ADMIN_USER`) |
| `keycloak.admin.password` | `KEYCLOAK_ADMIN_PASSWORD` | default `KC_ADMIN_PASSWORD` |
| `keycloak.admin.client-secret` *(to be created if target path)* | `KEYCLOAK_ADMIN_CLIENT_SECRET` | secret of `master/graal-api-admin` |
| — *(id of the target path)* | `KEYCLOAK_ADMIN_SERVICE_CLIENT_ID` | `graal-api-admin` |
| `keycloak.ui-client-id` | `KEYCLOAK_UI_CLIENT_ID` | `graal-ui` |
| `keycloak.proxy-client-id` | `KEYCLOAK_PROXY_CLIENT_ID` | `proxy` |
| `keycloak.federated-client-id` | `KEYCLOAK_FEDERATED_CLIENT_ID` | `graal-broker` |
| `keycloak.federated-client-secret` | `KEYCLOAK_FEDERATED_CLIENT_SECRET` | secret of `admin/graal-broker` |
| `internal.client-id` | `GRAAL_INTERNAL_CLIENT_ID` | `graal-internal` |
| `internal.client-secret` | `GRAAL_INTERNAL_CLIENT_SECRET` | secret of `admin/graal-internal` |
| `internal.access-token-uri` | `INTERNAL_ACCESS_TOKEN_URI` | `http://localhost:8089/realms/admin/protocol/openid-connect/token` |
| *(platform realm)* | `GRAAL_ADMIN_REALM` | `admin` — `graal-admin` tenant in the database |
| `smtp.host` / `smtp.port` | *(not generated)* | `mailpit` / `1025` on the compose network, `localhost` / `1025` from the host |

The legacy `keycloak.auto-load` (**deletes then recreates all realms at startup**) has no equivalent here:
the local loop imports `admin-realm.json` once and lets `dev/seed/` create the tenants. Leave it at `false`.

React console (`web/apps/console`): issuer `http://localhost:8089/realms/<realm>`, `client_id=graal-ui`,
`response_type=code` + PKCE `S256`, `redirect_uri=http://localhost:5173/*`. The realm comes from the **public
tenant → realm lookup** of `graal-api`, not from a build variable.

## 5. What `graal-api` must create in each tenant realm

None of this is in `admin-realm.json`: it is the provisioning (ported `KeycloakTenantIdentityAdapter`).
Taken from the legacy, to be kept so that authentication works end to end:

1. the realm itself: SMTP, brute-force protection, theme, `resetPasswordAllowed`, events (`LOGIN`, `LOGIN_ERROR`,
   `LOGOUT`, `UPDATE_PASSWORD`, `RESET_PASSWORD` are read by the audit logs);
2. public client **`graal-ui`** — code flow; **add `pkce.code.challenge.method: S256`**, which the legacy
   did not set; tighten `redirectUris` / `webOrigins` to the real URL of the console (the legacy put `*`);
3. confidential client **`proxy`** (oauth2-proxy of the workspaces), with the `groups` mappers
   (`oidc-group-membership-mapper`, `full.path=true`) and audience (`oidc-audience-mapper` on `proxy`);
   its secret is stored in the tenant metadata;
4. client scope **`broker_read_token`** (`oidc-usermodel-client-role-mapper` mapper on the `broker` client),
   added to the default scopes of `graal-ui`;
5. identity provider **alias `admin`** (`providerId: keycloak-oidc`, `storeToken: true`,
   `addReadTokenRoleOnCreate: true`, `syncMode: IMPORT`, `hideOnLoginPage: true`) pointing to
   `graal-broker` of the `admin` realm → it is what feeds `/realms/<realm>/broker/<alias>/token`
   and the "platform administrator" elevation;
6. realm role `require_otp_role` (the OTP flow remained a TODO in the legacy).

## 6. What a token must carry

| Item | Expected |
|---|---|
| `iss` | `<origin from keycloak.issuers>/realms/<realm>` |
| `azp` | `graal-ui` for a user; the client id for a machine call |
| `X-Tenant` (HTTP header) | the tenant identifier — **it is what** chooses the realm, not the subdomain |
| `realm_access.roles` | `platform-admin` for administration calls (new, cf. §3) |

Two issuers are accepted on the same request: that of the tenant realm and that of the `admin` realm
(the legacy does it via `CompositeJwtDecoder` / `JwtMultiIssuersValidator`).

## 7. Open points

- Should provisioning move from `admin-cli` + password to `client_credentials` on
  `graal-api-admin`? (both are ready in `dev/.env`);
- exact scope of `platform-admin`: a single realm role, or one role per domain (`tenants`, `capacity`, `runtimes`);
- in prod, replace the `admin` role of the `master` realm with targeted `realm-management` roles;
- tenant realms: one realm per tenant (legacy) or groups in a single realm? The as-is port
  keeps one realm per tenant.

### Questions asked to the backend agent at J1 (awaiting an answer at S1/S2)

Beyond the points above, the local loop expects four decisions from the backend:

- **`internal.*`**: a single `graal-internal` client for all the remaining loopback calls (this is
  what is created), or several? It replaces by itself the 15 `*-api` clients of the legacy.
- **`keycloak.issuers`**: `KC_HOSTNAME` pins the `iss` to `http://localhost:8089` whatever the
  access path, so a single origin is enough. To be confirmed that the backend does not rely on a
  different `iss` seen from a k3d pod.
- **Postgres schemas**: `dev/postgres/init/` creates `s_system, s_tenant, s_iam, s_support,
  s_billing, s_notification, s_code, s_meta, s_firewall, s_lowcode` (10, checked by smoke I1).
  Is any missing? Reminder of the plan: force `drop-first: false`, and
  `R2DbcInvoiceRepositoryAdapterImpl` points at `s_system` instead of `s_billing`.
- **Kubernetes verbs**: the `graal-scheduler` Role is deliberately limited to `graal-run` — no
  `create namespaces`, no `serviceaccounts`, no `rolebindings`, no `update jobs`. If a
  ported adapter needs a refused verb, say so: the RBAC check of `up.sh` will otherwise
  fail, and that is intended.

Two deliverables remain to be assigned: the smoke checks **A1–A9 / R1–R3** (reserved
slots in `dev/smoke/smoke.sh`, counted as failures under `--strict`) expect from the backend the
exact URLs and codes as well as the management port; and **`dev/seed/seed.py`**, which needs
a tenant to be creatable.
