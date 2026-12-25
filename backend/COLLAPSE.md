# backend/COLLAPSE.md — S2: the actual state of the collapse

Follows [`IMPORT.md`](IMPORT.md) (S0) and [`UPGRADE.md`](UPGRADE.md) (S1).
Flag inventory: [`FLAGS.md`](FLAGS.md).

## 1. What is done and what is not

The plan's no-breakage sequence (`docs/relaunch-plan.md` §2) has four steps. **All four are done.**
The merge of the `pom.xml` files, long held back by the fallback (§2), has been **done since workstream C8 (2026-09-29)**: **3 POMs**, see §6.

| Plan step | Status | Proof |
|---|---|---|
| 1. Rename duplicated FQCNs | **done** | 0 duplicated FQCNs in `src/main` (out of 1017 classes) |
| 2. Explicit `@Import` per module | **done** | 95 `.imports` removed; 96 configurations imported one by one by 6 classes in `graal.systems.app.modules` |
| 3. A single `CoreBeans` | **done** | `graal.systems.app.CoreBeans`; `instantFactory` ×9, `forwardedHeaderTransformer` ×8, `codecCustomizer` ×8, `keycloakAdminClient` ×2, `resteasyClient` ×2 merged; `apiRouterFunction` ×8 renamed per service |
| 4. Forked codec in `app` | **done** | `GraalInstantCodec` + `GraalCodecRegistrar` + `META-INF/services` moved; `ForkedClassesWinTest` green in `app` |
| Ports without an adapter → 501 | **done** | `graal.systems.app.disabled`; 4 ports, measured by static analysis (4 `*Adapter` interfaces without an implementation out of 91) |
| **POM merge** | **done (C8, 2026-09-29)** | 3 POMs: parent, `protocol`, `app` (134 at S0, 91 after C6); §6 |

## 2. The fallback, and why it was taken

