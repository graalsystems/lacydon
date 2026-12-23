# backend/FLAGS.md — the 96 auto-configurations, and the flags they become

Produced in S1 by converting the 95 `META-INF/spring.factories` to the Boot 4 idiom,
`META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`.

## Why this conversion was not optional

Boot 4.1.1's `AutoConfigurationImportSelector` reads **only** the `.imports` file:

```java
ImportCandidates importCandidates = ImportCandidates.load(this.autoConfigurationAnnotation, getBeanClassLoader());
```

A `spring.factories` carrying `EnableAutoConfiguration=` is no longer read at all — there is neither
a warning nor an error. The 96 configurations would have vanished **silently**, which is
exactly the failure mode that `docs/relaunch-plan.md` feared for the FQCN renaming.

## What was done, and what was not

| | |
|---|---|
| **Done** | 95 `spring.factories` removed, 95 `.imports` written, 96 classes kept identical |
| **Not done** | the classes are still annotated `@Configuration` and not `@AutoConfiguration`. `@AutoConfiguration` implies `@Configuration(proxyBeanMethods = false)`: putting it on 96 classes at once would change the semantics of calls between `@Bean` methods without any test covering it. Boot 4's selector does not require the annotation; it only matters for ordering hints (`before`/`after`) |
| **Not done** | replacement by an explicit `@Import` from the `app` module. `app` does not exist yet (that is step S1 of `.claude/agents/java-merge.md`, the collapse of the 10 services). The table below **is** the inventory to take up at that point: one row = one `@Import` = one flag |

## The table

"Proposed flag" column: intended name of the property that will switch the feature off (stable
contract: a feature that is switched off answers **501 `feature_disabled`**, never 404). A struck-through row: the
configuration has been imported without a flag since C7 (see the last section).


### `billing` — 4 configurations

| Maven module | Configuration class | Proposed flag |
|---|---|---|
| `billing/api` | `graal.systems.billing.ApiConfiguration` | ~~`graal.billing.api.enabled`~~ **no flag since C7** (empty configuration) |
| `billing/domain` | `graal.systems.billing.domain.DomainConfiguration` | `graal.billing.domain.enabled` |
| `billing/extensions/jdbc-billing-storage` | `graal.systems.billing.jdbc.BillingStorageConfig` | `graal.billing.jdbc-billing-storage.enabled` |
| `billing/extensions/rest-api` | `graal.systems.billing.api.RestApiConfig` | `graal.billing.rest-api.enabled` |

### `code` — 4 configurations

| Maven module | Configuration class | Proposed flag |
|---|---|---|
| `code/api` | `graal.systems.code.ApiConfiguration` | ~~`graal.code.api.enabled`~~ **no flag since C7** (empty configuration) |
| `code/domain` | `graal.systems.code.domain.DomainConfiguration` | `graal.code.domain.enabled` |
| `code/extensions/etl-interpreter` | `graal.systems.code.etl.EtlCodeInterpreterConfig` | `graal.code.etl-interpreter.enabled` |
| `code/extensions/rest-api` | `graal.systems.code.api.RestApiConfig` | `graal.code.rest-api.enabled` |

### `firewall` — 5 configurations

| Maven module | Configuration class | Proposed flag |
|---|---|---|
| `firewall/api` | `graal.systems.firewall.ApiConfiguration` | ~~`graal.firewall.api.enabled`~~ **no flag since C7** (empty configuration) |
| `firewall/domain` | `graal.systems.firewall.domain.DomainConfiguration` | `graal.firewall.domain.enabled` |
| `firewall/extensions/common-rest-api` | `graal.systems.firewall.api.common.CommonRestApiConfig` | `graal.firewall.common-rest-api.enabled` |
| `firewall/extensions/jdbc-firewall-storage` | `graal.systems.firewall.storage.jdbc.FirewallStorageConfig` | `graal.firewall.jdbc-firewall-storage.enabled` |
| `firewall/extensions/rest-api` | `graal.systems.firewall.api.RestApiConfig` | `graal.firewall.rest-api.enabled` |

### `iam` — 6 configurations

