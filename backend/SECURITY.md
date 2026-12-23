# backend/SECURITY.md — S3: the RBAC fix, agent identity, the contract

Follow-up to [`IMPORT.md`](IMPORT.md) (S0), [`UPGRADE.md`](UPGRADE.md) (S1) and
[`COLLAPSE.md`](COLLAPSE.md) (S2). Flag inventory: [`FLAGS.md`](FLAGS.md).
Contract decisions: [`../docs/adr/0014-s3-contract-decisions.md`](../docs/adr/0014-s3-contract-decisions.md).

> ## To be read first, by everyone
>
> **Until this commit, `graal-api` had no security of its own.** `GraalSecurityConfig` carried
> only `@Slf4j` and `@EnableWebFluxSecurity`. In Spring Security 6, that annotation carried
> `@Configuration` as a meta-annotation; **in 7.1.1 it no longer does** (checked with `javap` on
> `spring-security-config-7.1.1.jar`). So the class was not a candidate for component
> scanning, its `springSecurityFilterChain` bean did not exist, and **Spring Boot supplied its
> default chain instead**: `httpBasic`, CSRF on, `anyExchange().authenticated()`.
>
> What this means, concretely, for the other workstreams:
>
> | Belief | Reality before this commit |
> |---|---|
> | "the public routes of `PUBLIC_MATCHER` are open" | none of them was — `GET /tenants/{id}?attribute=realm` answered 401 `WWW-Authenticate: Basic` |
> | "the API validates tokens against the tenant's realm" | no: it asked for an HTTP Basic password |
> | "the RBAC fix protects against agents" | it was never reached |
> | "a POST without a token will be refused with 401" | it was refused with **403, by the CSRF filter** |
>
> None of this produced any error at startup, and `/actuator/health` answered UP. This is
> exactly the failure mode the plan feared for `spring.factories`: a part that
> silently disappears on upgrade. **One annotation**; the detail is in §7.2.
>
> Two other findings of the same kind, same commit: four master changelogs referenced
> files that never existed (§7.1), and `PlatformDefaultConfig.metadatas` was `null`, so
> **every tenant read threw an NPE** (§7.3).

## 1. The RBAC hole, and what it let through

`AbstractRbacService.hasPermission` answered `Mono.just(true)` to **every** token of type
`CLIENT`, under a comment `// TODO check the permissions of the identity!!!!`:

```java
if (AuthenticationType.CLIENT.equals(authentication.getType())) {
    if (iss.endsWith("/realms/" + ADMIN_REALM)) return Mono.just(true);
    // TODO check the permissions of the identity!!!!
    return Mono.just(true);          // <-- any client of a TENANT realm
}
```

Who fell into this `return`: **any confidential client of a tenant realm that does not emit
a `user` claim** — an MCP agent, the workspaces' `proxy` client,
any client created by hand in Keycloak by a realm administrator. These
tokens obtained **all** permissions on **all** of the tenant's resources.

`GRAAL_MCP_PROJECT_ID` on the MCP server side is a **client** guardrail, not a security
boundary: it limits what the agent *asks for*, not what it *can do*.

### What the fix does

Three paths, and only three:

| Case | Decision | Why |
|---|---|---|
| `isAdmin` | granted | The flag is only set by the resolver, after resolving the subject among the users of the `graal-admin` tenant |
| Machine token of the **platform** realm (`iss` = `…/realms/admin`) **and** carrying the `platform-admin` realm role | granted | Internal calls (`graal-internal`, `graal-seed`). The role comes from `dev/keycloak/README.md` §3; `graal.security.rbac.admin-realm-role`, empty = legacy behavior |
| Everything else, **machine token of a tenant realm included** | assignments in the database | `principal_type` / `principal_id`, exactly like a user |

For a machine token without a user, `principal_id` is the token's `azp` (failing that, its
`sub`). For a "graal Application" created by `POST /applications`, `azp` **is** its
identifier: an assignment `('client', <application id>)` gives it its permissions.

### What does not change