The plan provides for this fallback explicitly ("D2 14:00 · The collapse does not compile · Keep the
per-adapter modules + the new `app` module"). This was not a compilation failure but a
sequencing decision, and it is **documented by measurements**:

1. **What blocked all onboarding was the image, not the POMs.** No `graal-api` image
   existed, and the `deploy/graal` chart fails to render as long as the tag is empty.
   The image needs **one** executable module, not eight. `app` is enough, and it exists.
2. **Merging the source trees would have destroyed the measurement.** Resource path collisions,
   counted before deciding: **54 colliding paths** if the
   `src/main/resources` and `src/test/resources` were merged per target module — including 4 `db/changelog/db.changelog-master.xml`
   in `engagement`, 2 in `identity`, and the test `application.yml`/`logback.xml` files (×13 for
   `workloads`, ×11 for `engagement`). Each one needs a manual decision.
3. **The test trees still carry 3 duplicated FQCNs** (`TestApplication` ×2,
   `ConverterTests` ×6, `RepositoryTestConfiguration` ×4): harmless as long as the modules are
   separate, blocking as soon as they are merged.
4. **The real benefit of collapsing the POMs is build time**, not correctness. `mvnw -T1C
   clean verify` runs in **2 min 11 s** over 134 modules: that is not what costs us today.

What remains to get to 8: merge the sources per target module, resolving the 54
collisions, rename the Liquibase changelogs to `<svc>-*.xml` (step 5 of
`.claude/agents/java-merge.md`, not started), and deduplicate the 3 test FQCNs.

## 3. What the first real startup taught us

`graal-api` had **never** started. It starts now — in 10 s in the image, read-only
rootfs, uid 10001, `--cap-drop ALL` — and it serves (`/actuator/health/liveness` → 200).
Getting there revealed **six defects** that no test could see, since no test
loaded the full context (this is done since workstream C7 of 2026-09-28:
`app/…/context/GraalApplicationContextTest`, through `main`, against a disposable PostgreSQL:
Testcontainers by default — **re-run on 2026-09-28 at 10:18** without `GRAAL_TEST_POSTGRES_URL`,
`postgres:16-alpine`: `guards` execution **73 tests, 0 red**; during C7, for lack of Docker,
the green runs had been obtained on a local PostgreSQL 16.15 designated by that variable):

| # | Defect | Fix |
|---|---|---|
| 1 | Nine classes named `JacksonConfiguration`, `DomainConfiguration`, `RestApiConfig`… → nine beans with the same name (`ConflictingBeanDefinitionException`) | `FullyQualifiedAnnotationBeanNameGenerator` on the `SpringApplication` |
| 2 | The 57 generated Feign client interfaces have a `contextId = "${x.contextId:${x.name}}"`: a nested placeholder with no default → `Service id not legal hostname (${catalog.name})` | `feign-loopback.yml`, generated from the generated sources — file, clients and Feign dependency removed in workstream C6 (2026-09-27), replaced by the in-memory bridges of `graal.systems.app.bridge` |
| 3 | `clients/notification` was the only one of the nine with its `@ConditionalOnProperty` **commented out** (since the legacy code): the OIDC interceptor was built without credentials and failed | condition restored |
| 4 | `TimelineConfig` scanned `fr.layer4.data.job.timeline.remote`, a package that **no longer exists** (module dropped at S0): `ActivityRepositoryAdapter` was never found | scan corrected to `…timeline.local` |
| 5 | `system/extensions/api-docs` pulls in **springdoc-openapi 1.5.8** (Boot 2 line, javax era): `NoClassDefFoundError: LocalVariableTableParameterNameDiscoverer` under Spring 7 | **switched off by its flag** `graal.system.api-docs.enabled=false` — first real use of the flag table |
| 6 | 27 mandatory properties no longer existed (they lived in the old servers' `platform-<service>.yml` files): a single missing one makes the whole startup fail | `graal-defaults.yml`, one line per property, empty values and `${VAR}` placeholders |

## 4. What is NOT verified

- **No database, no Keycloak.** `/actuator/health` answers **503** (`DOWN`): that is the correct
  behavior, not a defect. Liquibase has never run, no R2DBC query has been executed.
- **Public routes do not yet respond as expected without a database**:
  `GET /api/v1/tenants/{id}?attribute=realm` returns 401 rather than 200, because
  `TenantBasedReactiveAuthenticationManagerResolver` has to resolve the tenant in the database to
  decide; `POST /api/v1/devices` and `POST /api/v1/tickets` return 403. To be measured again with a
  seeded database; that is the job of the local loop.
- **The 501 `feature_disabled` responses have never been observed on the wire**: they require an
  authenticated request that reaches one of the four stubbed ports.
- **`wrapper-mlflow` is not mounted** in `app` (its `RestApiConfig` scans a package that
  also contains its `@SpringBootApplication` and its `@EnableWebFluxSecurity`).
- **The image weighs 588 MB**, the jar 289 MB for **577 dependencies**, including jars that nothing
  should pull in any more: `snowflake-jdbc` (30 MB), `stripe-java` (6.8 MB), `hadoop-*`, `Saxon-HE`. That is
  dependency hygiene, not addressed here.
- **Nothing has run on a cluster**: no real restricted PSA, no Kubernetes probes.

## 5. The image

`backend/Dockerfile`, target `registry.example.com/graal/graal-api:<tag>`. **Nothing is pushed
from this repository.**

- `eclipse-temurin:25-jre` base **pinned by digest** (`sha256:bb036ed6…`, OpenJDK 25.0.4+7 LTS,
  recorded on 2026-09-25);
- `uid 10001`, compatible with `runAsNonRoot` (numeric uid, not a name);
- **read-only rootfs**: `-Djava.io.tmpdir=/tmp` AND `-XX:-UsePerfData` — without the latter, the
  JVM writes `hsperfdata` under `/tmp` *before* reading `java.io.tmpdir`;
- **thin form**: `COPY app/target/graal-api.jar`, per the CI pipeline contract (by the time
  Kaniko starts, `backend/` already holds the jars from `mvnw verify`). The multi-stage step compiles
  nothing; it explodes the jar into layers (dependencies / loader / snapshots / application) so that
  290 MB are not pushed again on every commit;
- **no `.dockerignore`** in `backend/`: adding one that excluded `*/target/` would break
  the CI build.

Verified locally:

```
docker build -t graal-api:s2-local -f backend/Dockerfile backend
docker run --rm --read-only --tmpfs /tmp:rw,noexec,nosuid,size=256m \
  --user 10001:10001 --cap-drop ALL -p 8080:8080 graal-api:s2-local
# Started GraalApplication in 9.969 seconds
# id -> uid=10001(graal) gid=10001(graal)
# GET /actuator/health/liveness -> 200
```

At the time of the merge: a single replica, `Recreate` strategy in the chart, because websocket,
watcher and cron were in memory. Since then several replicas are supported and the chart deploys in
`RollingUpdate` without surge, with one replica by default (`deploy/graal/values.yaml`, `api`).

## 6. C8: the merge into three POMs (2026-09-28 → 29)

Target chosen by the review of 2026-09-27: **parent + `protocol` + `app`**, not eight modules (eight
POMs would keep the `-pl … -am` trap without bringing anything that Modulith does not provide). `protocol` keeps its
path: `web/apps/mcp/test/contract.test.ts` reads it.

**Method.** One context at a time, in the order tenant → iam → notification → billing → support →
meta → code → wrapper-mlflow → system → firewall → shared (a context only moves once nothing left
behind depends on it: every step compiles). Two commits per context: a **pure move**
(`tools/c8/move.sh`, `git mv` only, stops on collision, 11 commits and **1,607 files, all
R100**) then a **pom** commit (`tools/c8/pom.py`: direct external dependencies carried over into
`app`, broadest scope, intersected exclusions, imported BOMs, never a declaration
narrower than the scope already resolved). After each step, `tools/c8/check.sh` compares the external
runtime list of `app` with the baseline, and a full `verify` compares the **test list, name by name and
status by status** (`tools/c8/tests.py`).

**What the merge required**, each item measured at the step where it appeared:

| Problem | Fix |
|---|---|
| 33 test `logback.xml` and 30 test `application.yml` files on a single classpath; a test `application.yml` would have masked the one in `app/src/main` | a single `logback.xml`; the 10 `application.yml` files that carried configuration become `application-<ctx>-test.yml` + `@ActiveProfiles` (26 tests) |
| the full context picked up the modules' TEST configurations (`RepositoryTestConfiguration`: duplicated `instantFactory`) | the 50 `@ComponentScan` annotations exclude `TypeExcludeFilter`; `ModuleTestClassesExclusion` (test listener, test `spring.factories`) registers a delegate there **for `GraalApplication` only** |
| JUnit 4 (`migrationsupport`) disarmed tag filtering: the `guards` execution found **no** test, and the red guards ran in `default-test` | no JUnit 4 tests left; `migrationsupport` removed |
| the handler tests (`TestApplication`) saw `spring-boot-security`, which no `rest-api` module had: 401/403 everywhere | `@ModuleTestApplication` (an `app` test): a `@SpringBootApplication` that excludes security auto-configuration |
| the `TestApplication` of `system.api` picked up that of `system.api.admin` | a direct `@ComponentScan` that excludes `admin|common|data`, like `RestApiConfig` |
| Maven mediation ("nearest wins") changes path when the tree is flattened | `C8-MEDIATION` block in `app/pom.xml`: versions pinned to those of the previous jar (commons-compress 1.19, jaxb-api 2.3.1, commons-collections4 4.5.0, commons-text 1.15.0); liquibase-core, mssql-jdbc and reactor-extra, declared with explicit versions by modules, carry the jar's version; the exclusions set on `kubernetes-scheduler` set again on the two `hadoop-*` |
| `wrapper-mlflow` was in no jar: at the root of the classpath, its `logback-spring.xml` would have become graal-api's | resources under `app/src/main/resources/mlflow/`; `ModularityTest` ignores `graal.systems.mlflow` (not mounted, C14) |

**Final measurement**, against `main` (`c096d99b`) on the same day, same workstation:

| | `main` | C8 |
|---|---|---|
| POMs | 91 | **3** |
| tests / red / guards | 628 / 78 / 73 green | **628 / 78 / 73 green, 0 name-by-name differences** |
| external runtime dependencies | 474 | 475: **+ `mlflow-client` 2.13.1** (the MLflow facade is compiled into `app`) |
| `BOOT-INF/lib` | 531 | 464: 68 fewer internal jars, no external jar removed or changed in version |
| `graal-api.jar` | 270.4 MB | 279.1 MB |
| `verify -T1C -o` | 5 min 55 s | 5 min 56 s |

**Not done in C8**: `surefire forkCount=1C` (parallelizing forks with Testcontainers is an
execution change to be measured separately); upgrading the versions pinned by `C8-MEDIATION`
(commons-compress 1.19 is vulnerable); mounting MLflow (C14).

