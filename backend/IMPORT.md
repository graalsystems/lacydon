# backend/IMPORT.md — S0 import of the legacy backend

**READ-ONLY** source: `~/git/team/platform/application/api` (former GitLab monorepo
`platform/application`). Nothing is written to the legacy tree, and no sensitive value is copied from it.

**Allowlist** import: what is explicitly kept is copied, the rest is not.

| | Legacy | `backend/` after S0 |
|---|---|---|
| Maven modules (`pom.xml`) | **217** | **133** |
| Tracked files | ~3,620 | 2,058 |

## 1. What is imported

| Directory | Contents |
|---|---|
| root | `pom.xml`, `mvnw`, `mvnw.cmd`, `.mvn/` (wrapper *properties* only, not the jar), `.gitignore` |
| `protocol/` | OpenAPI contract and generated sources |
| `clients/` | `common`, `iam`, `tenant`, `system`, `billing`, `notification`, `meta`, `code`, `firewalls` — only what the kept modules need |
| `shared/` | `common`, `core`, `core-security`, `jdbc-core`, `kubernetes-core`, `netty-common`, `public-ips`, `rbac-security`, `rest-api-core`, `rest-api-security`, `vault-adapter` |
| `iam/`, `tenant/`, `system/`, `firewall/`, `billing/`, `support/`, `notification/`, `meta/`, `code/` | `api`, `domain`, `server` + the kept `extensions` (§2); `system/jobs/kubernetes-tasks` |
| `wrapper-mlflow/` | As is |

## 2. What is removed, and why

### 2.1 Whole services not imported

| Removed | Reason |
|---|---|
| `quota/`, `search/`, `edge/`, `gateway/` | Out of v1 scope (`docs/relaunch-plan.md`, "v1 scope") |
| `cli/` | Separate tool, outside the monolith |
| `integration-test/` | Rewritten in S2 with Testcontainers |
| `extras/` | Java Service Wrapper zip (Tanuki, **GPLv2** — incompatible with the intended distribution) |
| `images/`, `dev/`, `distribution/` (root) | Replaced by `runtime-images/` and `dev/` of the graal repo |
| `register.sh`, `README.adoc`, `MISSING.properties`, `third-party-file.ftl`, `NOTICE`, `.dockerignore` | Artifacts of the old pipeline |

### 2.2 Modules removed within the kept services

Each removal = deleting the directory **+** the `<module>` in the parent pom **+** the
dependency in the `server` / `distribution` poms.

| Service | Modules removed | Reason |
|---|---|---|
| `system` | `local-server`; `extensions/local-{billing,code,firewall,iam,meta,tenant-registry}` | Legacy in-process duplicates; replaced in S6 by `runAsSystem()` *bridges* |
| `system` | `extensions/{aws-eks, azure-aks, azure-blob-storage, azure-identity, azure-log-analytics, azure-applicationinsights-monitoring, gcp-gke, gcp-gcs-storage, scaleway-kapsule, yarn-bridge}` | Multi-cloud and Hadoop out of v1 scope (target: self-hosting) |
| `system` | `extensions/search-elasticsearch`, `extensions/remote-timeline` | `search/` is not imported; `jdbc-timeline` is kept as the local implementation |
| `system` | `extensions/{victoriametrics-metrics, metrics-monitoring, baremetal-loki-logging}` | Legacy observability; **verified**: no kept module depends on it, compilation succeeds without it |
| `meta` | `proxy/`, `extensions/{base-thrift, hive-thrift, proxy-thrift}` | Hive Thrift metastore + committed generated Thrift code. `api`/`domain`/`jdbc-meta-storage`/`rest-api` are kept |
| `code` | `extensions/sas-interpreter`, `extensions/sas-lang` | The whole SAS chain (ANTLR, generated parser, Beam interpreter). `domain`, `rest-api` and `etl-interpreter` are kept: low-code downloads the code through `/api/v1/code?download` → `EtlInterpreter` |
| `billing` | `extensions/stripe-billing-repository`, `jobs/` (`common-tasks`) | Stripe out of v1 scope |
| `notification` | `extensions/twilio-sms-provider` | SMS out of v1 scope |
| `clients` | `go`, `python`, `quota`, `search`, `timeline` | Clients for other languages and for the services not imported |
| all | `distribution/` (9 modules) | appassembler / Java Service Wrapper (Tanuki, GPLv2) |
| all | per-service `Dockerfile` (10) | A single image in S10 |

