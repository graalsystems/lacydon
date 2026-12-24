# ADR 0125 — A managed Kerberos domain: the tenant's KDC and a read-only LDAP directory, fed by graal

**Date**: 2026-12-04 · **Status**: proposed (Vincent's request of 2026-12-04, option A chosen by the orchestrator;
to be accepted by Vincent) · **Scope**: managed KDC (`runtime-images/kdc`, `ManagedKdcManager`), new managed directory
(`runtime-images/ldap`, to be created), IAM (SCIM, users, groups), contract (additive), console, MCP (read) ·
**Completes**: [ADR 0114](0114-kerberos-the-customer-kdc-or-one-managed-kdc-per-customer.md) (decision 1, lots KG1 to KG3,
K2) and [ADR 0121](0121-scim-provisioning-of-tenant-users-and-groups.md) (SCIM) · **Would amend, once
delivered**: the KG2 addendum of ADR 0114 (user principal "created at the first `graal kinit`") ·
**Follows the pattern of**: [ADR 0100](0100-managed-warehouses-in-the-customer-namespace.md) (managed service in the namespace
of the tenant's private infrastructure) · **Design file**: `docs/design/kerberos.md`

## Context

Vincent's request (2026-12-04): "a feature in graal that launches a Kerberos instance that syncs a remote AD or,
in our case, fed by graal's users/identities".

**What exists** (reread on 2026-12-04 in `main` and in ADR 0114):

| Piece | State | Evidence |
|---|---|---|
| Per-tenant MIT 1.21.3 KDC, stateless (sealed root key, database rebuilt in memory, list of principals on the Deployment), in the namespace of the private infrastructure (KG1) | in dev and prod (image `kdc:5d8108f9`) | k3d test bench; `kg2f-dev.sh` 29/29 on dev (2026-11-09) |
| User tickets through SSO: `graal login` + `graal kinit`, PKINIT with a 5 min certificate, KKDCP relay through the edge (KG2) | dev and prod; proven on dev | `kg2f-dev.sh` 29/29 |
| User principal `<name>@REALM` (`:sso`, `-nokey`) | **created at the first certificate** (`POST /kerberos/kdc/me/certificate`), name frozen to the `sub` (`s_system.kerberos_user_binding`), 500 at most per KDC | `ManagedKdcSsoUsersTest`, `ManagedKdcK3dLiveTest` |
| Revocation | by hand by the administrator, or by the DAILY reconciliation `ManagedKdcUserReconciliation` (user deleted from Keycloak: 404); **nothing on deactivation** (SCIM `active: false`, locked record) | `ManagedKdcProxyTest` |
| Trust from the customer's AD to the managed KDC, "in" direction only (KG3) | proven on dev against MIT (37/37) and Samba AD 4.20.6 (39/39); Windows Server not run | `kg3-dev.sh` |
| Per-tenant SCIM 2.0: accounts ready before first sign-in, groups managed by the customer's directory (ADR 0121) | code merged (`ScimContextTest`); status "proposed"; no real Entra | ADR 0121 "Not verified" |
| Inbound SSO: AD → Keycloak (LDAP federation + Kerberos, SPNEGO) → `graal kinit` → TGT from the managed KDC (K7) | Docker test bench only, fake graal-api | `sso-spnego.sh --ldap --kinit` 26/26 (#979, 2026-11-27), `sso-spnego.sh` 11/11 (#967, 2026-11-26) |
| `+requires_preauth` | **already set on all principals** (`runtime-images/kdc/graal-kdc.sh`, lines 262 and 264, reread on 2026-12-04) | `runtime-images/kdc/smoke.sh` |
| Groups in Kerberos or LDAP | **nothing**: a kerberized service (namenode, Hive, Ranger) receiving `alice@REALM` has no way to know their groups, except Unix accounts set by hand on its hosts | — |

A tenant's identity chain is therefore already: customer directory (AD, Entra) → Keycloak (federation, or SCIM) →
graal (users, groups) → managed KDC (principals). It lacks three things to make a **domain** usable by
a Hadoop fleet or tools that only speak Kerberos and LDAP:

1. user principals only exist after a first `graal kinit`: a service can prepare nothing for them
   (HDFS ACLs, Ranger policy), and each user's first certificate costs a KDC rollout;
2. a person disabled by the customer's directory keeps their principal until the daily reconciliation, which only sees
   deletions;
3. **groups are published nowhere**: `hadoop.security.group.mapping` (Hadoop, Hive, HBase), Ranger's `usersync`
   and SSSD expect an LDAP directory.

## Decision

**Option A — a "managed Kerberos domain": the tenant's managed KDC, completed by a managed LDAP DIRECTORY, read-only
for its consumers, both fed by graal.** graal is the only source of truth; nothing is written into the
domain other than by graal-api; no user password exists.

### 1. Sources and scope

| Published | Source in graal | KDC | Directory |
|---|---|---|---|
| People | HUMAN `s_iam.user` records of the tenant (come through SSO, SCIM or `POST /users`), not locked; never a platform administrator, an agent, an Application, a job identity (the KG2b rule) | principal `<name>@REALM` `:sso` created IN ADVANCE | `ou=people` |
| Groups | the tenant's `s_iam.group` (internal and SCIM), published human members only; an empty group is not published | — | `ou=groups` |
| Run accounts | `run/<project>` (`managed` identity source, KG1/K2) | unchanged | `ou=services`, `uid = run-<project>` (the `auth_to_local` rule of the K0 test bench, given by the guide) |
| Service accounts | service principals declared by the administrator with the option `account: true` | unchanged (keytab; password as an option, §5) | `ou=services` |

Optional scope: a **scope group** (`scope_group_id`) limits the published and pre-created people to its
members; empty = all the tenant's people. The cap of 500 user principals per KDC (KG2b) remains:
beyond it, enabling is refused (409 `KERBEROS_DIRECTORY_TOO_LARGE`) and the scope group is the workaround.

### 2. The LDAP component: Alpine's OpenLDAP (`slapd`), stateless, read-only

| Point | Choice |
|---|---|
| Implementation | **OpenLDAP 2.6** (Alpine 3.21 packages, versions pinned like the KDC's `krb5=1.21.3-r0`): the reference implementation, the one the targeted clients (Hadoop's `LdapGroupsMapping`, Ranger's `usersync`, SSSD) assume; already built in the repository for the federation tests (`backend/app/src/test/resources/federation/openldap/`, F8.8, proven on 2026-10-10). We buy the server, we only build the glue (same rule as the KDC) |
| Image | `runtime-images/ldap`: Alpine 3.21 pinned by digest, `openldap`, `openldap-back-mdb`, hashing modules, a `graal-ldap.sh`; non-root (10001), read-only rootfs, no capability, `RuntimeDefault` seccomp (PSA restricted); port 8636 (a non-root does not listen below 1024, the Service translates 636 → 8636). Built by the Tekton CI like `runtime-images/kdc`, pushed to Harbor, signed; referenced by graal-api's ConfigMap (`GRAAL_KERBEROS_LDAP_IMAGE`). Empty: **501 `feature_disabled` `kerberos.directory`** |
| Stateless | same pattern as the KDC: at startup, `slapadd` loads into `back-mdb` on an in-memory `emptyDir` the LDIF that graal-api rendered, then `slapd` serves the database with `readonly on`. Same LDIF = same directory; no volume, backup or replication; two replicas possible |
| Change | the LDIF lives in a **ConfigMap immutable per version**, named by the hash of its content; graal-api creates it, sets its name on the Deployment's template (rollout without downtime, `RollingUpdate` 0/1, `minReadySeconds`, like the KDC), then deletes the old one. graal-api's reference Role (`deploy/graal-runtime/templates/runtime-rbac.yaml`, the one an infrastructure checks, ADR 0088 §2) already has `create` and `delete` on `configmaps`, `services` and `secrets`, and what it needs on `deployments` and `networkpolicies` (the KDC creates them): **no extra Kubernetes permission**, no Secret or ConfigMap `patch`, no `exec` |
| No writes | neither `rootpw` (the `rootdn` has no password: nobody binds to it), nor `ldapmodify`, nor `ppolicy`, nor exposed `back-config` (`slapd.conf` read-only); anonymous bind refused (`disallow bind_anon`, `require authc`) |
| The root key | **never mounted in the directory's pod**. graal-api derives what it needs (hashes of bind passwords, TLS key); a compromise of `slapd` yields neither the realm nor a ticket |
| Transport | **LDAPS only** (no plain LDAP nor optional StartTLS: the AD of the K7 test bench already refused plaintext simple bind). Authority derived from the root key (`secret("ldap-ca\|REALM")`, deterministic ECDSA like `KdcPkinit`, distinct from the PKINIT authority); server certificate with the Service's DNS name; key and certificate in a Secret `<ldap>-tls` created once (deterministic: recreating gives the same bytes; rotation = authority version + 1, deletion and recreation of the Secret, rollout) |
| Resources | requests 10m / 32Mi, limits 200m / 128Mi (to be measured on the test bench for 500 people) |

### 3. Schema and identifiers

- **Base**: the realm's labels as `dc=` (`ACME.GRAAL` → `dc=acme,dc=graal`); `ou=people`, `ou=groups`, `ou=services`,
  `ou=binds`.
- **People**: `inetOrgPerson` + `posixAccount`; `uid` = **the principal name** (`KerberosUserSso#normalise`, frozen
  to the `sub` by `kerberos_user_binding`), so that the default `auth_to_local` rule (`alice@REALM` → `alice`) lands
  on the entry; `cn`, `sn`, `givenName`, `displayName`; `uidNumber`, `gidNumber` (the tenant's primary group
  `graal-users`), `homeDirectory` `/home/<uid>`, `loginShell` `/usr/sbin/nologin`. **`mail` not published by default**
  (switch `publish_mail`). Never published: the `sub`, the SCIM `externalId`, Keycloak attributes, a
  `userPassword`.
- **Groups**: **RFC 2307bis** schema (auxiliary `posixGroup`, schema file shipped in the image): `groupOfNames` +
  `posixGroup`, `cn` = graal group name normalized like a principal name (collision: group not published, named),
  `gidNumber`, `member` (DN) **and** `memberUid` (short name) — the POSIX mode of `LdapGroupsMapping` reads `memberUid`,
  Ranger's `usersync` reads `member`. `memberOf` on people: OpenLDAP 2.6 `dynlist` overlay (computed on
  read, nothing written); fallback: the attribute written at load.
- **Stable `uidNumber` / `gidNumber`**: candidate **derived** (SHA-256 of `tenant|uid|sub` for a person,
  `tenant|gid|group id` for a group, brought into [1,000,000; 2^31 − 1], far from the containers' UIDs 10001 and
  10002), then **frozen at first publication** in the binding table (columns added to
  `s_system.kerberos_user_binding`, and a sister table for groups and service accounts), unique per tenant,
  linear probing on collision, **never reassigned**, even after deletion — like the name. A recreated KDC or directory
  gives everyone back their number.

### 4. What changes in the KDC

| Point | Before | After |
|---|---|---|
| Creation of user principals | at the first `me/certificate` | **in advance**, as soon as the person enters the scope (SCIM `POST /Users`, `POST /users`, first SSO sign-in, addition to the scope group), if `sso_users` is true. The first `graal kinit` no longer rolls out (end of the 503 `Retry-After` of the first certificate) |
| Conflicting name | 409 `KERBEROS_USER_NAME_TAKEN` at `kinit` | same rule (first come), decided at pre-creation; the conflicting person is published neither in the KDC nor in the directory, and the administration screen says so |
| `+requires_preauth` | set on all principals | unchanged, **frozen by an image test** (no principal without pre-authentication: no AS-REP roasting) |
| Deactivation | nothing before the daily reconciliation, and only on deletion | **immediate revocation** on `active: false` (SCIM) or record lock: principal removed (`retired`, reason `directory`), entry removed from the directory, a single grouped rollout. `active: true` restores a principal revoked by the directory, never a principal revoked by the administrator (reason `admin`) |
| Deletion | daily reconciliation (Keycloak 404) | unchanged, plus SCIM deletion (`DELETE /Users`) treated as a deactivation |

A ticket already issued is valid until it expires (8 h at most for a person): Kerberos does not revoke a ticket. It is stated,
not solved (see "What would change our mind").

### 5. Passwords: only as an option, only for a service account

- A **person never has a Kerberos password**: PKINIT through `graal kinit` only (`-nokey`, decision KG2).
- A **service principal** declared with `password_login: true` can sign in by password (BI tool, client
  that does not read a keytab). This password **is stored nowhere**: it is the one the KDC already derives from the root
  key (`secret("principal|<name>@REALM|<kvno>")`, 64 hexadecimal characters), **returned once** by
  `POST …/principals/{id}/password` (`Cache-Control: no-store`), never by a `GET`, never in the database or the log —
  the rule of KG3's trust password. Lost or disclosed: rotation (`kvno` + 1, rollout). Never chosen by a
  human (no `kpasswd`): 256 bits of entropy, kerberoasting has nothing to crack.
- **Recommended alternative**: the keytab (`GET …/principals/{id}/keytab`, existing), which does not go through a keyboard.
- **Directory bind passwords** (`ou=binds`): same mechanism — `secret("ldap-bind|REALM|<name>|<version>")`,
  returned once at creation or rotation; the LDIF only carries its `{PBKDF2-SHA512}` hash. A bind
  account is created by the tenant administrator, one per consumer (namenode, Ranger…).

### 6. Reconciliation: graal is the source, the domain follows

- **On event**: every write that changes the scope (SCIM, users, groups and members, locking,
  principals, bind accounts) marks the tenant's domain "to render".
- **Grouped rendering** on the leader (`LeaderElection`, like `ManagedKdcUserReconciliation` and `CliClientSync`): at most
  one render per domain per minute; the desired state (principals, LDIF) is computed from graal's database, compared by
  hash with what the Deployment and the ConfigMap carry; rollout only if it differs. The KDC patches stay
  serialized under KG3's advisory lock.
- **Periodic catch-up** (15 min): the same computation, for a lost event or a graal-api restart.
- **Guard against mass removal** (that of KG2c): a reconciliation that would remove more than max(5, 1/5) of the entries
  without an explicit event (realm recreated, Keycloak outage) removes nothing and warns. An explicit SCIM deactivation
  goes through.
- The daily reconciliation with Keycloak (KG2c) remains.

### 7. Network and access

- The directory lives **next to the KDC**, in the namespace of the tenant's private and trusted infrastructure (location rule
  of ADR 0100), one directory per KDC, never shared.
- **Ingress**: TCP 8636 only, from the same pods as the KDC (`kdc.network-policy.yaml.ftl`): the tenant's runs
  (`tenant_id`), the tenant's pods marked **`graal.systems/kerberos-client`** (the same label: being a "member of the
  domain" opens both KDC and directory), graal-api (health probe). **Egress: none.** Keycloak is not admitted:
  the managed directory cannot become a federation source of the realm (loop).
- **Read-only through a service bind**: a bind reads `ou=people`, `ou=groups`, `ou=services` and only
  the published attributes; the `userPassword` of `ou=binds` is readable by no one (`by anonymous auth`); bounded
  `sizelimit` (tenant cap + margin).

### 8. Contract, console, MCP (additive)

- `GET`/`PUT`/`DELETE /kerberos/kdc/directory` (enabling, `scope_group_id`, `publish_mail`, state read from the cluster,
  `ldaps://` URL, base, authority); `GET`/`POST /kerberos/kdc/directory/binds`, `DELETE …/{id}`, `POST …/{id}/rotate`;
  `POST /kerberos/kdc/principals/{id}/password`; `account` and `password_login` fields of a service principal. Permission
  `/tenant/admin`, checked before the body. Image missing: 501 `feature_disabled` `kerberos.directory`.
- `GET /kerberos/kdc/directory/client-config` returns the fragments to put on the consumer's side, **without a password**:
  `core-site.xml` for `LdapGroupsMapping` (URL, base, POSIX filters, `memberUid`, password file to provide),
  `sssd.conf` (`rfc2307bis` schema), Ranger's `usersync`, and the `auth_to_local` rule for run accounts.
- Console: "Directory" section of `/$tenant/kerberos` (state, scope, bind accounts with password shown
  once, name conflicts). MCP: **one read** (`kerberos_directory_status`); no tool creates a bind,
  returns a password or touches the scope.

## Options rejected

| Option | Why not |
|---|---|
| **B — managed Samba AD per tenant** (a real domain controller) | measured on the K0 test bench: the Samba DC runs **as root**, with six capabilities, in a PSA **baseline** namespace — contrary to the installation invariant (PSA restricted); it carries a heavy **state** (`sam.ldb`, sysvol, replication, backup), stores **passwords** (NT and AES keys of each account, kerberoastable if weak), and duplicates the managed KDC already in production. A customer who wants to join Windows workstations to a domain installs their AD; graal connects to it (case 1 of ADR 0114) |
| **C — Synchronize a remote AD** (copy its accounts and their keys into the managed KDC) | copying the keys requires the **DCSync** replication right ("Replicating Directory Changes All"), equivalent to a domain administrator, and would make graal the holder of the NT keys of the customer's whole AD. The clean route exists: the **KG3 trust** (the AD remains master of passwords, its users obtain tickets from the managed realm) and **Keycloak LDAP federation** or **SCIM** for identities, which feed option A |
| lldap | a stateful database (SQLite or PostgreSQL), a built-in administration interface and password change: a **writable** directory next to a source of truth that is graal; partial POSIX attributes |
| glauth | stateless (configuration in a file) and read-only by nature: the closest to the need, but a smaller project, a partial LDAP (schema, controls, ACLs) and no evidence with Ranger or SSSD. **Fallback** if non-root OpenLDAP fails on the test bench |
| 389-ds, FreeIPA | designed stateful and replicated (the opposite of the stateless pattern), heavy images, FreeIPA root and systemd; rejected for the same reasons as É-c in file §3.4 |
| An LDAP endpoint served by graal-api | protocol code in the multi-tenant process (the objection of É-b), and a network path from the tenant's pods to graal-api |

## Consequences

- A tenant without a directory gets, with no configuration, a Kerberos + LDAP domain where its people, groups and
  run accounts exist **before** their first use: a namenode or a Ranger can set ACLs and resolve the
  groups of `alice@REALM`.
- A tenant **with** an AD keeps its AD as master: KG3 trust for tickets, Keycloak federation or SCIM for
  identities; the managed directory publishes names and groups as graal sees them.
- **One more pod** per tenant that enables it (in the namespace of its infrastructure, not in the platform's
  quota), and a grouped rollout of the directory (and of the KDC if a principal changes) at each scope change.
- The list of principals stays on the KDC's Deployment; at 500 people it fits (≈ 20 KiB). **Beyond ≈ 3,000**,
  an environment variable exceeds Linux's 128 KiB per-string limit (`MAX_ARG_STRLEN`): the list will have to
  go through an immutable ConfigMap too.
- People's names and groups are copied into the tenant's namespace (minimal personal data, purged
  along with the person, the KDC or the tenant).

## Security (`security-reviewer` review expected before the first code lot)

| Risk | Mitigation |
|---|---|
| `slapd` attack surface (one more network daemon, OpenLDAP's CVE history) | LDAPS only, authenticated bind mandatory, read-only database without `rootpw`, no network egress, ingress limited to the tenant's pods, non-root, read-only rootfs, image rebuilt on Alpine fixes and run through Trivy by CI; the root key is not in the pod |
| Enumeration | it is what a directory does (Ranger enumerates); bounded to the bind accounts the tenant administrator creates, to the pods admitted by the NetworkPolicy, to a minimal set of attributes (`mail` off by default), and to the chosen scope. Principal enumeration through the KKDCP relay (decision of 2026-11-11 in ADR 0114) is not made worse: the published names are the KDC's |
| Isolation between tenants | one KDC and one directory per tenant, in the namespace of ITS infrastructure; NetworkPolicy by `tenant_id`; bind passwords and TLS authority derived from the tenant's root key; no database, DN or process shared; checked on the test bench with a pod of another tenant |
| Disclosed bind or service password | derived, returned once, never in the database; only the PBKDF2 hash in the ConfigMap; rotation by version; deleting a bind = rollout |
| Integrity (a consumer writes into the directory) | no write path: `readonly on`, no `rootpw`, `back-config` not exposed |
| Name confusion with a trusted AD (KG3) | `alice@AD` reduced to `alice` by an overly broad `auth_to_local` would receive the groups of graal's `alice`: the guide anchors the rules on `@<managed REALM>`; a rule for `@<AD>` is only safe if graal's names come from THAT AD (Keycloak federation or SCIM) |
| Deactivated but still holding a ticket | up to 8 h (user ticket); the directory removes their groups at the next rollout |
| Rollout storm (mass SCIM) | at most one render per minute per domain; guard against mass removal; the KKDCP relay retry during a rollout (2026-11-26) remains |

## Lot plan

| Lot | Content | Size | Expected evidence |
|---|---|---|---|
| **DK1** (coded on 2026-12-06, see the clarification) | KDC: pre-creation of user principals (SCIM, `POST /users`, first sign-in), revocation on deactivation and restoration (reasons `directory` / `admin`), named conflicts, image test "all principals `+requires_preauth`", grouped rendering and catch-up on the leader | S | `mvnw verify` + tests (`ManagedKdcSsoUsersTest`, `ScimContextTest`); **k3d**: a SCIM user has their principal BEFORE any `kinit`, first `graal kinit` without rollout, `active: false` → 409 `KERBEROS_USER_REVOKED` and AS-REQ refused, `active: true` → restored |
| **DK2** | Directory: `runtime-images/ldap` image (`smoke.sh`: anonymous refused, no plain LDAP, write refused, same LDIF = same database, `memberOf`), creation by graal-api, schema, frozen numbers, bind accounts, additive contract, 501 `kerberos.directory`, `client-config` | M | `smoke.sh` green; `mvnw verify`, `TemplateComplianceTest` (PSA restricted); **k3d test bench** (`dev/smoke/kerberos-k0.sh --steps directory`): kerberized HDFS 3.4.1 namenode on the managed realm with `LdapGroupsMapping` → `hdfs groups alice` returns the SCIM group; group ACL applied; group removed → access refused after the rollout; pod of another tenant and unmarked pod: connection refused; 0 failed reads during a rollout |
| **DK3** | Service account passwords: `password_login`, returned once, rotation | S | context test (absent from the `GET`, the database, the log; `no-store`); `kinit` through stdin against the REAL KDC image, old `kvno` refused after rotation |
| **DK4** | Console ("Directory" section), read-only MCP, guide (Hadoop, Ranger, SSSD, `auth_to_local`) | S | typecheck, lint, Playwright smoke of the route (0 console errors) + screenshots; MCP's `contract.test.ts` (no emission) |
| **DK5** | Proof on DEV through the public API (`dev/smoke/dk-dev.sh`, like `kg2f-dev.sh`): temporary user provisioned through SCIM → LDAP entry and principal before sign-in, `ldapsearch` and `hdfs groups` from a marked pod of `graal-client360`, deactivation, cleanup without leftovers | S | N/N green, two passes; prod not done (prod sync by Vincent) |

Order: DK1 alone already brings access preparation and revocation; DK2 then DK3 and DK4; DK5 closes. A proof
on k3d does not count as proof on dev: nothing goes into the deviations register or into a tender before DK5 (decision 8
of ADR 0114).

## What would change our mind

- A customer who requires a **writable** directory (password change, Linux password sign-in on their
  hosts, joining Windows workstations): that is no longer a domain fed by graal; we recommend FreeIPA or their AD,
  and graal connects to it (case 1 of ADR 0114).
- More than ≈ 3,000 people per tenant, or scope changes so frequent that the rollouts are a nuisance: a
  stateful directory (`back-mdb` on a volume) updated by `ldapmodify` from graal-api, with a write account — different
  security, different ADR.
- `LdapGroupsMapping`, Ranger's `usersync` or SSSD incompatible on the test bench with RFC 2307bis or `dynlist`: pure
  RFC 2307 schema (`memberUid` only), or glauth.
- A requirement for revocation shorter than 8 h: reduce the `maxlife` of `:sso` principals (at the cost of more frequent
  `graal kinit`).
- A requirement for passwordless bind (SASL GSSAPI or EXTERNAL): `slapd` with Cyrus SASL and a keytab
  `ldap/<host>`, which `LdapGroupsMapping` cannot use.

## Clarification of 2026-12-06 — lot DK1 coded: user principals created in advance, revoked and restored by the directory

The record's status does not change ("proposed": it is Vincent who accepts it). DK1 is coded, proven in a context
test and on k3d; nothing of DK2 to DK5. Choices made within §4 and §6, without reopening them:

| Point | Choice |
|---|---|
| Who | the tenant's `s_iam.user` records that have an account in its realm (`remote_user_id` = the `sub` of their tokens), read through the iam bridge (`UserRepositoryAdapter`, identity of the former internal call). An agent, an Application, a job identity have no record; the tenant of the `admin` realm is never followed. No scope group in DK1 (`scope_group_id`: DK2) |
| Creation in advance | if `sso_users` is true, each ACTIVE person without a principal receives one, by the KG2b rules: the name frozen to their `sub` in the tenant, otherwise `KerberosUserSso.normalise(username)` frozen at that moment; the cap of 500 counted under the KDC lock (`createUserPrincipal`). The `me/certificate` path remains: a newcomer between two ticks obtains their principal at their first certificate, which the next tick does not recreate. A person come through SSO without a record (Keycloak federation never signed in) is only seen after their first sign-in |
| Conflicts | first come = oldest record (`created`, then id); a name frozen to another `sub` (even a departed one) or held by a run or service principal: `name_taken`; a username that `normalise` refuses: `name_invalid`; the cap: `limit`. No global failure: the person is not published, named ONCE in the log (record id and reason, never the name) and read by the administrator (`GET /kerberos/kdc` → `user_sync.issues`, table `s_system.kerberos_user_issue`, replaced at each tick, "since" kept). Their `graal kinit` returns the KG2b refusal (409 `KERBEROS_USER_NAME_TAKEN`, `KERBEROS_USER_LIMIT`, 400 `KERBEROS_USER_NAME_INVALID`). The global 409 `KERBEROS_DIRECTORY_TOO_LARGE` of §1 is NOT used: the record reserved it for enabling the directory (DK2) |
| Revocation | person locked (`locked`: SCIM `active: false`, record lock — graal also sets `enabled=false` in Keycloak) or removed from graal (SCIM `DELETE /Users`, `DELETE /users`): principal revoked, reason `directory` (column `retired_reason` of `s_system.kerberos_principal`). The administrator's DELETE sets `admin`; the daily reconciliation with Keycloak (KG2c) sets `deleted`. A revocation from before DK1 (null reason) reads as `admin`. Admin read: `revoked_by` of principals `?include_retired=true` |
| Restoration | a person active again: only a principal revoked by the DIRECTORY is restored (same name, under the cap) — by the tick, or as early as their certificate (`me/certificate`) if they ask for it before the tick. `admin` and `deleted` remain revoked: only `POST …/restore` restores them. An administrator's `restore` for a person still locked is undone at the next tick (the record is authoritative) |
| Guard against mass removal | that of KG2c for people ABSENT from graal: beyond max(5, 1/5 of active user principals) in one tick, no removal and a warning. A lock is an explicit event: it goes through, even when numerous |
| Grouped rendering | `ManagedKdcUserReconciliation` now carries two loops on the leader: the daily one of KG2c and DK1's, **every minute** (`graal.kerberos.kdc.user-sync.interval`, `GRAAL_KERBEROS_USER_SYNC_INTERVAL`, `PT1M`; `…enabled` / `GRAAL_KERBEROS_USER_SYNC_ENABLED`). A tick = the rows first, then **at most ONE patch of the Deployment per KDC** (under the KG3 patch lock), only if a principal changed or if the previous tick's patch was refused; no cluster call otherwise. Deviation from §6: no "to render" marking on event nor 15 min catch-up — the full computation every minute costs, per KDC, three database reads (records, principals, unpublished people) and one write (`users_synced_at`); it covers lost events and restarts with no state to keep. Revocation delay: ≤ 1 tick + the rollout (6-7 s measured) |
| Contract (additive) | `ManagedKdc.user_sync` (`synced_at`, `issues[]`: `user_id`, `name`, `reason`, `since` — never the `sub`) and `KerberosPrincipal.revoked_by` (`admin` / `directory` / `deleted`), read-only, absent when empty. No additional path, operation or named schema |
| Image | `+requires_preauth` on every principal of the list frozen by `ManagedKdcImageSettingsTest#everyListedPrincipalRequiresPreauthentication` (reads `graal-kdc.sh`; only the inter-realm `krbtgt` do not carry it) and measured on k3d (below) |

Evidence:

- `ManagedKdcUserSyncTest` (9 tests, in-memory repository, real `ManagedKdcManager`): three creations in ONE patch, nothing
  on the second tick; nothing without `sso_users`; `name_taken` (two `sub`s that collide, frozen name of a departed
  person), `name_invalid`, "since" kept; 501 people → 500 created and the 501st named `limit`, one patch, then a freed
  place → created at the next tick; lock → `directory`, unlock → restored, `admin` and `deleted` never
  restored; removal and return; guard (7 absent at once → nothing; 7 locked → 7 revoked); refused patch replayed;
  certificate of a newcomer then tick without repatching; restoration at certificate; pure `plan()`.
- `ManagedKdcUserSyncContextTest` (REAL graal-api: database, Liquibase, SCIM, RBAC; in-memory Keycloak, mock
  scheduler): SCIM `POST /Users` → principal at the next tick (one patch), `active: false` → `directory` (read by the admin),
  `active: true` → restored, administrator's DELETE → `admin` kept after deactivation and reactivation, conflict named
  in `GET /kerberos/kdc` (without `sub`), `DELETE /Users` → `directory`.
- **k3d, on 2026-12-06** (`ManagedKdcUserSyncK3dLiveTest`, throwaway cluster `graal-kdc-dk1` created then deleted, real
  adapter under the `graal-scheduler` Role, REAL image `graal-rt-test/kdc:1.21.3`, real `ManagedKdcManager`, rows
  in memory; `dev/lock.sh stack-a 50m -- … GRAAL_TEST_K3D_KDC_TESTS=ManagedKdcUserSyncK3dLiveTest
  dev/smoke/kdc-gere-k3d.sh graal-kdc-dk1`): green, 103 s of test (186 s of test bench). KDC ready (PKINIT) in 10 s. BEFORE the
  tick, an AS-REQ without pre-authentication for `alice`, `bob.martin` (`Bob.Martin`) and `eloise.roux` (`Éloïse.Roux`)
  → "Client … not found in Kerberos database"; tick (+3): **one patch**, rollout ready in 7 s, **34 TGS ok / 0 refused**
  with a run TGT issued before; AFTER the tick and before any `kinit` by the people, the same AS-REQ → "Pre-authentication
  failed: No pkinit_anchors supplied" (the KDC asks for PKINIT pre-authentication: the principal exists, with
  `+requires_preauth`); first certificate through the real manager's `me/certificate`: **no rollout** (still 1
  patch), `kinit -X` → TGT `alice@KDC-PROOF.GRAAL` then service ticket; two deactivations in the same tick (−2):
  **one patch**, 6 s, **31 ok / 0 refused**; alice's PKINIT AS-REQ with a VALID certificate signed by the authority → "Client
  'alice@KDC-PROOF.GRAAL' not found in Kerberos database"; reactivation (~2): one patch, 7 s, **32 ok / 0 refused**,
  new certificate without rollout, TGT again; 3 patches for the whole test bench; teardown with nothing left.
