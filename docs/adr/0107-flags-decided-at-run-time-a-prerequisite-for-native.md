# ADR 0107: Module flags are decided at runtime, not at build: a prerequisite for a GraalVM native image

**Date**: 2026-11-04, lots 2 to 6 on 2026-11-05 · **Status**: **accepted, lots 1 to 6 done**: all module
flags and all conditions outside modules except three are decided at startup; the three foundation flags are
no longer flags (decision of 2026-11-05); **3 conditions remain frozen BY CHOICE**, justified in the inventory; **native binary produced on 2026-11-06, which serves authenticated routes on 2026-11-07** (condition 2 of ADR 0103, section "Native") · **Request**: Vincent, 2026-11-04: "start the native workstream: flags decided at runtime" ·
**Follows**: [ADR 0103](0103-fast-startup-jdk-aot-cache-before-graalvm-native.md), condition 1 of native

## Context

1. **graal's flags** (`graal.<service>.<module>.enabled`, 59 in the `*Module` classes, plus about ten
   conditions outside modules) are `@ConditionalOnProperty`: a flag at `false` REMOVES its configuration from the
   context, and the contract answers 501 `feature_disabled` (rule 2 of `backend/CLAUDE.md`, `FeatureFlagsContractTest`).
2. **On the JVM, these conditions are evaluated at pod startup**: the chart decides.
3. **Spring AOT, a prerequisite for GraalVM native, evaluates conditions AT BUILD time** and writes the bean graph in stone.
   Measured on 2026-11-03 (ADR 0103): `EdgeAmqpConfiguration` (`graal.edge.enabled`, false by default) is absent
   from the generated code. A native image could no longer arm the edge on dev, or turn off a module at a customer's.
4. **Inventory as of 2026-11-04** (`AotFrozenConditionsTest`, comments excluded): **80** conditions on a property
   in the main code, of which 59 in the `*Module` classes, 12 in `app/disabled` (501 stubs conditioned on the
   disabled flag), and 9 elsewhere (edge, Keycloak, Liquibase, R2DBC, traces, SLA metrics…). The
   `@ConditionalOnMissingBean` (59) and `@ConditionalOnClass` (1) do not depend on the environment and pose
   no problem.

## Decision

**A flag no longer decides whether beans EXIST, but how they BEHAVE at startup.** The configuration
is always in the context, and the graph written out by AOT is the same whatever the flag. At startup, a
gate neutralizes what it serves when the flag is off, with the same observable result as before.

### Lot 1 (done): the 15 REST flags

> **Mechanism replaced in lot 3** (see "Lots 3 to 6"): the gate no longer replaces beans after their creation, it
> removes their DEFINITIONS before any instantiation. Lots 1 and 2 remain described as they were done.

- `@RuntimeFlag` (`app/modules`) replaces `@ConditionalOnProperty` on the 15 REST inner classes (`*.rest-api`,
  `firewall.common-rest-api`, `system.{admin,common,data}-rest-api`, `system.api-docs`). Same semantics: absent =
  enabled, any value other than `true` turns off; cascades kept (`system.rest-api` also requires
  `system.common-rest-api`).
- **`RuntimeFlagGate`** (`app/disabled`, `BeanPostProcessor`) attributes each `RouterFunction` to its flag, through the
  class that declares it. If that flag is off, the router is replaced by a router that recognizes nothing:
  the contract fallback answers 501 with the `operationId`, as before. The decision is taken once at startup.
  No per-request cost.
- **Why REST first**: their configurations only declare routers. None declares a web filter
  or an error handler; those of `system.api` belong to `mlflow` and `workspace`, outside this lot.
  Neutralizing the routes is enough to restore the previous behavior.
- **Membership by package** (`RuntimeFlags.ownerOf`): the flag of the imported configuration whose package is
  the longest. This is not the exact analysis of the graph (`DisabledModulePorts#provided`), which rebuilds the
  configurations at startup, which a native image cannot do. The rule is **verified against the exact
  analysis**, router by router, by `RuntimeFlagOwnershipTest`.

### Lot 2 (done, 2026-11-05): `notification.websocket`, `system.mlflow-proxy`, `system.workspace-proxy`

- The three inner classes move to `@RuntimeFlag` (cascade `workspace-proxy` → `shared.kubernetes-core` kept,
  read at startup). `RuntimeFlagGate` now neutralizes, in addition to routers:
  - a **`WebFilter`**: replaced by a filter that passes through (`PushHandshakeFilter`, `MlflowTenantHeaderFilter`,
    `WorkspaceProxyFilter`);
  - a **`HandlerMapping`**: replaced by a mapping that serves nothing (the mapping of the `/push` websocket);
  - a **port** (`graal.systems.*` interface, rule of `DisabledModulePorts`): replaced by a proxy that delegates to
    the OTHER adapter of the port if one remains (the primary), otherwise answers like the `DisabledModulePorts` stub
    (501). Resolved at the first call, not at startup. A port exposed under a CONCRETE type stops startup by
    naming it, rather than serving the function with the flag off.
- **What the original table did not say**: `mlflow-proxy` also imports `MlflowStoreConfig` (ADR 0042), which
  provides the model registry (only adapter → 501) and the MLflow experiment port, `@Primary` when
  `graal.mlflow.url` is set (another adapter, PostgreSQL, exists → delegation). Neutralizing the filters was not
  enough: without the "ports" part, a model registry would have been served with the flag off. No consumer
  injects a LIST of these ports (`ExperimentManager`, `ModelManager`: a single one; `ResourceRegistryBridge`:
  `getIfAvailable`, which follows the primary). A consumer taking a list would see the delegate twice: to check in lot 3.
- **`DisabledRoutes`**: its three 501 routes outside the contract (`/push`, `/mlflow/**`, `/api/w/**`) were
  `@ConditionalOnProperty(havingValue = "false")` beans, which AOT would have frozen like the rest. They are always defined,
  and their response is decided at startup on the same flag (`DisabledRoutes.whenOff`).