| Maven module | Configuration class | Proposed flag |
|---|---|---|
| `iam/api` | `graal.systems.iam.ApiConfiguration` | ~~`graal.iam.api.enabled`~~ **no flag since C7** (empty configuration) |
| `iam/domain` | `graal.systems.iam.domain.DomainConfiguration` | `graal.iam.domain.enabled` |
| `iam/extensions/jdbc-iam-storage` | `graal.systems.iam.jdbc.IdentityAndUserStorageConfig` | `graal.iam.jdbc-iam-storage.enabled` |
| `iam/extensions/keycloak-adapter` | `graal.systems.iam.keycloak.KeycloakConfiguration` | `graal.iam.keycloak-adapter.enabled` |
| `iam/extensions/rest-api` | `graal.systems.iam.api.RestApiConfig` | `graal.iam.rest-api.enabled` |
| `iam/scim` | `graal.systems.iam.scim.ScimApiConfiguration` | `graal.iam.scim.enabled` — SCIM provisioning of a tenant ([ADR 0121](../docs/adr/0121-scim-provisioning-of-tenant-users-and-groups.md), 2026-11-16), true by default |

### `meta` — 4 configurations

| Maven module | Configuration class | Proposed flag |
|---|---|---|
| `meta/api` | `graal.systems.meta.ApiConfiguration` | ~~`graal.meta.api.enabled`~~ **no flag since C7** (empty configuration) |
| `meta/domain` | `graal.systems.meta.domain.DomainConfiguration` | `graal.meta.domain.enabled` |
| `meta/extensions/jdbc-meta-storage` | `graal.systems.meta.jdbc.MetaStorageConfig` | `graal.meta.jdbc-meta-storage.enabled` |
| `meta/extensions/rest-api` | `graal.systems.meta.api.RestApiConfig` | `graal.meta.rest-api.enabled` |

### `notification` — 7 configurations

| Maven module | Configuration class | Proposed flag |
|---|---|---|
| `notification/api` | `graal.systems.notification.ApiConfiguration` | ~~`graal.notification.api.enabled`~~ **no flag since C7** (empty configuration) |
| `notification/domain` | `graal.systems.notification.domain.DomainConfiguration` | `graal.notification.domain.enabled` |
| `notification/extensions/jdbc-notification-registry` | `graal.systems.notification.jdbc.NotificationRepositoryConfig` | `graal.notification.jdbc-notification-registry.enabled` |
| `notification/extensions/rest-api` | `graal.systems.notification.api.RestApiConfig` | `graal.notification.rest-api.enabled` |
| `notification/extensions/simple-mail-provider` | `graal.systems.notification.mail.SimpleMailConfig` | `graal.notification.simple-mail-provider.enabled` |
| `notification/extensions/teams-webhook-provider` | `graal.systems.notification.teams.TeamsWebhookConfig` | `graal.notification.teams-webhook-provider.enabled` |
| `notification/extensions/websocket` | `graal.systems.notification.websocket.WebSocketConfig` | `graal.notification.websocket.enabled` |

### `shared` — 9 configurations

| Maven module | Configuration class | Proposed flag |
|---|---|---|
| `shared/common` | `graal.systems.common.SharedCommonConfig` | `graal.shared.common.enabled` — **no longer a flag since 2026-11-05** (ADR 0107, lot 6) |
| `shared/jdbc-core` | `graal.systems.jdbc.r2dbc.ProtectedLiquibaseConfiguration` | `graal.shared.jdbc-core.enabled` — **no longer a flag since 2026-11-05** (ADR 0107, lot 6) |
| `shared/jdbc-core` | `graal.systems.jdbc.r2dbc.R2dbcConfiguration` | `graal.shared.jdbc-core.enabled` — **no longer a flag since 2026-11-05** (ADR 0107, lot 6) |
| `shared/kubernetes-core` | `graal.systems.k8s.CoreKubernetesConfig` | `graal.shared.kubernetes-core.enabled` |
| `shared/netty-common` | `graal.systems.netty.NettyConfiguration` | `graal.shared.netty-common.enabled` — **no longer a flag since 2026-11-05** (ADR 0107, lot 6) |
| `shared/public-ips` | `graal.systems.network.PublicIpServiceManagerConfiguration` | `graal.shared.public-ips.enabled` |
| `shared/rbac-security` | `graal.systems.security.rbac.RbacSecurityConfiguration` | ~~`graal.shared.rbac-security.enabled`~~ **no flag since C7** (empty configuration) |
| `shared/rest-api-security` | `graal.systems.rest.security.RestApiSecurityConfig` | ~~`graal.shared.rest-api-security.enabled`~~ **no flag since C7** (empty configuration) |
| `shared/vault-adapter` | `graal.systems.vault.VaultConfiguration` | `graal.shared.vault-adapter.enabled` |