A **graal Application** created by `POST /applications` carries a mapper that pins the
`user` claim to its owner. The resolver therefore classifies it as `USER`, and it
inherits that owner's permissions — the legacy model, kept, and already bounded by the
database. It is the client **without** that claim that had no bound.

### The proof

`RbacIT` (`shared/rbac-security`), 15 tests. Assignment resolution is replaced
by an in-memory table that **records every `(principal_type, principal_id)` pair
queried**: the test proves not only the refusal, but **under which identity** the
question was asked. It also covers the actual refusal of the operation
(`doIfPermission` raises `UNAUTHORIZED` and the side effect does not happen), the issuer that
looks like the platform realm without being it (`…/realms/not-admin`), and the two unchanged
paths (platform administrator, user).

> `**/*IT.java` was added to surefire's `includes`. Without that line, the plan names
> `RbacIT`, `SecurityChainIT` and `MigrationsIT` as files that would be **compiled and
> never run** — a green test that does not run is worse than no test.

## 2. The second defect of the same method, undocumented until now

`assignForCurrentUser` called:

```java
assign(tenant, principalType, principalId, roleId, resourceType, resourceId);
```

against a signature:

```java
assign(Tenant tenant, String roleId, String principalType, String principalId, …);
```

Three arguments shifted by one. Every automatic assignment — `project-owner`,
`bucket-owner`, `experiment-owner`, `workspace-owner`, `device-owner`, `enrollment-owner`,
`stream-owner` — therefore went into the database with `role_id = "user"`,
`principal_type = <user id>` and `principal_id = "project-owner"`. A row that
`findPermissionsForPrincipalAndResource`, which filters on `principal_type` / `principal_id`,
**never finds**.

Consequence: the creator of a project had no permission on what they had just created.
Invisible as long as the hole above granted everything, and **revealed** by closing it.

## 3. The four other mandatory fixes

| # | Fix | State found | Proof |
|---|---|---|---|
| 1 | `drop-first` | Already `false` everywhere (S2). What was missing was the test | `LiquibaseNeverDropsFirstTest`: sweeps the whole repository (`.yml`, `.yaml`, `.properties`, `.java`), refuses `drop-first: true` and `setDropFirst(true)`, **whatever the profile** — where the `ProtectedLiquibaseConfiguration` guardrail only covers `dev`/`beta`/`prod`. A non-vacuity assertion checks that at least 10 files still declare the property |
| 2 | Wrong schema | **4 occurrences**, not 1: `insert into s_system.invoice_item`, `delete from s_system.transaction`, `delete from s_system.subscription`, plus a commented-out line. All four tables live in `s_billing` | `StorageSchemaIsolationTest`: each of the 9 storage modules only names its own schema |
| 3 | `Mono.just(null)` | 21 occurrences, all in `R2dbcActivityRepositoryAdapterImpl`. `Mono.just(null)` throws an NPE **at construction**, hence from the caller's stack, out of reach of any `onErrorResume` — and these methods are called as a side effect on every creation of a run, project or bucket | Reflection test over the 21 methods: all complete empty |
| 4 | Payment method gate | It was not "disabled by config": it was **armed with no way to disarm it**, on a feature (Stripe) removed from the v1 scope, with as its only adapter a Feign client looping back on itself. Every run ended in `NO_VALID_PAYMENT_METHOD` | `graal.billing.payment-method-gate.enabled`, `false` by default. `PaymentMethodGateTest`: off ⇒ the adapter is not even called; armed ⇒ the refusal comes back. The three managers that carry the guard (`JobManager`, `DataWarehouseManager`, `StreamManager`) share the same flag |

## 4. The `graal` seed context

No legacy context was usable:

- **`prod` is broken**: the changelogs reference **47** CSVs per context, `data/prod/`
  contains **17** of them. **30** are missing (14 iam, 14 system, 2 billing), and a `loadUpdateData`
  on a missing file makes the migration fail.