- **`WorkspaceProxyConfig`** receives `NamespaceUtils` through an `ObjectProvider`: its configuration is now always
  there, including when `shared.kubernetes-core` (a condition still frozen) has removed `NamespaceUtils`; the filter is then
  neutralized by the cascade and never reads this field.
- **Two new guards**:
  - `RuntimeFlagCoverageTest` (real context) classifies EVERY bean of a runtime flag: neutralized by the gate,
    or kept and inert: reached only by its flag or a flag cascading onto it, neither `Lifecycle`, nor listener,
    nor scheduled task, nor error handler, nor post-processor, except a justified list. **It re-read lot 1** and
    found two kinds that lot had not examined: the `RestApiConfig` classes are `WebFluxConfigurer`s (they set the
    same Jackson codecs, the context's `JsonMapper`, and an empty argument resolver: no effect of their own; the test
    refuses any other hook), and `JobHandler#closeLogStreams` listens to context shutdown (closes live logs
    that only its routes open). Both are admitted with their reason, in the test. `HandshakeWebSocketService` is
    an empty `Lifecycle` (the Reactor Netty strategy has none), admitted likewise.
  - `RuntimeFlagOwnershipTest` now compares attribution by package with the exact analysis for ALL beans (no longer
    only routers), with the context environment.
- **The `AotFrozenConditionsTest` ratchet saw poorly**: it read neither `@ConditionalOnExpression`, nor homegrown
  `@Conditional`, nor an annotation written as a qualified name. Widened, it found two more frozen conditions
  (`StripeConfiguration` `@Conditional(StripeConfigured)`, and the choice of the MLflow experiment adapter by
  `graal.mlflow.url`), added by hand. Total: **65 → 60** (7 removed, 2 added).

### Lots 3 to 6 (done, 2026-11-05): everything else, and a change of mechanism

**Why change.** With the remaining 42 flags (domains, repositories, storage, adapters, foundation) tentatively moved to
`@RuntimeFlag`, the lot 2 guard reported **315 beans** that "replace after creation" cannot neutralize:
246 ports exposed under their CONCRETE class (the domain managers, scanned), 22 background tasks (`JobPlanner`,
`RunEventWatcher`, `MonthlyInvoiceIssuer`…), 47 beans reached from outside their flag. Hence:

- **`RuntimeFlagGate` is a `BeanDefinitionRegistryPostProcessor`**: at startup, before any instantiation, it
  REMOVES the definitions whose guard is false, then sets a 501 stub on each port of a disabled flag that nothing
  provides anymore (same rule as `DisabledModulePorts` for an absent configuration). This is exactly the old
  behavior: the configuration does not exist, its tasks do not start, its filters and routes serve nothing.
  At AOT build (`spring.aot.processing`), it removes nothing: the written-out graph is complete.
- **Who provides what: `RuntimeFlagIndex`**, no more package rule (the S3 configurations of four flags
  share one package; `S3BlobStorageClient` is imported by three). Flags: the EXACT analysis of
  `DisabledModulePorts#provided`, with the exclusion filters of the real context; a definition provided by several
  flags goes when they are all off, a definition also provided without a flag never goes. Conditions and
  stubs: the definition metadata. On the JVM, the index is computed at startup (16 ms with default flags;
  714 ms if a flag is off, the analysis of configurations; dev and prod turn none off). In AOT mode, it is
  computed AT BUILD time by `RuntimeFlagIndexAotProcessor` (`META-INF/spring/aot.factories`) and written into
  `META-INF/graal/runtime-flag-index.tsv`, with the hints for the native image (the resource, one JDK proxy per
  stubbable port: 298).