- **Measured, to know**: alice's TGT issued BEFORE her deactivation still obtains a NEW service ticket afterwards
  (`kvno` → kvno 1, exit 0) — MIT does not reread the client on a TGS-REQ. Revocation cuts off new TGTs, not those
  already issued (8 h at most, `maxlife` of `:sso` principals): this is the "Deactivated but still holding a ticket" line of
  the Security section, now measured.

Aggravated risk, **fixed by the same day's review (one `proxyId` per user: see "Clarification of 2026-12-06 (review)")**: before DK1, the KKDCP relay (risk accepted on 2026-11-11, ADR 0114) only let
one enumerate the people who had already run `graal kinit`; with DK1, **all active people of the tenant**
have a principal as soon as `sso_users` is true, so their names (drawn from their email address, `bob-acme.fr`)
can be enumerated by whoever holds the `proxyId` (in each user's `krb5.conf`, revoked ones included). Possible mitigations:
rotating the `proxyId` (not done), the DK2 scope group. `security-reviewer` review of the diff: not launched from
the DK1 session (no agent tool in this context) — to be done.

Not verified for DK1: dev and prod; the full path through the API with a REAL Keycloak (the k3d test bench uses the real
manager and the real KDC, but its rows are in memory and its people simulated; the context test, the real database and
the real SCIM, but a mock scheduler); a real Entra; a deactivation done DIRECTLY in the Keycloak console
(outside graal: the record is not locked, the principal remains until the daily reconciliation if it is deleted — the
person can in any case no longer obtain a token, hence no certificate); the console (the screen shows neither
`user_sync` nor `revoked_by`, DK4); the duration of a tick for 500 people on a real database.

## Clarification of 2026-12-06 (review) — security review of DK1: fixes before any production rollout

The status does not change. DK1 is on dev only (#1031); a security review of the diff found one blocker and five
majors, fixed by the branch `fix/dk1-revue` BEFORE any production rollout of DK1. What precedes remains true except the
lines taken up here.

| # | Finding | Fix |
|---|---|---|
| 1 (blocker) | The administrator's `DELETE` of a principal ALREADY revoked by the directory did nothing (`and not retired`, and the route looked for it among the active ones: 404): on unlocking, the tick restored it, contrary to the contract (`revoked_by: admin` … "only POST …/restore puts it back") | `deletePrincipal` finds it (`findPrincipalIncludingRetired`), the update no longer requires `not retired` and sets `admin` — except `deleted`, which stays `deleted`; no patch (already out of the KDC). A `directory` revocation followed by the administrator's DELETE is only undone by `POST …/restore` |
| 2 | The name of the principal created in advance came from `s_iam.user.username` (locally modifiable by a PATCH), not from the Keycloak account that the tokens carry | The name is that of the KEYCLOAK account of the tenant's realm (`KerberosUserDirectoryAdapter#accounts`, `users/<sub>` of the administration API, read ONLY for the people a tick must create). KG2b no longer falls back on the record when the token has no `preferred_username` (400 `KERBEROS_USER_NAME_INVALID`). Extended reserved names (`KerberosUserSso.RESERVED`: Unix accounts — `root`, `admin`, `nobody`… —, Hadoop ecosystem service accounts — `hdfs`, `yarn`, `mapred`, `hive`, `spark`, `trino`, `kafka`, `zookeeper`, `postgres`, `hbase`, `impala`, `livy`, `oozie`, `ranger`, `knox`, `http`, `nn`, `dn`… —, `run`, `host`, `ldap`…) → `name_invalid`; a name equal to the part before the "/" of an EXISTING run or service principal of the KDC (DEFAULT `auth_to_local` rule: `etl/hôte@REALM` → user `etl`) → `name_taken` (`nameShadowsAServicePrincipal`, case-insensitive), and conversely a service principal does not take the name of a person of the KDC (409 `KERBEROS_KDC_INVALID`) |
| 3 | "Failed patch" held in memory only: a failed patch then a leader change left the KDC serving a revoked principal without alert | Additive column `s_system.kerberos_kdc.principals_pending_since` (changelog `job-updates-2026-12-06-kerberos-dk1-revue`): set by a tick whose rows changed BEFORE its patch (a leader that stops there is covered) and by ANY refused patch (administrator's route included); read by every tick of every leader, which pushes the list again; cleared after a successful patch up to the instant taken BEFORE reading the list (a more recent mark, for a change that this patch may not carry, stays). Log: INFO, then WARN "a revoked principal may still be served there" on the 3rd refused patch in a row |
| 4 | A stuck patch stopped the tick of all tenants; `limit` retried at each tick; problems erased then reinserted | Each KDC bounded to `graal.kerberos.kdc.user-sync.kdc-timeout` (`GRAAL_KERBEROS_USER_SYNC_KDC_TIMEOUT`, PT30S), its list staying "to push"; a person already `limit` is no longer tried (neither Keycloak nor lock) as long as the KDC serves 500 users; `replaceUserIssues` as a diff (an unchanged row is not rewritten). The scope group remains a decision of Vincent's for DK2 |
| 5 | Enumeration through the KKDCP relay (the aggravated risk above) | One `proxyId` PER USER, renewed at each revocation and restoration; an AS-REQ must name the principal of that `proxyId` (`cname` read in the DER), otherwise the same 404; the KDC's former `proxyId` only relays TGS-REQ. Detail: [ADR 0114](0114-kerberos-the-customer-kdc-or-one-managed-kdc-per-customer.md), "Clarification of 2026-12-06 — one `proxyId` of the KKDCP relay per user" |
| 6 | Minor | `deleted` prevails over `directory` (a person deactivated in graal then deleted from Keycloak is never restored by their reactivation; the daily reconciliation also rereads principals revoked `directory`); two records of the same `sub` grouped (one locked is enough; the id is that of the oldest); the account of a PLATFORM administrator in the tenant's realm (link to the `admin` IdP, broker of `TenantBasedReactiveAuthenticationManagerResolver`) and an account disabled in Keycloak never receive a principal in advance — in the ordinary path such an administrator has no record in the tenant anyway (theirs is that of the platform tenant), the doc of `Person` says so; logs: exception class only (`ManagedKdcUserReconciliation`), new conflicts summarized by reason with their count, one line per KDC; `me/certificate` REREADS the records just before restoring a `directory` principal (a token prior to the lock → 409 `KERBEROS_USER_REVOKED`) |
| — | **Not done, documented** | An account disabled DIRECTLY in the Keycloak console (outside graal: the record is not locked) is not revoked by DK1: the person can no longer obtain a token, hence no certificate, and a TGT already issued lives until it expires; if deleted, the daily reconciliation revokes it (`deleted`). Reading `enabled` at the daily reconciliation would have required a fourth reason (otherwise the minute tick, which sees the active record, would restore it): left out of this fix |

**Observation on DEV (graal-api f08e349c, 2026-12-06 19:38 and 19:39 UTC)** — two "users not synchronized this round
(DataAccessResourceFailureException)" during the kg2f/k2/kg3 proofs. PostgreSQL log:
`ERROR 55P03 canceling statement due to lock timeout … update s_system.kerberos_kdc set users_synced_at`, waiting
on a `ShareLock` held by a transaction of the OTHER replica; at those instants that replica was launching a run with a
`kerberos_managed` connection (`POST /jobs/{id}/runs`, 12.8 s and 10.0 s). Cause: `ManagedKdcManager#patch` (called by
`runIdentity → served`) updated `kerberos_kdc.updated` (`touchKdc`) INSIDE the run launch transaction, which
keeps the row lock until its commit. Fix: `touchKdc` removed from `patch()` (`updated` = a change of the
KDC itself, `sso_users`, no longer of its list); a transient failure (55P03, 57014, 40001, 40P01, 53300, class 08, tick
timeout, 503 of a KDC lock) is now only an INFO until the 3rd tick in a row; a KDC deleted during its tick is
skipped silently (and nothing is written behind it: `kerberos_user_issue` inserted under `where exists`). The patch's
advisory lock remains held by a launch transaction (KG3, unchanged): a tick that runs into it waits
`lock_timeout` (5 s), its list stays "to push", the next tick pushes it.

**Ticket lifetime (b)** — `graal.kerberos.kdc.user-max-life` (`GRAAL_KERBEROS_KDC_USER_MAX_LIFE`, **PT8H unchanged**)
→ the Deployment's `GRAAL_KDC_USER_MAXLIFE` (set only if it differs from 8 h: no rollout on version upgrade)
→ `-maxlife` of the image's `:sso` principals only. From 5 min to 10 h in whole minutes, otherwise graal-api and the image
refuse to start. **Recommendation: 1 h** (at the cost of one `graal kinit` per hour), because the measurement below
makes `maxlife` the real delay of a revocation. Image: `runtime-images/kdc/graal-kdc.sh`; `smoke.sh` 32/32 on
the local image (default 8 h; `1h` applied to `alice`, not to `run/p1`; `11h`, `4m`, `90s`, `0h`, `abc` refused).

**Measured, MIT 1.21.3 (k3d, 2026-12-06)** — TGT `alice@KDC-PROOF.GRAAL` obtained through PKINIT, then alice disabled, tick,
rollout finished (6-7 s): the NEW pod, whose database no longer has alice, **delivers** a ticket for a service she had
never requested (`kvno run/<project>` → `kvno = 1`, exit 0; KDC log: `TGS_REQ … ISSUE … alice@KDC-PROOF.GRAAL for
run/…@KDC-PROOF.GRAAL`). MIT does not check the client's existence on a TGS-REQ: only the `krbtgt` key, unchanged,
counts. Revocation cuts off new TGTs (PKINIT AS-REQ with a VALID certificate: "Client … not found in Kerberos
database"), not TGTs already issued, which serve until they expire — hence the one-hour recommendation.

Evidence of the review:

- `ManagedKdcUserSyncTest` (19 tests, 10 new: administrator's DELETE of a `directory`-revoked principal never undone by
  the tick or by the certificate, `deleted` kept; `deleted` prevails over `directory`; name from the Keycloak account and not
  from the record, reserved names, part before the "/" of a service, service refused the name of a person; `admin` broker and
  disabled account never created, records grouped by `sub`; patch refused three times then NEW leader (same repository,
  empty memory) → pushed, mark cleared; stuck patch of one KDC → the other tenant served in < 5 s, pushed at the next
  tick; `limit` not retried as long as the KDC is full; KDC deleted during its tick → skipped, nothing behind it;
  transient failures recognized; certificate of a token prior to the lock → 409; `client-config` returns the user's
  `proxyId`, renewed); `ManagedKdcUserProxyTest` (7); `ManagedKdcTemplateComplianceTest#userMaxLife`.
- `ManagedKdcUserSyncContextTest#reviewOfDk1OnTheRealDatabase` (REAL graal-api, real database, SCIM): `DELETE` of a
  `directory`-revoked principal → 204 and `admin`, kept after reactivation, `restore` only; `proxy_id` renewed (revocation,
  restoration), the old one → 404 through the real route; refused patch → `principals_pending_since` set in the database, pushed and
  cleared at the next tick; row of a conflict not rewritten from one tick to the next (same `ctid`).
- **k3d, on 2026-12-06** (extended `ManagedKdcUserSyncK3dLiveTest`, THROWAWAY cluster `graal-kdc-dk1r` created then deleted,
  NEW local image `graal-rt-test/kdc:dk1r`, `dev/lock.sh stack-a … dev/smoke/kdc-gere-k3d.sh`): green, 224 s of
  test bench, 5 Deployment patches in all, **0 TGS refused** during each (32, 33, 30, 32, 29 ok). Additions: through alice's
  `proxyId` and graal-api's relay (real TCP, port-forward to the pod), her AS-REQ reaches the REAL KDC (KRB-ERROR 25,
  PREAUTH_REQUIRED); the AS-REQ of `bob.martin`, `eloise.roux` or of an unknown through that `proxyId` → 404, whereas the same
  AS-REQ sent directly to the KDC distinguishes `bob.martin` (25) from an unknown (6): the oracle closed; alice disabled →
  her old `proxyId` and the renewed one → 404; administrator's `DELETE` of her already revoked row → `admin`,
  unlocked: no patch, PKINIT AS-REQ still refused; bob locked, patch REFUSED → the KDC STILL serves him
  ("pre-authentication"), mark set; NEW leader → the list is pushed, bob "not found", mark cleared.

Not verified: dev and prod (no image of this branch is there), the extended `dev/smoke/kg2f-dev.sh` not replayed, a real
Keycloak for `accounts` (the k3d test bench and the context test simulate the directory), the duration of a tick for 500 people
on a real database, the KDC image published by CI. `security-reviewer` review of the fix: not launched (no agent tool
in this session).

## Clarification of 2026-12-07 — second review of DK1 (#1034): ticket lifetime, database clock, unchosen name

Security review of #1034, nothing blocking, branch `fix/dk1-revue-2`, before any production rollout of DK1. The relay
points (the KDC's former `proxyId`, FAST, order of the name check) are in [ADR 0114](0114-kerberos-the-customer-kdc-or-one-managed-kdc-per-customer.md),
"Clarification of 2026-12-07".

| # | Finding | Fix |
|---|---|---|
| 3 | `GRAAL_KERBEROS_KDC_USER_MAX_LIFE` defaulted to 8 h, while an issued TGT is valid until it expires (MIT does not reread the client on a TGS-REQ, measured on 2026-12-06): a revocation took up to 8 h to bite | **Default `PT1H`** (`application.yml`, `KubernetesManagedKdcSchedulerAdapter#setUserMaxLife`). `GRAAL_KDC_USER_MAXLIFE=60m` is therefore set on each KDC at the first patch following the version upgrade (first `graal kinit` or `kerberos_managed` run: `served` patches then waits, ≤ 60 s; or a tick that changes its list) — a rollout without downtime (KG1's RollingUpdate 0/1). **User effect**: a one-hour TGT; `graal kinit` redoes PKINIT; the CLI session (30 min of inactivity, 8 h at most) will generally have expired in between, `graal kinit` then asks for `graal login` (device flow, approved in the browser's SSO session). `web/apps/cli/CLAUDE.md` updated. An 8 h TGT already issued lives until it expires |
| 4 | `principals_pending_since` was set and cleared with the REPLICA's time: a replica a few seconds behind cleared a mark set after its patch read the list | The mark (`markPrincipalsPending`, PostgreSQL's `clock_timestamp()`) and a patch's horizon (`databaseNow()`, read before the patch reads the list) come from the SAME clock, PostgreSQL's; no more replica time in this mechanism |
| 6 | The name of an account of a tenant realm was EDITABLE on first pass through an identity provider ("Review Profile" of the `first broker login` flow): Keycloak 26 decides name editing in the `IDP_REVIEW` context by `registrationEmailAsUsername` alone, not by `editUsernameAllowed` (false by default, it only covers the account console). **Measured on Keycloak 26.7.4** (`KeycloakFederationLiveTest#theUsernameIsNotChosenAtTheFirstBrokerLogin`): a person come from a SAML IdP chooses `forged-carol` and the account carries that name — yet it is the name of their Kerberos principal (KG2b, DK1), hence through DEFAULT `auth_to_local` a LOCAL Hadoop account: they could take the name of a person not yet arrived in Keycloak (an existing account triggers the linking flow) | `UsernameNotEditable`: the EDIT permission of the `username` attribute of the declarative user profile is reserved to `admin` (Keycloak adds it to the conditions of the built-in name: read-only in `IDP_REVIEW`, `ACCOUNT`, `UPDATE_PROFILE`; the graal-api and SCIM administration API still creates an account under the name it chooses — renaming it was already refused, `editUsernameAllowed` false, measured, unchanged). Set at realm creation (`KeycloakTenantIdentityAdapter#createTenant`) and reconciled on EXISTING realms by the leader tick of `CliClientSync` (10 min, even with `keycloak.cli-client-id` empty). The name taken is the one given by the identity provider. **Not fixed retroactively**: an account already created under a chosen name keeps it (to be reviewed by the tenant administrator: `GET /users`, IdP origin) |

Evidence: `KeycloakFederationLiveTest#theUsernameIsNotChosenAtTheFirstBrokerLogin` (real Keycloak 26.7.4: the hole
measured before the fix, then `dave` keeps his name despite `forged-dave` posted (form rendered again, `error-user-attribute-read-only`), the administration still creates `erin.admin`, renaming refused before as after,
idempotent `ensure`); `ManagedKdcUserSyncContextTest#formerKdcProxyIdDeadlineOnTheRealDatabase` (mark and horizon on
PostgreSQL's clock); `ManagedKdcTemplateComplianceTest#userMaxLife` unchanged (the variable follows the setting).
Not verified: dev and prod, a real Entra (its `preferred_username`, the UPN, becomes the name), the rollout of each KDC on
version upgrade on a real cluster.

## Not verified

Nothing in this record is coded or run as of 2026-12-04 (DK1: see the clarification of 2026-12-06 above). In particular: Alpine 3.21's OpenLDAP 2.6 non-root with
`back-mdb` on an in-memory `emptyDir` and a read-only rootfs; the `slapadd` time for 500 people; the
pod's real memory; the emulation of `memberOf` by `dynlist` on static groups; the exact key names of
`LdapGroupsMapping` in POSIX mode (to be reread in Hadoop 3.4.1's `core-default.xml`); Ranger's `usersync` on
`member` and SSSD in `rfc2307bis`; the JDK's and SSSD's trust in the derived authority; the speed of grouped rendering
under mass SCIM provisioning; a real Microsoft Entra over SCIM (ADR 0121); the chain AD → Keycloak → graal →
KDC with the REAL graal-api (the K7 test bench uses a fake one); a Windows Server.