No `spring-native` / `native-image` profile and no appassembler plugin remains in the imported
poms (verified with `grep`).

### 2.3 Files removed within kept modules

| Legacy file | Reason |
|---|---|
| `shared/kubernetes-core/src/test/java/.../FailTests.java` | Contains a private key in cleartext |
| `system/domain/src/test/java/.../MyTests.java` | Contains a private key in cleartext |
| `system/domain/input.txt.sig` | Signature tied to the key above |
| `system/extensions/jdbc-job-storage/.../data/local/WAIT_updates-0.2-data-infrastructure.csv` | Dead dataset: base64 kubeconfigs, private keys, Azure AD secret, AWS key |
| `billing/domain/src/main/resources/sign.jks` | **Cryptographic material** (keystore for signing PDF invoices). See §5, item 1 |
| `system/server/src/main/java/.../Crypto.java` | Dead utility, unreferenced (verified) |
| `wrapper-mlflow/src/main/resources/prediction.env` | Token in cleartext |

## 3. Java 17 without preview features

`--enable-preview` was removed from the three places in the root `pom.xml` (compiler, surefire,
failsafe), as was `-Xlint:preview`.

The pattern `switch` statements (`case <Type> <var> -> ...`, JEP 406, a preview feature under JDK 17) were
rewritten as `if / else if` chains with pattern `instanceof` (standard since Java 16).
**Behavior-preserving rewrite**: same test order, same returned values, same
default exception.

| File | `switch` rewritten | `case` labels (of which commented out) |
|---|---|---|
| `system/extensions/kubernetes-scheduler/.../k8s/JdbcUtils.java` | 4 | 25 (+3) |
| `system/extensions/kubernetes-scheduler/.../k8s/KubernetesDataWarehouseSchedulerAdapter.java` | 1 | 1 |
| `system/extensions/kubernetes-scheduler/.../k8s/KubernetesStreamSchedulerAdapter.java` | 1 | 1 |
| `system/extensions/remote-billing/.../billing/remote/Converter.java` | 2 | 9 |
| `system/domain/.../domain/EventManager.java` | 1 (statement) | 8 |
| `system/domain/.../domain/DataWarehouseManager.java` | 1 (statement) | 2 |
| `system/domain/.../domain/StreamManager.java` | 1 (statement) | 2 |
| `support/extensions/remote-billing/.../billing/remote/Converter.java` | 2 | 10 |
| `support/extensions/remote-notification/.../RemoteMessageSenderAdapterImpl.java` | 1 | 3 |
| `support/domain/.../ActionManager.java` | 1 | 1 |
| `support/domain/.../TicketManager.java` | 1 | 1 (+2) |
| **Total** | **16** | **63 (+5)** |

Two preview features of another kind, in `switch` statements on `String`:
`case null ->` in `billing/extensions/rest-api/.../CostHandler.java` and `.../UsageHandler.java`.
The legacy code treated "query parameter `for` absent" as "`tenant` dimension"; this is
now written at the source (`request.queryParam("for").orElse("tenant")`), and the `switch` no longer has
a `null` branch — identical behavior, including the error `default ->`.

> The first import pass had only found the `case <Type> <var> ->` cases (expression form).
> The three **statement** `switch` blocks (`case <Type> o:` … `break;`) and the two `case null` were only
> revealed by a **clean** compilation (`clean`) without `--enable-preview`: an incremental
> compilation lets them through.

Another Java 17 cleanup in the root pom: `-XX:MaxPermSize=256m` removed from the failsafe argument
line (option dropped since Java 8; the 17 JVM refuses to start with it).

## 3 bis. Legacy build plugins neutralized