- **`@RuntimeCondition`** (outside modules) replaces `@ConditionalOnProperty` / `@ConditionalOnExpression` /
  homegrown `@Conditional`: `graal.edge.enabled` (`EdgeAmqpConfiguration`), `graal.liquibase.enabled`, Stripe
  (`nonBlank`, Infisical's `<no value>` sentinel included), `graal.metrics.runs.enabled` (`RunSlaMetrics`),
  `graal.mlflow.url` (the MLflow experiment adapter).
- **`@RuntimeFlagFallback`** replaces the `@ConditionalOnProperty(havingValue = "false")` of the 8 hand-written
  stubs (`DisabledModuleAdapters`): they are removed at startup when their flag is ON.
- **Removed**: the two `IdentityAutoLoaderConfiguration` (`keycloak.auto-load`, never set; "deletes then recreates
  all realms at startup", `dev/keycloak/README.md`). Making them armable at startup would have been worse than
  keeping them frozen.

**Lot 6, the foundation (decided on 2026-11-05, "do what you recommend")**: `shared.common` (off, nothing
started), `shared.jdbc-core` (the database connection; off, Boot replaced it with its own) and
`shared.netty-common` (the Netty access log, no operation) are no longer flags. `PlatformCoreModule`
imports their configurations unconditionally, like `RbacSecurityConfiguration`. The properties
`graal.shared.{common,jdbc-core,netty-common}.enabled` are no longer read; no chart or values file
set them. 59 → 56 flags, `FeatureFlagsContractTest` 58/0.

**What remains frozen, and why** (`aot/conditions-figees.txt`, 3 lines; each justified in the file):

| Condition | Why it cannot be decided at startup |
|---|---|
| ~~`PlatformCoreModule`, `graal.shared.jdbc-core` (×2)~~ | ~~`R2dbcConfiguration` is OBSERVED by the `@ConditionalOnMissingBean` of Boot's R2DBC auto-configuration~~: frozen as long as it was a flag (measured: decided at startup, "does not start"); **no longer a flag** since lot 6 |
| `R2dbcConfiguration.PostgresR2dbcConfiguration` (`spring.r2dbc.type`) | its JDBC `DataSource` turns on Boot's JDBC health (`@ConditionalOnBean`); removed at startup, "dbHealthContributor : 'beans' must not be empty" (measured). Never set: absent everywhere |
| `ProtectedLiquibaseConfiguration` (`spring.liquibase.ensure.enabled`) | its `liquibase` bean is detected by Boot's database initialization, which AT BUILD time turns it into a `dependsOn` of the R2DBC beans: in AOT mode, "A component required a bean named 'liquibase'" (measured). Guardrail never enabled |
| `TracePropagationConfiguration` (`management.tracing.export.enabled`) | twin of Boot's tracing auto-configuration, itself frozen by AOT: it is set at build time, like any Boot auto-configuration property |

**The rule learned, and its guard.** Removing a definition at startup is equivalent to the old condition UNLESS
another condition has looked at it: a `@ConditionalOnBean` / `@ConditionalOnMissingBean` (evaluated during analysis) or a
computed `dependsOn`. `RuntimeFlagDecisionsContextTest` reads Boot's condition evaluation report (which names the
beans found, including for discarded alternatives) and the `dependsOn`, and refuses any definition decided at
startup that appears there. Verified that it catches the `shared.jdbc-core` case (`connectionFactory`, `r2dbcDatabaseClient`).
The `dependsOn("liquibase")` case only appears at AOT build (the JVM recomputes after the gate): only execution in
real AOT mode showed it, hence the AOT proof of each lot.

**Native.** Condition 1 of ADR 0103 (flags that are not frozen at build) is met. Condition 2
(dependencies that pass `native-image`) was **measured** on 2026-11-05, Oracle GraalVM 25.0.4, on the AOT output
above, with the reachability metadata repository 1.1.18 (214 libraries covered): eight rounds, one blocker
removed per round, replayable script `backend/tools/native/build-native.sh`.

| Round | Blocker | Removal |
|---|---|---|
| 1 | `snowflake-jdbc` embeds a native config: gRPC feature absent from the classpath | config excluded (`--exclude-config`) |
| 2-3 | the AWS SDK (`netty-nio-client`) initializes all of `io.netty` at build; a Logback logger ends up in the heap | config excluded; reachability metadata |
| 4-5 | Netty (its own config) initialized at build creates SLF4J loggers | SLF4J and Logback at build |
| 6 | `JdkDelegatingPrivateKeyMethod` calls `tcnative` at initialization | at run time |
| 7 | Netty's `BouncyCastleUtil` stores a BouncyCastle provider in the heap | at run time |
| 8 | `CleartextHttp2ServerUpgradeHandler` keeps a direct `ByteBuf` as a constant | at run time: removal confirmed at round 9 |

**The binary exists (2026-11-06).** Round 9, workstation with 98 GB and 24 cores: `native-image` produces `graal-api` (503 MB; 530 MB at round 15, with the agent's metadata) in
10 min, **22.9 GB of peak RSS** (`-J-Xmx24g`). It did not start yet; six STARTUP rounds followed, one
blocker removed per round:

| Round | Blocker at startup of the binary | Removal |
|---|---|---|
| 10 | `connectionFactory`: "Could not find a destroy method named 'dispose'": AOT sets the destroy method hint on the DECLARED type (`ConnectionFactory`) | `R2dbcConfiguration#connectionFactory` returns `ConnectionPool` (covariant return) |
| 11 | "merged.yaml missing from the classpath": `native-image` only embeds declared resources | `ClasspathResourceHints` (`RuntimeHintsRegistrar` of `aot.factories`, without a bean), guard `ClasspathResourceHintsTest` |
| 12 | no configuration read (`keycloak.admin.realm` unresolved): Boot only writes the hints for `application*.yml` if the classpath root is a DIRECTORY, and AOT ran on the jar | `build-native.sh` passes the application classes as a directory (`app/classes`), like the Maven plugin |
| 13 | `MissingReflectionRegistrationError` from RESTEasy (Keycloak admin client), absent from the metadata repository | `trace-agent.sh`: two real AOT startups under the GraalVM agent (default flags + doc, then doc and billing off) and the proof requests; merged output passed to `native-image` |
| 14 | NPE from the Azure SDK (`JdkHttpClientBuilder` reads `java.home`, null in a native binary) | `NativeJavaHome` sets `java.home` = the binary's folder, in `main`, in native only; `NativeJavaHomeTest` |
| 15 | on a NEW database: `NoSuchMethodException: liquibase…ConfiguredValueModifierFactory.<init>()`: the agent had run on an already migrated database, the fingerprint skip avoided Liquibase | the script's database must be new (the 1st agent pass applies the migrations there) and that pass forces `skip-when-unchanged=false` |

**Proven (rounds 14 and 15, disposable PostgreSQL 16.15, no Keycloak)**: on a NEW database, the binary applies the
migrations (10 changelogs, 9 `s_*` schemas, 144 tables, 52 seeded roles) and is ready in 7.4 s; readiness 200; anonymous 401;
`/tenants/graal-admin?attribute=realm` 200; `--graal.system.api-docs.enabled=true` → `/api/v1/docs` 200, `=false` →
501 `feature_disabled`; `--graal.billing.domain.enabled=false` → `Decided at startup in 7 ms … 48 definitions
removed, 11 ports in 501` (the JDK proxies of the stubs are CREATED in native). Startup up to readiness, same
workstation, `taskset -c 0,1`, already migrated database: **native 1.19-1.30 s** (7 measurements, binaries of rounds 14 and 15, 530 MB); JVM `java -jar` without AOT cache 15.2-18.9 s; JVM in Spring
AOT mode 10.3 s. RSS at readiness: 337-340 MB native, 1.08 GB JVM (default heap of a 98 GB workstation: not comparable
as is). The 7.2 s of ADR 0103 are those of the IMAGE (JDK AOT cache), on another workstation.

**The binary SERVES (2026-11-07).** Replayed against the workstation's dev stack (Keycloak 26.7.4 on 8089, S3 SeaweedFS, NEW
PostgreSQL database), `dev/smoke/smoke.sh http://localhost:8080 --sans-k3d` found what the bench without Keycloak could
not see. SERVICE rounds, one gap per round, each compared with the SAME smoke against the jar on the JVM:

| Round | Red of the binary | Cause | Removal |
|---|---|---|---|
| 16 | every authenticated request in 500 "URI is not absolute" | the `@Bean` `multiTenantAuthenticationManagerResolver` declared the interface: AOT only injects `@Value`s for the DECLARED type, `keycloak.auth-endpoint` stayed null, SILENTLY | covariant return; guard `AotDeclaredBeanTypesContextTest` (real context: every `@Bean` whose instance carries `@Value`/`@Autowired`/`@PostConstruct` or a destroy method absent from the declared type; red without the two fixes, 7 gaps, no other in the default context) |
| 16-17 | (tooling) pass 1 of the agent > 300 s on a loaded workstation; "new database" guard that refused a new database (Liquibase aligns "Previously run:               0 ") | — | 900 s timeout, ` +` expression |
| 18 | on a new database: `MissingReflectionRegistrationError` `PreconditionContainer.setOnFail(String)` | Liquibase picks the setter by its NAME in `getMethods()`, order not guaranteed: the agent had seen `setOnFail(FailOption)` (round 15 had landed on the right one) | `LiquibaseReflectionHints`: all public overloads of `liquibase.change`, `.precondition`, `.sql.visitor` |
| 19 | `GET /tenants` → `[{}]`, `/me` empty, `POST /tenants` 500 ("Cannot construct instance of graal.systems.core.Tenant … native image"), RESTEasy proxy of `RealmResource` missing | AUTHENTICATED paths: never run by the agent of a CI without Keycloak | `BoundTypesReflectionHints`: declared constructors, methods and fields of `graal.systems` and `org.keycloak.representations`; interfaces `org.keycloak.admin.client.resource` + `ResteasyClientProxy` proxies |
| 20 | `POST /tenants` 400 (`StringListMapDeserializer` without constructor), Keycloak user not found, `GET /jobs` → `[]` instead of a page | deserializers of `org.keycloak.json`; `PageImpl` serialized through a mixin, without reflection Jackson writes it as an array | `org.keycloak.json` and `org.springframework.data.domain` added to `BoundTypesReflectionHints` |
| 21 | `POST /tenants` 500 ("io.minio.BucketExistsArgs must have no argument constructor"), `GET /jobs` blocked 30 s (`Streamable.isEmpty()` by reflection), a PATCH that returns 200 WITHOUT writing | MinIO's `*Args.builder()`, Spring Data default methods, json-patch operations (Jackson 2) | `io.minio`, `org.springframework.data.util`, `com.github.fge.jsonpatch` added; and the TRACE of the dev smoke itself: `tools/native/trace-run.sh` (AOT startup under the agent during a command), VERSIONED output `tools/native/metadata/authenticated/` (3,768 types, 352 resources; names only, no values), passed to `native-image` by default |
| 22 | — | — | **parity with the JVM**: same smoke, same 12 ok and same 3 environment reds (compose Postgres on 5432, Mailpit, low-code engine absent from the bench); A5 creates a tenant AND its realm, A9 deletes them, A11 re-reads the PATCH |

Two operational findings: the binary requires a management port DISTINCT from the API port (child context frozen at
AOT; same port → "Port 8080 was already in use"): the chart already has `api.managementPort` 8081; and `java.home` without
a known command points to an EMPTY folder created for the occasion, never the current directory (review of 2026-11-07).

**CI smoke (`backend/tools/native/smoke-native.sh`, branch `feat/natif-ci`), round 19 binary, new database:
15/15**: 10 changelogs applied by the binary (144 tables), 0 ports in 501, anonymous 401, realm 200, doc 200 then 501
`feature_disabled`, billing off → 11 ports in 501, prometheus 200 on the management port and 401 on the API
one, stop on SIGTERM (143). Ready in 9 s on a new database (migrations included), 1 s afterwards; replayed green on the
round 22 binary. Round 22 binary: 559 MB, `native-image` 8 min 12 s and 21.7 GB of RSS; ready in **1.12-1.27 s with
2 CPUs** (5 measurements, `taskset -c 0,1`, migrated database), RSS 365-390 MB.

**Flags and Kubernetes client (2026-11-07, rounds 23 to 25).** Two replayable proofs, each compared with the SAME
script against the jar on the JVM: `tools/native/flags-native.sh` replays `flags/flags.tsv` of
`FeatureFlagsContractTest` on the binary (one startup per disabled flag, platform-admin token of the dev Keycloak);
`tools/native/kubernetes-native.sh` registers a kubeconfig infrastructure to k3d `graal-rt`, checks its permissions
(SelfSubjectAccessReview), reads its capacity, creates a project and a job, launches a run and deletes everything.

| Round | Red of the binary | Cause | Removal |
|---|---|---|---|
| 23 | `graal.iam.domain` or `graal.iam.jdbc-iam-storage` off: the binary does not start (`RoleManagerInputPort`) | the 501 stub of a `@Transactional` port is WRAPPED by a Spring AOP JDK proxy ([port, SpringProxy, Advised, DecoratingProxy]): it is born at startup, AOT does not see it | `RuntimeFlagIndexAotProcessor#registerStubHints` also declares this proxy (test red without it) |
| 24 | `graal.iam.domain` off: `GET /groups` never answers | `InvocationHandler.invokeDefault` (`default` method of `RbacService` on the stub) reflects in native on `proxyClassLookup` of the GENERATED proxy class, which nothing can name | `MethodHandle` (`privateLookupIn` + `unreflectSpecial`) on the interface that declares the method; parent interfaces declared |
| 24 | every kubeconfig infrastructure: 400 `KUBECONFIG_UNREACHABLE` | "Cannot construct instance of `io.fabric8.kubernetes.api.model.Config` … native image" | `BoundTypesReflectionHints`: package `io.fabric8.kubernetes.api.model` ITSELF + groups apps, batch, networking, rbac, authorization, metrics (without builders or the ~6,000 classes of the other groups); PARTIAL agent trace `tools/native/metadata/kubernetes/` (under the agent, the first SelfSubjectAccessReview times out) |
| 25 | `POST /infrastructures/{id}/check` without answer; `POST /jobs/{id}/runs` 500 | Jackson instantiates the array `InfrastructureCheck$Check[]`; FreeMarker calls `DataSize.toMegabytes()` in `job.yaml.ftl` | array type of every class of `graal.systems`, `org.springframework.util.unit`, and `INVOKE_PUBLIC_METHODS` (FreeMarker reads through `getMethods()`) |
| 26-27 | run `complete`, but declared results (`GRAAL_RUN_RESULTS`) null: the JVM returns `{"native":1}` | `RunSlaMetrics` receives `@Lazy MeterRegistry`: the lazy proxy (CGLIB) calls its target BY REFLECTION, `config()` then `timer(Meter.Id, …)` with package visibility | `BoundTypesReflectionHints#lazyInjectionTypes`: the type of every `@Lazy` injection point of graal, computed at build; for a class, declared methods of the class and its parents |

Results, round 27 binary (575 MB, `native-image` 7 min 42 s, 25.1 GB of RSS; ready in **1.05-1.11 s with 2 CPUs**,
8 measurements on rounds 25 and 27, RSS 370-396 MB):
- **flags: 42 ok, 5 red, 9 skipped** (round 24 binary, round 25 changes nothing here): the 5 reds are IDENTICAL on
  the JVM: they target the rows that `FullContext` creates in the database (`c7-infra`, `c7-project-admin`, `c7-tenant-a`);
  skipped: the 5 "A" lines (token of a user that only the harness builds) and the 4 "port" lines;
- **Kubernetes: parity with the JVM** on a DISPOSABLE k3d cluster `graal-native` (eviction thresholds at 1% like
  `orchestration.sh`: the workstation's Docker disk is 94% full, the `graal-rt` node carries `disk-pressure`): K1-K7, K9-K11
  green: infrastructure, 38/46 permissions, capacity, project, job, `bash` run `complete` in 6 s with its results read back
  (`{"native":1}`), `docker` run `complete` (second template), deletions, nothing left in `graal-run`. K8 (archived
  log) red IDENTICALLY on the JVM: 400 `TENANT_CONFIGURATION_ERROR`, the `graal-admin` tenant of the disposable
  database has no object storage;
- CI smoke 15/15; authenticated dev smoke **13 ok** / 2 environment reds (compose Postgres, Mailpit): the
  low-code engine run on the host (`uv run python -m etl.run`), **A8 green** (DAG → pandas code by the binary).

Memory measurement, round 23: with `NATIVE_XMX=14g` the binary comes out in 11 min 33 s (25% GC), 18.3 GB of peak RSS.

**CI on `build` (condition 3 of ADR 0103, 2026-11-08).** First green run: `graal-native-manual-jjvmx`, 35 min,
550 MB binary, `native-image` 22 min 52 with 8 CPUs and 22.0 GB of RSS, smoke 15/15. Four obstacles removed along the way, none
visible on the workstation:

| Run | Red | Cause | Removal |
|---|---|---|---|
| `2bkbl` | `TaskRunImagePullFailed` on `graal/graalvm-native-image:25` | private Harbor project `graal`, CI Secrets all `Opaque`: the kubelet presents none of them | `ci.pullSecret` → a CI `dockerconfigjson` Secret (`dockerconfigjson`, read robot), referenced by the `podTemplate` (#686) |
| — | the pull Secret does not appear | the Infisical operator of `build` had been stopped since 2026-11-06 ("leader election lost", container not ready): NO `InfisicalSecret` was reconciled there, for any tenant | operator pod deleted, recreated by its Deployment; nothing to change in git |
| `nxj95` | "agent defaut: not ready in 900 s", silent run | under the agent, with 8 CPUs, on a new database: 257 s to start, but above all the next row | 2400 s timeout; `trace-agent.sh` prints the end of the agent log (#688) |
| `xt8mv` | readiness probe refused until the timeout | the MANAGEMENT context only exists if `management.server.port` is distinct AT AOT TIME; the `package` step did not set it (the workstation had it through `env.sh`): a single Netty, on 18090 | `build-native.sh` runs AOT with `SERVER_PORT=8080 GRAAL_MANAGEMENT_PORT=8081` (#688); replayed on the workstation without the variable: two Netty, management 200 |

The `graal-native` CronJob took over the following night: `graal-native-msr4c` (2026-11-08, 02:43) green, `native-image`
22 min 31, 20.8 GB of peak RSS, `NATIVE SMOKE GREEN`.

**Full test bench of the binary (2026-11-08, rounds 28-29).** A stack OF ITS OWN, isolated from the workstation's (which belongs to another
worktree, with its realms):
- compose: `dev/compose.yaml` under `COMPOSE_PROJECT_NAME=graal-native`, with Postgres, Keycloak, SeaweedFS and Mailpit
  on separate ports. `COMPOSE_ENV_FILES` and `GRAAL_DEV_ENV` point to a file outside the repository, and
  `dev/keycloak/bootstrap.sh --direct-grants` bootstraps it;
- a disposable k3d cluster `graal-native` (eviction thresholds at 1%);
- the binary on the WSL host. Pods reach it through `host.docker.internal`, as they do Keycloak and S3. This name is
  set in CoreDNS NodeHosts on the `host-gateway` IP (192.168.65.254 under Docker Desktop), and the WSL host for its
  part resolves it to the published ports.

Binary of branch `fix/drapeaux-analyse-rapide`: 576 MB, `native-image` 9 min 14 then 8 min 51, 23.1-24.2 GB of
RSS, ready in 1.1 s. Each proof replayed on the JVM (same jar, same stack) before concluding:

| Proof | Binary | Reference |
|---|---|---|
| flags (`flags-native.sh`, 56 lines) | **51 ok, 5 red, 0 skipped**. The 5 "A" lines are now run with a `platform-admin` USER token. The 4 "port" lines are read from the startup decision: generated stubs, and hand-written stubs named since this round (`RuntimeFlagGate#fallbacks`). All green | JVM, same jar: the SAME 5 reds (`c7-*` lines that only `FullContext` creates) |
| Kubernetes (`kubernetes-native.sh`) | K1-K11 green, **K8 included**, once the tenant's storage is set up (`POST /tenants/graal-admin/storage`). Log archived by `RunLogArchiver`, then RE-READ after deleting the Job: 200, 25 lines | K8 identically red on 2026-11-07, for lack of storage |
| run types, on k3d (`tools/native/types-native.py`; python: `dev/seed/act4.py`) | **all `complete`**, in 10 to 35 s: `dbt` (seed, run, test; results read back), `spark` in local mode (`GRAAL_RUN_RESULTS` read back), `flink` in local mode (probe with hostile values that stayed inert), `python` with S3 library and credentials from the vault (act 4, 8 Parquet written). Flink without `number_task_managers`: with 3 TaskManagers (standalone mode, lot L04), the run asks for 5 vCPU and the API refuses it with 400 `QUOTA_EXCEEDED` (cap 4), as expected | — |
| seed (`dev/seed/seed.py`) | `energie-demo` 14 ok, `graal-admin` (trial mode) 15 ok. The seed itself first had to be fixed, independently of the binary: #699, ODRÉ 2025-2026 data with `eolien` as text | — |
| dev smoke | **17 ok, 0 red**: A1 to A11 and S1. A8 with the low-code engine run on the host, A10 on the trial mode project | — |
| low-code gallery and actions, 6 operations (`tools/native/gallery-native.sh`) | list, versions, metadata, rendering 201; actions `verify` 200 and `code` 200 (zip archive from the real engine) | JVM: same codes, same body sizes |

**Extended test bench (2026-11-08, evening, rounds 30 to 34; final binary: 576 MB, `native-image` 8 min 31 to 18 min 53 depending on load, 23-25.6 GB of RSS).** Same own stack, and:
- a second disposable cluster `graal-build` (authenticated registry, PyPI index);
- the binary DEPLOYED INSIDE the cluster for what graal-api reaches through Service DNS (kernels, endpoints, managed
  warehouses, MLflow): bench image `debian:trixie` + binary, uid 10001, frozen rootfs, Service `graal-api-svc`;
- the edge bench `dev/devices/edge-bench/e2e.sh`, in a copy that launches the native image instead of the jar.

Five native gaps, each absent from the tracing agent's path, and each removed and proven:

| Round | Red of the binary | Cause | Removal |
|---|---|---|---|
| 30 | `POST /jobs` scheduled (cron, backfill) → 500 | `@JsonSerialize(using = ZoneIdSerializer.class)` of a mixin: Jackson instantiates the NAMED class by reflection | `BoundTypesReflectionHints#jacksonHandlerTypes`: constructors of every class named by `@JsonSerialize`/`@JsonDeserialize` of a graal type (class, fields, methods) |
| 30 | `UnsupportedFeatureError: Support for Arena.ofShared is not active` (vert.x thread) | Netty 4.2 (`CleanerJava25`) frees its direct buffers through a SHARED Arena | `-H:+SharedArenaSupport` (`build-native.sh`) |
| 31-32 | SAS write to Iceberg: `Cannot initialize FileIO … S3FileIO`, then `Cannot construct instance of CreateNamespaceRequest` | the Iceberg REST facade instantiates FileIO, AWS clients and reporters BY NAME; its mapper binds requests and responses through their FIELDS | packages `org.apache.iceberg.{aws,io,metrics}` (constructors, methods) and `org.apache.iceberg.rest` (Jackson binding); resource `iceberg-build.properties` |
| 33 | `ClassNotFoundException: com.github.benmanes.caffeine.cache.SI` (Iceberg schema cache); then `Missing GenericPartitionFieldSummary(StructType)` when re-reading manifests | Caffeine 3.2 loads its generated classes by name (the metadata repository stops at 3.1.8); Iceberg's `InternalReader` instantiates its `StructLike`s through `DynConstructors` | package `com.github.benmanes.caffeine.cache` (constructors, fields); constructors of every concrete `StructLike` of `org.apache.iceberg` |
| 34 | edge: signing key "unreadable PEM", agent mode off, `POST /enrollments` → 400 | the BouncyCastle provider registers its algorithms by NAME (`…$Mappings`, SPI); nothing for bcprov 1.86 in the metadata repository | packages `org.bouncycastle.jcajce.provider.{asymmetric,digest,drbg,util}` (constructors) |

What the binary then passed, with the JVM reference when a red called for it:

| Domain | Result on the binary |
|---|---|
| run types | **dask, ray** (local mode), **flink-standalone, beam, beam-flink, spring-batch, spring-cloud-data-flow, akka-data-pipeline, pulsar, apachehadoop, apachemapreduce, hive, docker**: `complete` (`dev/smoke/types-jvm-flux/runs.py`); **sqoop-eval, sqoop-import, lowcode-java, lowcode-flink** `complete` once the proof script was fixed, its three drifts identical on the JVM (#718); **Hadoop demo** (sqoop to `s3a`, MapReduce `regions`); **sas** (6 programs: simple, S3, Iceberg through the REST facade, PostgreSQL LIBNAME, expected error and out-of-scope) and **yarn** (bridge, Hadoop 3.4.3 client, wordcount); **image builds** (image built, pushed, then a job ON it) |
| orchestration | the 10 scenarios of `orchestration/scenarios.py`: `complete`, `external`, `spark`, `workflow`, `cron` (API cut, catch-up), `backfill`, `triggers`, `alerts`, `restart` (cut workflow resumed), `replicas` (two binaries on the same database) |
| in the cluster | **MLflow** (run, proxy, model registry), **notebook** and **interactive session** (workspace, kernel reached through its Service), **serving** (endpoint, prediction, 401 guard, 503 shutdown), **managed PostgreSQL warehouse** (private and trusted infrastructure, `running` in 26 s, query through the API over pinned TLS) |
| non-regression | on the final binary: dev smoke **17/0**, seeds 15 and 14 ok, `kubernetes-native.sh` 0 red |
| edge | **whole `e2e.sh` green** on the round 34 binary (P, 0 to 8): the chart's AMQP queue, isolated site behind squid, enrollment by the agent, signed keys verified, python run delivered then `complete`, cancellation, 60 s cut (run kept in queue then delivered, expired run `RUN_EXPIRED`), continuous service, isolation between devices, forged command rejected, internal port hidden, explicit refusals |

Reds that are not due to native, identical on the JVM, each reported:
- lowcode-beam: the `beam-python` image has no `pandas`, and wants to install `s3fs` at launch (NetworkPolicy). Removed:
  pandas by #701 (image cbdf5342, already on dev and prod), `application.yml` default and proof script aligned on
  cbdf5342, `s3fs` removed from the `requirements.txt` generated for Beam (2026-11-09);
- the command of a `bash` job indented by the template broke any heredoc (#718);
- the Iceberg catalog of the facade is never created by graal-api (`jdbc.init-catalog-tables=false`): in a cluster, by
  Trino's init container; on a bench, to be created as `types-plateforme-k3s.sh` does.

Benches: settings that the dev stack usually sets were missing (`GRAAL_ICEBERG_RUN_TOKEN_KEY`,
`GRAAL_PLATFORM_WORKSPACE_PROXY_COOKIE_SECRET`, digest-pinned images), and proof scripts lagged behind
the code (session without owner, endpoint logs as an object, `executed` = 3). Resolution of container names
from WSL goes through glibc's `HOSTALIASES` (alias → `host.docker.internal`).

**Not verified**:
- any path neither run by the agent, nor traced by `trace-run.sh`, nor covered by a declared package: to be replayed after every
  addition of an authenticated route. The five gaps above are the proof: none would have been seen without the bench.

Deliverable native image: none, the binary remains a diagnostic.

**Follow-up of 2026-11-09 (binary 8, `main` 76e96a7f + beam fix; `native-image` 15 min 55, 616 MB).** Rebuilt after
37 commits, including the Kerberos routes of KG2b and KG2c, and replayed on a new own stack and disposable cluster:
- **`dlt`** (`tools/native/dlt-native.sh`): **12/12**. The proof repository is PUBLIC and published by nobody on our side:
  `dlt-hub/dlt` at the tag of the dlt image version (1.29.1), file `fruitshop_pipeline.py`, an offline pipeline to
  DuckDB shipped with dlt (`python_path: docs`, otherwise the `dlt` from the repository SOURCES masks the image's). `http`
  connection to `https://github.com` PINNED (`address`): without Cilium, a connection by FQDN answers 501
  `run-egress/fqdn`. Clone by the `git-clone` init container, run `complete` in 18 s, `GRAAL_RUN_RESULTS` exact (4 tables,
  122 rows, child table `inventory_categories` included), `dlt.rows_loaded` = 122, 12-step report, log;
- non-regression: `kubernetes-native.sh` 0 red, dev smoke **15/0** (`--sans-k3d`, seed not run on this bench).

**Follow-up of 2026-11-09, evening (binary 10, `main` 5a506f1c + MinIO metadata; 617 MB).** Replayed after KG3 (#763) and
Beam Python (#766), on a new own stack and disposable cluster: `kubernetes-native.sh` 11 green, `dlt-native.sh` 12,
`kerberos-native.sh` **12** (new: managed KDC `running`, life cycle of an "in" trust), dev smoke **15/0**,
seed 14 green (`--check` included), low-code `beam` and Beam Python on FlinkRunner `complete` (17 words, TaskManager
`flink-beam`, 0 restarts). Ready in 1.04 s.
One real gap found by the bench, invisible to the tracer: the XML responses of the MinIO client had metadata only
for `ErrorResponse` and `ElementLabel`. `XmlParserException` (`TextLabel.<init>`) when deleting a tenant, swallowed
as a warning: "the buckets remain to be cleaned by hand". The 128 `io.minio.messages.*` classes and the six other
Simple XML labels are declared in `metadata/authenticated`: 0 exceptions on the next run.

Two errors of the proof script along the way, not of the binary: `repository` requires `"type": "git"` (`GitLibrary` is
polymorphic: 400 `MALFORMED_BODY` otherwise), and the `…/measures` and `…/report` routes are read as `application/json`.

## Proofs (lot 1, 2026-11-04)

- `FeatureFlagsContractTest`: **61/0**. The 15 REST flags give exactly the previous observation (501 and
  `operationId`), this time through the gate: 32 lines "router … neutralized" in the log.
- `RuntimeFlagOwnershipTest`: attribution by package is **identical** to the exact analysis for all routers
  of the REST flags.
- `AotFrozenConditionsTest`: new ratchet, **80 → 65** frozen conditions.
- `GraalApplicationContextTest` 15/0, `OpenApiContractCoverageTest` 2/0, `ModularityTest` 3/0,
  `HexagonalArchitectureTest` 2/0. `BeanDefinitionInventoryTest`: one more definition (`RuntimeFlagGate`).
- **In real AOT mode**: `SpringApplicationAotProcessor` at build with default flags (805 sources, which
  compile), then `java -Dspring.aot.enabled=true` ("Starting AOT-processed GraalApplication"):
  - `/api/v1/docs` → **200** with the default flag;
  - `/api/v1/docs` → **501** with `--graal.system.api-docs.enabled=false` set at startup only.

  Before this lot, the configuration would have been written in at build and the flag without effect.
- Full `verify` (new database, settings of the CI sidecar): surefire 2,983 tests. Two reds on this run:
  `DisabledModulePortsTest#theFlagsAreReadFromTheModules`, which counted 53 CONDITIONAL flags (expected, it now
  counts both regimes and refuses a flag in both, green), and `HiveMetastoreProbeTest`, Docker absent at
  that moment, green when replayed alone. Guards 433/0, failsafe 94/0.

## Proofs (lot 2, 2026-11-05)

- `RuntimeFlagGateTest` 6/0 (filter that passes through, empty mapping, port alone → 501 with the function name, port
  with another adapter → delegation, port under a concrete type → explicit stop, other bean kept).
- `MlflowProxyCutAtStartupContextTest` 3/0 (real context, `graal.mlflow.url` set, flag turned off at startup): an
  experiment created and read back through the API goes through PostgreSQL and **no request** reaches the MLflow server;
  `GET /api/v1/models` → 501 `system.mlflow-proxy`; `/mlflow/**` → 501.
- `RuntimeFlagCoverageTest` 2/0 (18 flags, 0 beans out of category); `RuntimeFlagOwnershipTest` 2/0.
- `AotFrozenConditionsTest`: 60. `DisabledModulePortsTest` 7/0 (at least 18 runtime flags).
- `GraalApplicationContextTest` 15/0, `OutOfContractRoutesContextTest` 2/0, `MlflowProxyContextTest` 4/0,
  `ModelRegistryContextTest` 3/0, `MlflowExperimentsContextTest` 4/0, `BeanDefinitionInventoryTest` green.
- `guards` **445/0** (including `FeatureFlagsContractTest` **61/0**: `websocket`, `mlflow-proxy`, `workspace-proxy` and the
  `shared.kubernetes-core` cascade give the previous observation, 501), failsafe **94/0**. Surefire outside guards:
  `BeanDefinitionInventoryTest` regenerated (+3: the `DisabledRoutes` routes, always defined); still red on
  this workstation, unrelated to the lot: three Testcontainers tests whose image cannot be pulled (Keycloak, db2, mysql), and
  `DbtLineageTest` (#582), whose preliminary check looks for Jinja2 in normal mode while the template runs Python
  in isolated mode: Jinja2 is only installed here in the user site.
- **In real AOT mode** (`SpringApplicationAotProcessor` with default flags, 810 sources compiled, including
  `WebSocketConfig`, `MlflowStoreConfig` and `WorkspaceProxyConfig`), flags set at startup only:
  - default: `GET /push?token=x` → **400** (the handshake filter refuses a token in the URL);
  - `--graal.notification.websocket.enabled=false` → **401** (filter and mapping neutralized, the security chain
    answers); log: "web filter pushHandshakeFilter neutralized", "routing mapping handlerMapping neutralized";
  - `--graal.system.mlflow-proxy.enabled=false --graal.system.workspace-proxy.enabled=false`: router, filter and port
    (`mlflowModelRegistryAdapter`) of MLflow, workspace relay filter neutralized.
  - **Finding**: the MLflow experiment adapter is ABSENT from the generated code: its condition
    `@ConditionalOnExpression(graal.mlflow.url)` was evaluated at build, empty URL. It is one of the two frozen
    conditions that the widened ratchet added; it falls under lot 3.

## Proofs (lots 3 to 6, 2026-11-05)

- `FeatureFlagsContractTest` **61/0**: the same observations as before, flag by flag, AND the configuration of a
  disabled flag absent from the context. `RuntimeFlagDecisionsContextTest` 2/0 (and red, as expected, when
  `shared.jdbc-core` is tentatively moved to `@RuntimeFlag`). `RuntimeFlagGateTest` 7/0, `DisabledModulePortsTest` 7/0,
  `AotFrozenConditionsTest` (4), `MlflowProxyCutAtStartupContextTest` 3/0, `EdgeContextTest` 7/0.
- Full `verify` (new database): **guards 445/0, failsafe 94/0**; surefire 3,056 tests, red only
  `BeanDefinitionInventoryTest` (regenerated: `+StripeProperties`, the property holder that
  `@EnableConfigurationProperties` of `StripeConfiguration` registers, inert when Stripe is not configured) and five
  Testcontainers tests whose image cannot be pulled from the session (db2, mysql, mariadb, sqlserver, Keycloak).
- **Real AOT mode** (`SpringApplicationAotProcessor`, 815 sources compiled, index of 628 definitions, 298 proxy
  hints), flags set at startup only: default → index read, 25 definitions removed (stubs, edge, Stripe…),
  `/api/v1/docs` 200; `--graal.billing.domain.enabled=false` → 45 removed, 11 ports in 501;
  `--graal.edge.enabled=true` → the edge AMQP is armed (22 AMQP lines in the log, for lack of a broker).
- **JVM** (`java -jar`): the gate costs 16 ms with default flags, 714 ms with `billing.domain` off
  (startup 11.9 s → 13.9 s on this workstation); no module flag is turned off in `deploy/graal/values*.yaml`.

## Consequences

- **A single graph for all deployments**: the AOT binary (and tomorrow native) contains all configurations;
  the chart decides at startup, as on the JVM. `EdgeAmqpConfiguration`, absent from the generated code on 2026-11-03, is in it.
- **Rule from now on**: a module flag is set with `@RuntimeFlag`, a condition outside modules with
  `@RuntimeCondition`, a hand-written stub with `@RuntimeFlagFallback`. Any other property condition makes
  `AotFrozenConditionsTest` fail; freezing it requires a justified line in the inventory. A definition decided at
  startup must be looked at by NO bean condition or `dependsOn` (`RuntimeFlagDecisionsContextTest`).
- The disabling contract is unchanged: `FeatureFlagsContractTest` 61/0, same observations as before, and it checks
  again that the configuration of a disabled flag is ABSENT from the context (lots 1-2 exempted it).
- `RuntimeFlagCoverageTest` and `RuntimeFlagOwnershipTest` (lots 1-2) are removed along with the mechanism they guarded.
- Cost: 16 ms at JVM startup with default flags; 0.7 s if a flag is off; nothing in AOT mode
  (the index is read). **Re-measured on 2026-11-08 (debt 4a, closed)**:
  - the gate reports 0.5-0.9 s when a flag is off, but the FULL startup is not lengthened by it:
    17.6-19.0 s with a flag off, versus 17.8-18.7 s with default flags (`spring.context.exit=onRefresh`,
    4 CPUs, 3 runs each). The analysis loads classes that the context loads anyway;
  - an analysis reduced to disabled flags (a single pass for enabled flags) was tried. It made the
    same decisions on the 4 flags measured, but with no measurable gain: it was removed;
  - no deployment turns off a flag.

## What would change our mind

- A need to turn off a function **live**, without restart: the gate would then read the flag at every
  request. This is possible without changing the principle, at the price of one read per request.
- The decision to ship one native binary **per flag profile** rather than a single one: the gate would become useless.
  This route is cheaper in code and more expensive in operations (one image per customer).
- A need to turn off the foundation (`shared.*` removed in lot 6): it would no longer be a module flag but another
  product; and `R2dbcConfiguration` will remain observed by Boot's R2DBC auto-configuration.