### `support` — 4 configurations

| Maven module | Configuration class | Proposed flag |
|---|---|---|
| `support/api` | `graal.systems.support.ApiConfiguration` | ~~`graal.support.api.enabled`~~ **no flag since C7** (empty configuration) |
| `support/domain` | `graal.systems.support.domain.DomainConfiguration` | `graal.support.domain.enabled` |
| `support/extensions/jdbc-support-registry` | `graal.systems.support.jdbc.SupportRepositoryConfig` | `graal.support.jdbc-support-registry.enabled` |
| `support/extensions/rest-api` | `graal.systems.support.api.RestApiConfig` | `graal.support.rest-api.enabled` |

### `system` — 17 configurations

| Maven module | Configuration class | Proposed flag |
|---|---|---|
| `system/api` | `graal.systems.system.ApiConfiguration` | ~~`graal.system.api.enabled`~~ **no flag since C7** (empty configuration) |
| `system/domain` | `graal.systems.system.domain.DomainConfiguration` | `graal.system.domain.enabled` |
| `system/extensions/admin-rest-api` | `graal.systems.system.api.admin.AdminRestApiConfig` | `graal.system.admin-rest-api.enabled` |
| `system/extensions/api-docs` | `graal.systems.system.doc.ApiDocConfiguration` | `graal.system.api-docs.enabled` |
| `system/extensions/baremetal-k8s` | `graal.systems.system.baremetal.k8s.BareMetalKubernetesConfig` | `graal.system.baremetal-k8s.enabled` |
| `system/extensions/common-rest-api` | `graal.systems.system.api.common.CommonRestApiConfig` | `graal.system.common-rest-api.enabled` |
| `system/extensions/data-rest-api` | `graal.systems.system.api.data.DataRestApiConfig` | `graal.system.data-rest-api.enabled` |
| `system/extensions/jdbc-job-storage` | `graal.systems.system.storage.job.jdbc.JobStorageConfig` | `graal.system.jdbc-job-storage.enabled` |
| `system/extensions/jdbc-secret-storage` | `graal.systems.system.storage.secret.jdbc.SecretStorageConfig` | `graal.system.jdbc-secret-storage.enabled` |
| `system/extensions/jdbc-timeline` | `graal.systems.system.timeline.local.TimelineConfig` | `graal.system.jdbc-timeline.enabled` |
| `system/extensions/kubernetes-scheduler` | `graal.systems.system.scheduler.k8s.KubernetesConfig` | `graal.system.kubernetes-scheduler.enabled` |
| `system/extensions/remote-code` | `graal.systems.system.code.remote.CodeConfig` | `graal.system.remote-code.enabled` |
| `system/extensions/rest-api` | `graal.systems.system.api.RestApiConfig` | `graal.system.rest-api.enabled` |
| `system/extensions/s3-data-blob-storage` | `graal.systems.system.blob.s3.S3DataBlobStorageConfig` | `graal.system.s3-data-blob-storage.enabled` |
| `system/extensions/s3-library-blob-storage` | `graal.systems.system.blob.s3.S3LibraryBlobStorageConfig` | `graal.system.s3-library-blob-storage.enabled` |
| `system/extensions/s3-model-blob-storage` | `graal.systems.system.blob.s3.S3ModelBlobStorageConfig` | `graal.system.s3-model-blob-storage.enabled` |
| `system/extensions/s3-project-blob-storage` | `graal.systems.system.blob.project.s3.S3ProjectBlobStorageConfig` | `graal.system.s3-project-blob-storage.enabled` |

### `tenant` — 6 configurations