- **`local`, `dev`, `staging`, `beta`** carry the legacy demo tenants
  (`platform-demo-azure`, `platform-bka-internal`…), users with passwords,
  secrets, and `${S3_ACCESS_KEY_ID}` values that **Liquibase does not substitute** (these are
  *changelog parameters*, not the environment — `ENV.md` §4.1): the literal string
  would go into the database.

`graal` contains **only reference data**: the 31 roles and their 86
permissions (plus the 6 updates), the 21 instance types, the 10 runtime versions,
the 25 default and per-SKU-tier quotas, and the platform tenant `graal-admin`.
Everything else is a **header-only** file: present, so that the migration passes;
empty, so that it invents nothing.

`SeedGraalContextTest` checks the 47 files, the absence of any `${`, the absence of the
demo tenants, that the secret and demo tables are empty, that the reference
tables are not, and that the context is declared in the 9 master changelogs.

## 5. Keycloak: agent identity and three hardenings

| # | Subject | Before | After |
|---|---|---|---|
| 1 | **The tenant's "graal Application"** | Provisioning created `graal-ui`, `proxy`, the broker scope and the identity provider. **Nothing for an agent** — act 7 had no identity | Confidential `client_credentials` client (`keycloak.agent-client-id`, default `graal-agent`), with no interactive flow, carrying the pinned `tenant` claim and **no `user` claim**. It acts on behalf of nobody, hence **zero permissions** until explicitly assigned. Its secret goes into the tenant metadata, like that of `proxy` |
| 2 | **Identity provider alias** | Alias `admin`, display name `keycloak-admin`; the resolver called `/realms/<realm>/broker/**keycloak-admin**/token`. Keycloak routes on the **alias**: silent 404, and the "platform administrator" elevation in a tenant realm could never work | `SharedConstants.ADMIN_IDP_ALIAS`, referenced on both sides |
| 3 | **`graal-ui`** | `redirectUris: ["*"]`, `webOrigins: ["*"]`, ROPC enabled, **no PKCE** | PKCE `S256` enforced (`dev/keycloak/README.md` §5.2), implicit and device off, ROPC off by default (`keycloak.ui-direct-access-grants`), URIs taken from `keycloak.ui-redirect-uris`. Not configured: `*` is kept — but with a **WARN**, not silently |
| 4 | **JWKS decoder** | `JwtDecoders.fromIssuerLocation(publicUrl)`: the pod went out through the ingress to read a public document of its own platform | `keycloak.jwks-endpoint` separates the URL that *identifies* the issuer (public, validated by `keycloak.issuers`) from the one through which the pod *reaches* it. The route changes, the accepted issuer never does |

Tests: `KeycloakTenantIdentityAdapterTest` (8), `JwksAndIssuersTest` (5).

## 6. Low-code

| Subject | Decision |
|---|---|
| `RemoteCodeVerifierAdapterImpl` | `POST {LOWCODE_URL}/tasks/actions`, JSON, **without `Authorization` or `X-Tenant`**. The OAuth2 filter is removed, not repointed: the service is ClusterIP and has nothing to verify a token with (ADR 0009). The `source` parameter disappears — it was only used to choose an interpreter, and there was only one |
| `EtlInterpreter.translate()` | `/code?language=` → `/tasks/actions` with `type: code`. Route DEPRECATED on the Python side since 2023-10-31: **2 years and 3 months** late. `lowcode/` can now remove `POST /code` |
| `mode` ≠ `LanguageType` | `LowCodeLanguages` holds the table. `apache_beam` → `beam` (the only real rename); **`ray` refused on input**, with no network call, with an error that names the `mode` field. The scheduler can launch Ray, low-code cannot *generate* its code |