Two plugins of the legacy build turned `./mvnw -T1C verify` red for reasons unrelated to the
code. They are not deleted, they are **taken out of the lifecycle**, with the command to
run them by hand.

| Plugin | Where | Problem | What was done |
|---|---|---|---|
| `org.liquibase:liquibase-maven-plugin:4.6.2` (`dropAll` + `update` in `pre-integration-test`) | the 9 `*/extensions/jdbc-*` modules | (1) `dropAll` targets `${db.url}`, i.e. `localhost:5432` by default: wiping the wrong local database is one character away (a risk already flagged in `docs/relaunch-plan.md`); (2) even when neutralized with `<skip>`, the plugin opens and closes a Liquibase `Scope` — in a parallel `-T1C` build, two modules interleave and the build breaks with `Cannot end scope … when currently at scope …` | `<executions>` block removed (the `<configuration>` stays, with `<skip>${skip.integration.tests}</skip>`). Manual run: `./mvnw -pl <module> liquibase:update -Dskip.integration.tests=false -Ddb.url=…`. The test schema will be set up by Testcontainers in S2 |
| `com.github.eirslett:frontend-maven-plugin:1.12.0` (MJML → HTML) | `notification/domain` | Downloads node v16.3.0 (~80 MB) **into the source tree** and then runs `npx` with the "yes" option on the **latest** version of mjml: non-reproducible build, and as of 2026-09-24 that mjml version no longer starts on node 16 (`undici` uses private `#target` fields, node ≥ 18 required) | Plugin moved into an `mjml` profile (opt-in). `register.html` / `welcome.html` are committed next to the `.mjml` files. Regeneration: `./mvnw -pl notification/domain -Pmjml generate-resources`. To be taken up in S3: pin the mjml version and raise `nodeVersion` |

> Incidentally: `notification/domain/node/node`, the **79 MB node binary** downloaded by this
> plugin, had been committed by the first import pass. It is removed and ignored
> (`backend/.gitignore`).

## 4. Ports left without an adapter → S2 *stubs*

Four port interfaces no longer have an implementation on the classpath. In S2 they get either
a no-op adapter or a `feature_disabled` **501** routing (never 404 — rule 2 of
`CLAUDE.md`).

| Port | Declared in | Legacy implementation removed |
|---|---|---|
| `MetricRepositoryAdapter` | `system/api/.../job/adapter/` | `system/extensions/victoriametrics-metrics` |
| `SearchOperationAdapter` | `system/api/.../job/adapter/` | `system/extensions/search-elasticsearch` |
| `RemotePaymentMethodRepositoryAdapter` | `billing/api/.../billing/adapter/` | `billing/extensions/stripe-billing-repository` |
| `RemoteTransactionRepositoryAdapter` | `billing/api/.../billing/adapter/` | `billing/extensions/stripe-billing-repository` |

## 4 bis. Result of `./mvnw -T1C verify` (2026-09-24)

`BUILD SUCCESS` — but **the tests are not green**. The root pom carries
`<testFailureIgnore>true</testFailureIgnore>` (inherited from the legacy code): a red test does not
fail the build. It is a trap to be aware of; removing it is part of S2, not S0.

| | |
|---|---|
| Test classes run | 65 |
| Tests | **254** |
| Failures (`failures`) | **56** |
| Errors (`errors`) | **45** |
| Skipped (`skipped`) | **0** |
| Integration tests | **not run** (`skip.integration.tests=true`, see §3 bis) |

S0 fixes none of these tests (as instructed by the brief). Causes, by family:

| Family | Volume | Cause |
|---|---|---|
| External service required | ~11 errors | `PublicIpsTests` (outbound HTTP call), `EtlInterpreterTests` (low-code FastAPI on `localhost:8000`), `ImageCheckingRunEnricherTests` (DNS resolution of a registry), `clients/*/ClientTests` (`OAuth2AccessDenied`: no Keycloak) |
| PostgreSQL required | ~12 errors | `R2dbcExperimentRepositoryAdapterImplTests`, `RemoteUsageRegistryAdapterImplTests` |
| FreeMarker templates: field missing from the test data | ~35 | `apiserver` (`kubeconfig.ftl`, 21×), `run.metadata` (`job.yaml.ftl`, 18×), `job.options.driverInstanceType` (`spark.run.sh.ftl`, 9×), `workspace.type` (`workspace.network-policies.yaml.ftl`, 3×). The tests call the rendering engine directly, without going through the code that populates these keys |
| REST / JSON expectations | ~40 failures | Null `Content-Type` instead of the `application/vnd.graal.systems.v1.*` type, `200` instead of `404`, `401` instead of `200`, `resources.requests` missing from the JSON |
| Hardcoded Windows path | 1 error | `DataTests.test` reads `C:\Users\devil\IdeaProjects\team\…` |
| **S0 regression** | **2 errors** | `InvoiceManagerTests.renderPersonalInvoice` / `renderProfessionalInvoice`: `FileNotFoundException` on `sign.jks`, deliberately not imported (§2.3, §5 item 1) |

Verified: the three `switch` statements I rewrote in `system/domain` are covered by tests that
**pass** (`EventManagerTests.getInstanceTypes_bash`, `getInstanceTypes_spark`); the only red test
of that class, `processEvent`, does not call the rewritten method.

> **No legacy baseline.** No `mvn` was run on `~/git/team`: that would write
> `target/` directories into a tree declared read-only. So I cannot *certify* that the other 99
> red tests were already red before the import — I can only show that their causes (network,
> database, field missing from test data, Windows path) are unrelated to the S0
> changes, and that the modules concerned have had no source code change, except the
> `sign.jks` case above.

## 5. Open points / known gaps

1. **Missing `sign.jks`.** `billing/domain/.../InvoiceManager.addSignature()` loads
   `ClassPathResource("sign.jks")`. The keystore is not imported (cryptographic material). Signing
   PDF invoices will fail until a keystore is provided by configuration
   (S2: path + password as `${VAR}`, or feature switched off → 501). It is the **only** classpath
   resource that is referenced and absent (checked exhaustively on `ClassPathResource(...)`,
   `getResourceAsStream(...)` and `classpath:...`).
2. **FreeMarker templates referenced and absent**, already absent **in the legacy code** (an earlier
   regression, not caused by the import): `mxnet.mxnetjob.yaml.ftl`,
   `stream.network-policies.yaml.ftl`, and a dynamically built name
   (`kubernetes.yaml…ftl`). `kubeconfig.ftl` and `kubeconfig.yaml.ftl`, on the other hand, **have been
   restored**: they had not been left out because of their content but silently swallowed by the
   `kubeconfig*` rule of the root `.gitignore` (anti-token hygiene). They are templates with no
   values at all — the token and CA are read at run time from
   `/var/run/secrets/kubernetes.io/serviceaccount/` — and `kubeconfig.ftl` is called twice by
   `KubernetesJobSchedulerAdapter`. The re-inclusion is in `backend/.gitignore` (a deeper `.gitignore`
   takes precedence), so as not to weaken the repository's general rule.
3. **`shared/kubernetes-core` still pulls in the cloud SDKs** (`google-cloud-compute`,
   `google-cloud-container`, `azure-spring-boot`) for the `gke`/`aks` modes of
   `DefaultKubernetesClientFactory`, although all the `aws-*`/`azure-*`/`gcp-*` modules have been
   removed. A large volume of dependencies for dead code: to be cut in S2.
4. **Liquibase substitution** of the `${...}` in the `loadData` CSVs and one `valueComputed`:
   see `ENV.md` §4.1.
5. **`spring.profiles.active: local,local-vincent`** removed from all the `platform-*.yml` files:
   `SPRING_PROFILES_ACTIVE` must now be provided. The `on-profile: local-vincent` blocks remain
   (inert) and will be removed with the rest of the legacy configuration in S2.
6. `drop-first` / `dropFirst`: **`false` everywhere** (verified).
7. The `META-INF/spring.factories` files (95 files) are **kept as they are** in S0; removing them
   in favor of one `XxxModuleConfiguration` per module is step S1 of
   `.claude/agents/java-merge.md`.