| Maven module | Configuration class | Proposed flag |
|---|---|---|
| `tenant/api` | `graal.systems.tenant.ApiConfiguration` | ~~`graal.tenant.api.enabled`~~ **no flag since C7** (empty configuration) |
| `tenant/domain` | `graal.systems.tenant.domain.DomainConfiguration` | `graal.tenant.domain.enabled` |
| `tenant/extensions/jdbc-tenant-registry` | `graal.systems.tenant.jdbc.TenantRegistryConfig` | `graal.tenant.jdbc-tenant-registry.enabled` |
| `tenant/extensions/keycloak-identity-adapter` | `graal.systems.tenant.identity.IdentityConfiguration` | `graal.tenant.keycloak-identity-adapter.enabled` |
| `tenant/extensions/kubernetes-platform-adapter` | `graal.systems.tenant.adapter.kubernetes.KubernetesPlatformAdapter` | `graal.tenant.kubernetes-platform-adapter.enabled` |
| `tenant/extensions/rest-api` | `graal.systems.tenant.api.RestApiConfig` | `graal.tenant.rest-api.enabled` |

**Total: 65 configurations in 64 modules.** (96 in 95 at S1; workstream C3 of 2026-09-27 removed the 8 `*/extensions/remote-tenant-registry`, replaced by the in-memory bridges of `app/.../bridge/TenantRegistryBridges.java`, and their flags; workstream C6, the same day, removed the 14 other `*/extensions/remote-*` — replaced by the `IamBridges`, `NotificationBridges`, `BillingBridges`, `MetaBridges` and `FirewallBridges` bridges of the same package — and the 9 Feign `clients/*`, with their 23 flags. `system/extensions/remote-code` stays: it talks to the low-code service, not to the API.)

**Cascades (C7, 2026-09-28).** Three flags switch off others. Two because their handlers
inject the `TenantWebArgumentResolver` of a `common-rest-api` module: switching off
`graal.system.common-rest-api` also switches off `graal.system.rest-api` and `graal.system.data-rest-api`;
switching off `graal.firewall.common-rest-api` also switches off `graal.firewall.rest-api`. Their routes then
fall into the contract fallback (501). The third because the scheduler and bare metal cannot
do anything without a Kubernetes client: switching off `graal.shared.kubernetes-core` also switches off
`graal.system.baremetal-k8s` and `graal.system.kubernetes-scheduler`, whose ports then answer
501. What each flag actually does once set to `false` is measured by
`FeatureFlagsContractTest` (`app` module), row by row in
`app/src/test/resources/flags/flags.tsv`.

## At C7 (2026-09-28): 53 flags, and what each does when `false`

**Eleven configurations are no longer behind a flag** (struck through above): the nine `ApiConfiguration`,
`RbacSecurityConfiguration` and `RestApiSecurityConfig` define no bean — at most a
`@PostConstruct` that registers BouncyCastle. Setting their flag to `false` switched off nothing, and no
operation could answer 501: it was a switch that lied. They remain imported (their
module carries the ports and models the others need); no feature is removed.
`FeatureFlagsContractTest#everyFlagCutsSomething` now rejects a flag whose configuration
is empty.

Measurement of 2026-09-28 (`FeatureFlagsContractTest`, 55 cases, 0 failures; disposable local PostgreSQL, the
Testcontainers path could not be re-run because Docker on the workstation was unresponsive):

| Observation | Flags | How |
|---|---|---|
| **501 through an HTTP operation** | 47 | the contract fallback (REST module switched off), `DisabledModulePorts` (any port of a switched-off module that nothing provides any more: domains, JDBC storages, adapters), `DisabledModuleAdapters` (S3, public IPs, `mail` and `teams` channels), `DisabledRoutes` (`/push`, `/docs/**`) |
| **501 at the port** | 2 | `system.remote-code` and `tenant.kubernetes-platform-adapter`: their only caller requires a system absent from the harness (low-code service; Keycloak administration API), so the port itself is called |
| **side feature** | 1 | `system.jdbc-timeline`: writing the activity is a side effect whose errors the domain ignores (20 calls out of 20) — `PATCH /projects/{id}` answers 200, the activity is not written. Reading it (`GET /activities`) has no router: 501 fallback, whether the flag is on or not |
| **proposed foundation** | 3 | `shared.common` (does not start: `PlatformDefaultConfig`, `FreemarkerRenderer`, classes that everyone injects), `shared.jdbc-core` (the R2DBC connection; when switched off, Boot's auto-configuration replaces it), `shared.netty-common` (the access log): no operation can answer 501 |

**Decision expected from Vincent**: declare these three flags "foundation, cannot be disabled" (remove
their `@ConditionalOnProperty`, as for the eleven empty configurations), or say which operation
each one must switch off. Until it is made, their rows remain frozen discrepancies in
`flags.tsv`.