Proof: a real HTTP server (the JDK's, no dependency added) on a real port —
it is the only way to prove the **absence** of the headers.

## 7. What the k3d setup sent back, and what came out of it

Six backend defects were found while bringing up the platform on k3d. Here they are, and what
became of them — four fixed, one traced back to its real cause, one referred to `deploy/`.

### 7.1 "Liquibase does not run, so there is no schema"

The blocker. Three combined causes, detailed in the javadoc of `GraalMigrations`:
`spring.liquibase.enabled: false`, a `ProtectedLiquibaseConfiguration` behind a property that
nobody sets, and **no JDBC DataSource** — the monolith only has an R2DBC connection.

`graal.systems.app.liquibase` runs the **nine** changelogs, one per schema, after an
idempotent `CREATE SCHEMA IF NOT EXISTS`: only one legacy changelog created its schema, and under
the `local` context; on a database provided by the Zalando operator, **nobody** creates them.

Running the image brought out two more defects — invisible until then because
**nothing had ever run these files**:

| Defect | Detail |
|---|---|
| **Four master changelogs reference files that do not exist** | `db.changelog-iam-updates-0-3.xml` and `-0-4.xml` (hyphen instead of dot, and the corresponding files exist under no spelling), `db.changelog-job-updates-0.7.xml`, `db.changelog-{notification,support}-init-data.xml` |
| **All of them omitted the DATA changelogs** | `*-init-data.xml`, `*-updates-*-data.xml`: that is, the whole seed — roles, permissions, instance types, quotas |

Why nobody had seen it: these masters live in the **storage modules** and
were only exercised by the integration tests, themselves disabled
(`skip.integration.tests=true`). The legacy actually ran the chain of
`<svc>/server/…/db.changelog-master.xml`, a thin wrapper that includes the files of the storage
module — and **`<svc>/server` is no longer in the monolith**. The nine lists are now
aligned with that chain.

### 7.2 The security chain did not exist

`GraalSecurityConfig` carried only `@Slf4j` and `@EnableWebFluxSecurity`. In Spring Security 6,
`@EnableWebFluxSecurity` carried `@Configuration` as a meta-annotation; **in 7.1.1 it no longer
does** (checked with `javap` on `spring-security-config-7.1.1.jar`: only `@Retention`,
`@Target`, `@Documented`, `@Import` remain). So the class was not a candidate for scanning, its
`springSecurityFilterChain` bean did not exist, and Spring Boot supplied **its default chain**:
`httpBasic`, CSRF on, `anyExchange().authenticated()`.

Measurement before the fix, on the image, against a real database:

```
GET  /api/v1/tenants/graal-admin?attribute=realm  ->  401, WWW-Authenticate: Basic realm="Realm"
POST /api/v1/devices                              ->  403 (CSRF)
```

So it was not "a wrongly declared public route": **the whole multi-realm security of
graal-api was dead code**, and the RBAC fix of §1 with it. One annotation.
`SecurityChainIT` pins the rule, in addition to the public routes themselves.

### 7.3 `PlatformDefaultConfig.metadatas` was `null`

The value came from `platform-tenant.yml`, which the monolith no longer loads. **Every tenant
read** (`R2dbcTenantRegistryAdapterImpl`, the three `*TenantPlatformAdapter`) threw a
`NullPointerException` — hence the login page, and the issuer resolver with it. Initialized
to an empty map: "no platform default".

### 7.4 TLS and SMTP

| Defect | Fix |
|---|---|
| A Zalando database refuses any plaintext connection (`hostnossl all all all reject`) | `?sslMode=${GRAAL_DB_SSL_MODE:prefer}` in the default URL. `prefer` negotiates TLS against Spilo and falls back to plaintext against the bare Postgres of `dev/compose.yaml`. The translation to JDBC renames `sslMode` to `sslmode`: pgjdbc only reads the lowercase one |
| `/actuator/health` DOWN as soon as SMTP is not configured (`mail.smtp.auth: true` hardcoded) | `GRAAL_SMTP_AUTH` / `GRAAL_SMTP_STARTTLS` (`false`), and the mail health check turns on with SMTP (`GRAAL_SMTP_HEALTH_ENABLED`) |

### 7.5 The job template, and what was behind it

The reported defect was "no `securityContext`". The exact cause is broader: **the
scheduler built by itself everything the platform is supposed to provide**, and each of the three
gestures is impossible on the paved road.

| Gesture | Where | Why it is a guaranteed 403 | After |
|---|---|---|---|
| **Creating the Namespace** | `NamespaceUtils.getOrCreateNamespace` — `"tenant-" + tenant.getId()` | `Namespace` is **cluster-scoped**, and the plan says "no cluster-admin permission" | Namespace **received** (`graal.run.namespace` ← `GRAAL_RUN_NAMESPACE`), never created. A single point of correction for the six adapters that called it |
| **Creating a ServiceAccount and a RoleBinding per job** | `KubernetesJobSchedulerAdapter.prepareServiceAccountAndRbac` | The `graal-scheduler` Role forbids `create serviceaccounts` and `rolebindings`. And the RoleBinding targeted the **`edit`** ClusterRole: every user job pod could modify the whole namespace | `graal-runner` SA provided by the platform (`graal.run.service-account`), and `automountServiceAccountToken: false` |
| **Creating a `dockerconfigjson` Secret per job** | same method | `graal-run` **must receive no Secret**: it is the decision that protects against user code going to read the neighbor's keys | Removed. The runtime images live in the **public** Harbor project `graal-runtime` and are pulled anonymously. `runnerImagePullSecret` can still be set for an installation on a private registry |

**Side effect to know about**: `EventWatcher` filtered events on
`namespace.startsWith("tenant-")`. With a single execution namespace, that test is false for
**all** events: the watcher would have ignored everything and no run would ever have changed state.
It now queries `NamespaceUtils.isRunNamespace`. `RunNamespaceTest` covers both
conventions.

The `securityContext` itself is in §5. The metrics sidecar is off: it pushed to
VictoriaMetrics (removed from the scope), carried two secrets **on the container's
command line**, and did `curl -k`.

### 7.6 The variable dictionary

`backend/ENV.md` §2 now tells the truth, key by key. Two duplicates fixed on the application side
(`GRAAL_SMTP_USER` / `GRAAL_SMTP_USERNAME`, `GRAAL_SMTP_NAMESERVERS` / `GRAAL_DNS_RESOLVERS`).
The rest is to be aligned on the chart side, as decided.

### 7.7 What was measured, for real

Image `graal-api:s3-security`, `docker run --read-only --user 10001:10001 --tmpfs /tmp`, against a
blank PostgreSQL 16:

| Check | Result |
|---|---|
| Startup | `Started GraalApplication in 14.0 seconds` |
| Migrations | 9 changelogs run, **8 schemas, 76 tables** |
| `graal` seed | 49 roles, 118 permissions, 18 instance types, 1 tenant — **0 users, 0 secrets** |
| `/actuator/health/liveness` · `/readiness` | 200 · 200 |
| `GET /api/v1/tenants/graal-admin?attribute=realm` | **200**, `{"realm":"admin","description":"Admin tenant","name":"Admin tenant","id":"graal-admin"}` |
| Unknown tenant, same route | **404** |
| `GET /api/v1/projects`, `/jobs`, `/me` | **401**, `WWW-Authenticate: Bearer` |

Replayed identically after the scheduler fixes (§7.5), with
`GRAAL_RUN_NAMESPACE=graal-run` and `GRAAL_RUNNER_SERVICE_ACCOUNT=graal-runner` set:
same results, `Started GraalApplication in 19.5 s`.

## 8. What is NOT verified

- ~~**Nothing has been confronted with a running Keycloak.**~~ **Done at S5** (§9): the full
  user path was measured on the image, against the Keycloak, Postgres and SeaweedFS of
  `dev/compose.yaml`, with real tokens (`graal-seed`, `graal-ui` of a tenant realm, a
  `client_credentials` Identity, an Application). Still not confronted: the elevation of a platform
  administrator **through the broker** (`(admin)` in the name), and Ceph.
- **No Liquibase migration has been run**: the `graal` context is verified by a
  static analysis of the changelogs and CSVs, not by an `update` on a database.
- **The low-code call has not been confronted with the real service**: the test server is a
  double. The two `EtlInterpreter` tests that require a low-code service on `localhost:8000`
  remain red, as before.
- **`platform-admin` is only required on MACHINE tokens of the platform realm.** It is
  **not** required on the user tokens of that realm: the elevation path through the
  broker (`(admin)` in the name) presents the **tenant** realm token, which does not carry this
  role. Requiring it there would break the elevation. To be reopened once that path has been
  exercised on a real Keycloak.
- **`createProject` answers 201, the contract announces 200.** Not fixed: second addition, to
  be done with the regeneration of the front-end client.

## 9. S5 — the tenant vault and the user path, measured

The detail is in [`../docs/adr/0015-tenant-secrets-are-encrypted-in-the-database.md`](../docs/adr/0015-tenant-secrets-are-encrypted-in-the-database.md)
(the decision) and `../docs/handoff/J3-11.md` (the measurement, command by
command). What to remember here:

| # | Subject | Before | After |
|---|---|---|---|
| 1 | **A tenant's secrets** | Vault (removed): `POST /tenants` → 501; `proxy-client-secret` and `agent-client-secret` **in plaintext** in `s_tenant.tenant.metadata`; `s_iam.identity.secret` in plaintext | Encrypted in the database (AES-256-GCM, per-tenant key derived from `GRAAL_SECRETS_SALT_KEY` by HKDF). Measured: 6 `enc:v1:` values in the database, 0 plaintext; `GET /tenants/{id}` and the list return `***` |
| 2 | **Missing salt** | Variable with no reader | Startup stops, naming the variable (measured on the image) |
| 3 | **`PATCH /tenants/{id}`** | Rewrote in plaintext what the read had opened (true with Vault too) | Reseals by rereading the row: keys sealed in the database stay sealed |
| 4 | **Keycloak provisioning failure** | Swallowed (`catch` + `log.error`): tenant created in the database without a realm, compensation never triggered | `IDENTITY_PROVISIONING_FAILED`, propagated again: compensation deletes realm and row |
| 5 | **Tenant id** | Always replaced by a UUID (`X-Tenant: energie-demo` impossible) | A supplied slug is honored, a duplicate is refused **before** creating anything (compensation deletes by id: it would have erased the existing one) |
| 6 | **`GET /assignments?resource_type=…`** | `400 UNKNOWN` as soon as an assignment has `principal_type = client` — the one an agent receives since the fix of §1 | The `client` principal is resolved (Identity, Application, or the id as is); an Identity's secret is never in the list |
| 7 | **`DELETE /assignments/{id}`** | `404` after having deleted (a `flatMap` on a `Mono<Void>`) | `202` |
| 8 | **An Identity's secret** | Returned to any reader of `GET /identities/{id}` | `Internal` view only: at creation (single reveal), and to administrators / internal calls |
| 9 | **`createUser`, `createIdentity`** | Compensation not subscribed (orphan Keycloak user / client) | Subscribed, error propagated again — same fix as `TenantManager` (J2 §4bis no. 5) |

**The proof of act 7, measured** (tenant created by the seed, `claire` created by `POST /users`,
`password` token on `graal-ui` of the tenant realm): an **Identity** created by `claire`
(`POST /identities`) obtains a `client_credentials` token that carries `tenant` and **not** `user` →
classified `CLIENT` → `GET /projects/{id}` refused (`UNAUTHORIZED`), `GET /projects` empty; `claire`
assigns it `Project Reader` (`principal_type = client`, `principal_id` = the Identity's id) →
`200`, list with one element; `DELETE /assignments/{id}` → refused again. An **Application**
(`POST /applications`) carries the `user` claim: it inherits `claire`'s permissions without any
assignment of its own — the legacy model, kept and now **measured**.

Two contract discrepancies noted, not fixed here: `UNAUTHORIZED` comes out as **HTTP 400** (the
error handler of the `system` module, workstream 12); `User` serializes `remoteUserId` in
camelCase where `merged.yaml` says `remote_user_id`, and `GET /me` returns it as `null` although the
database holds it.

