# ADR 0103: Fast startup of graal-api: JDK 25 AOT cache and Liquibase skip first, GraalVM native later and on conditions

**Date**: 2026-11-03 · **Status**: **accepted** (in service on dev since 2026-11-04, #559; set in
`values-prod.yaml` the same day, #562, prod sync by Vincent) · request from Vincent, 2026-11-03: "the graal build must be optimized
to start very quickly. I want to start the graalvm workstream so that it boots as fast as possible […]
analyze and be critical, then implement") · **Affects**: `backend/Dockerfile`, `GraalMigrations`, `ContractOperations`,
startup probe of `deploy/graal`

## Context

1. **What had been "started".** Nothing in this repository: the `spring-native` / `native-image` profiles of the legacy monorepo were
   removed at import (S0, `backend/IMPORT.md` §2.2) and the Java CLI built as a native image became `graalctl` in Rust. The
   only reusable piece is `BeanDefinitionInventoryTest`, which already goes through `refreshForAotProcessing`, the phase
   that Spring AOT uses.
2. **Measured starting point** (2026-11-03, JDK 25.0.5 Temurin, `eclipse-temurin:25-jre` image of the Dockerfile,
   already migrated PostgreSQL 16 database, without Keycloak or S3):

   | Situation | "Started GraalApplication" | Ready (`/actuator/health/readiness` 200) |
   |---|---|---|
   | Current image, `docker run --cpus=2 --memory=2g --read-only`, the chart's JVM options | 13.1 to 14.4 s | **14.6 to 15.7 s** |
   | Same jar, 4 CPUs | 11.9 to 13.7 s | 13.0 to 15.0 s |

   The pod has `limits.cpu: 2`: that is the line that counts.
3. **Where the time goes** (timestamped log and JFR, 4 CPUs, restart at 11.9 s): JVM 0.6 s; Spring context up to the
   migrations **6.7 s**; Liquibase applying **nothing** **3.3 s** (4.9 s with 2 CPUs); end of context and Netty 1.2 s. Within
   the context: loading and verification of ~30,000 classes from 445 jars, YAML parsing (`application.yml`, and
   `merged.yaml`, 46,000 lines, read **twice**, 680 ms then 390 ms), bean type resolution. Nothing waits on the
   network: it is CPU on the `main` thread.
4. **The startup probe** (`initialDelaySeconds: 15`, `periodSeconds: 10`) capped the pod: ready at the earliest at
   15 s, then in steps of 10 s, whatever the actual startup.

## Options

| | GraalVM native (Spring AOT + `native-image`) | Spring AOT on the JVM (`-Dspring.aot.enabled`) | **JDK 25 AOT cache (Leyden, JEP 483/514/515)** |
|---|---|---|---|
| Expected gain | startup < 1 s, memory divided | ~10-20% | measured here: −20 to −45% depending on CPUs |
| **The 53 `graal.*.enabled` flags, `graal.edge.enabled`, `graal.billing.mode`…** | **frozen at build** | **frozen at build** | **unchanged** (nothing is frozen) |
| Dependencies | to be made compatible one by one (see §Trial) | none | none |
| Build | 15-30 min, 8-11 GB of RAM, dedicated image | +1 Maven step | +30 s in Kaniko, ~1 GiB |
| Steady-state throughput | lower without PGO (GraalVM CE: no PGO, Serial GC only) | identical | identical, method profiles reused |
| Reversible | no (a second build and test chain) | yes | yes (the cache is a file; bad = ignored) |

### GraalVM native trial of 2026-11-03 (facts, not opinion)

- **Spring AOT passes**: `SpringApplicationAotProcessor` on `GraalApplication` generates 772 sources (1,094 bean
  definitions written out, 2,156 reflection entries), which compile.
- **But it freezes the configuration.** The generated code only contains the beans active AT BUILD time:
  `EdgeAmqpConfiguration` (`graal.edge.enabled`, false by default) is absent from it. A native image could no longer
  arm the edge on dev through the chart (`edge.enabled`), turn off a module by its flag, or switch `billing.mode` from
  `self-hosted` to `saas`: each combination would be a binary. This is contrary to the disabling contract
  (`FeatureFlagsContractTest`, 501 `feature_disabled`) and to installation at a customer's, who sets these flags through
  `values`. `DisabledModulePorts` (a `BeanDefinitionRegistryPostProcessor` that analyzes the disabled configurations in
  a throwaway factory) is exactly the kind of mechanism that AOT runs once at build time.
- **`native-image` (GraalVM CE 25.0.2, 4 CPUs, `-Xmx11g`)**: 5 compilations, **4 walls overcome, still stuck at step
  2/8 (analysis)** after an hour of work:
  1. `snowflake-jdbc` 4.4.0 (shaded) enables Google Gax `Feature`s under their NON-shaded name → exclusion of its
     configuration;
  2. then 3. and 4.: `netty-nio-client` (AWS SDK) and `netty-codec-http` impose `--initialize-at-build-time=io.netty`,
     and Logback/SLF4J objects enter the image heap through `ResourceLeakDetector`, `Slf4JLoggerFactory`,
     `LogLevel`, `SystemPropertyUtil`… one wall per class.
  Not yet reached, and known to be problematic: Hadoop (`hadoop-common`), the Keycloak admin client
  (RESTEasy + Jackson 2), `json-patch` (Jackson 2), Liquibase (XML changelogs, reflection), PDFBox (AWT) and the
  PAdES signature, BouncyCastle as JCE provider, FreeMarker, the Azure SDKs, the Jackson 3 mixins of hundreds of DTOs, the
  JDBC drivers loaded by `ExternalDrivers`.

## Decision

1. **Now, on the JVM, without freezing anything:**
   - **JDK 25 AOT cache in the image** (`backend/Dockerfile`): jar extracted without `--launcher`, training startup
     `-Dspring.context.exit=onRefresh` in the final stage, without database or secret (`GRAAL_LIQUIBASE_ENABLED=false`, dummy
     salt), `ENTRYPOINT ["java", "-XX:AOTCache=/app/graal-api.aot", "-jar", "/app/graal-api.jar"]`. A cache that does not
     match is reported in the log (`[error][aot] … Unable to map shared spaces`) and ignored;
   - **Liquibase is no longer run when the database has already applied exactly these changelogs** (`GraalMigrations`, SHA-256
     fingerprint of the `db/changelog/**` resources, the list of migrations, the contexts and the Liquibase version,
     recorded in `s_system.migration_fingerprint` after success, under the advisory lock). Never skipped with changelog
     parameters or outside PostgreSQL; `GRAAL_LIQUIBASE_SKIP_WHEN_UNCHANGED=false` replays everything;
   - **`merged.yaml` read once** per process (`ContractOperations.load()` memoized);
   - **tight startup probe**: 5 s then every 2 s, same total budget (305 s versus 315 s).
2. **GraalVM native: not now.** It becomes an option again when the following three conditions are met, in
   this order:
   1. the flags no longer decide whether beans exist but how they behave (beans always present,
      `501 feature_disabled` decided at call time), or an explicit decision to ship binaries per flag profile;
   2. hostile dependencies are isolated or removed (Hadoop, Keycloak RESTEasy client, Jackson 2, `native-image`
      configurations of `snowflake-jdbc` and the AWS SDK);
   3. a CI able to build in 15-30 min with ~~~12 GB~~ **24 GB of heap, 28 Gi limit** (amended on
      2026-11-07 from measurement: 21.7 to 25.1 GB of RSS with `-J-Xmx24g`, 18.3 GB with `-J-Xmx14g` at the cost of +40% duration),
      and the context suite replayed on the native binary (its replayable equivalents: `tools/native/flags-native.sh`,
      `tools/native/kubernetes-native.sh`, ADR 0107 "Native").

## Measured result (2026-11-03)

Image built by this Dockerfile, `docker run --cpus=2 --memory=2g --read-only --tmpfs /tmp`, the chart's `JAVA_TOOL_OPTIONS`,
same migrated database, alternating with the previous image:

| | "Started GraalApplication" | Ready |
|---|---|---|
| Previous image (3 startups) | 13.1 / 13.9 / 14.4 s | 14.6 / 15.4 / 15.7 s |
| **AOT cache + Liquibase skip + contract read once** (3 startups) | 5.2 / 5.3 / 6.5 s | **6.8 / 6.8 / 8.0 s** |

That is **−53%** to readiness (averages 15.3 s → 7.2 s). Replayed on 2026-11-04 after a reboot of the measurement
machine (slower VM, nothing else running), final image (`-Xmx512m` at training): previous image 28.2 /
28.5 s (a first cold startup at 57 s discarded), new image **12.8 / 13.0 / 13.7 s**: **−54%**, same ratio. Breakdown with 2 CPUs: cache alone (trained without database)
16.1 → 12.9 s; cache trained WITH database (Liquibase classes included) 11.3 s: the gap disappears when Liquibase is
skipped, hence training without a database, which asks nothing of Kaniko.

Cost: image +125 MB (the cache, a layer rewritten at every commit, like the code layer), build +30 s.

Behavior: same responses as the previous image on health, info (git, build), the public realm lookup, the
documentation (`/api/v1/docs`, webjar), a 501 `feature_disabled` (`/edge/keys`), 401s. The order of JSON fields of
`GET /tenants/{id}?attribute=realm` varies from one startup to another **on the previous image too** (three startups, three
orders): a pre-existing defect, unrelated to this workstream, **fixed on 2026-11-04**: the lookup returned a `Map.of`,
whose order is random per JVM and which THROWS on a null value (a tenant without `description`, a nullable column,
returned **500 on its login page**). Order of the `Tenant` schema, absence not written; same fix for the lookup
by domain and `getEndpoints`. Proof: `PublicTenantLookupContextTest` (red before: 500), `PublicLookupBodiesTest`.

Tests (2026-11-03/04, JDK 25.0.5, local PostgreSQL 16 `max_connections=500 fsync=off` like the CI sidecar):
`GraalMigrationsFingerprintTest` (2, real database: skip proven by a deleted `DATABASECHANGELOG` row that is NOT
re-recorded; replay if skip refused, parameters set or fingerprint erased), `ContractOperationsLoadTest` (1);
**guards** on a new database 410 tests, 0 failures: fingerprint recorded once then skip in 13 contexts; **failsafe** 93/0;
default surefire 2,746 tests with 25 red, all replayed green except 4 classes that pull an image the measurement
machine's proxy refuses (MinIO, Oracle/MSSQL, OpenLDAP via `apk`): `RangeDownloadContextTest`, `S3BlobStorageClientRangeTest`,
`RunStorageCredentialsMinioTest`, `ExternalEnginesContainersTest`, `KeycloakFederationLiveTest`, not verified on the
measurement machine (the `minio/minio` image has left Docker Hub, fixed on `main` by `f0cbf126`), **green in CI**: pipeline
`graal-api-b5772` (68278970, which carries this workstream), `maven-verify` 3264/0, signed image, 0 CRITICAL.
`deploy/check-charts.sh graal` green.


> **Follow-up, 2026-11-05**: condition 1 of native (flags that are not frozen at build) is met by
> [ADR 0107](0107-flags-decided-at-run-time-a-prerequisite-for-native.md): `EdgeAmqpConfiguration` is now in
> the generated code, and `--graal.edge.enabled=true` at startup of an AOT binary arms it. Conditions 2 (dependencies)
> and 3 (CI) remain due; condition 2 was measured the same day (eight rounds of `native-image`, five blockers
> removed, the sixth inconclusive for lack of memory): see ADR 0107 and `backend/tools/native/build-native.sh`.
>
> **Follow-up, 2026-11-07**: condition 2 **met** on a workstation: the binary is produced (559 MB) and SERVES: same authenticated
> dev smoke as the JVM, same results; ready in 1.12-1.27 s with 2 CPUs (ADR 0107 "Native", rounds 9 to 22).
> Condition 3 **written, not executed**: nightly diagnostic `graal-native-pipeline` (branch `feat/natif-ci`) and
> CI ceilings; its smoke checks 15 expectations without Keycloak, it is not the
> context suite. The "~12 GB" of condition 3 is contradicted by measurement: **21.7 to 24.6 GB of RSS** with
> `-J-Xmx24g`, a figure to amend or re-measure with less heap (Vincent's decision). **Re-measured the same day with
> `NATIVE_XMX=14g`** (round 23, same workstation, 24 cores): the binary comes out, in **11 min 33 s** instead of 8 min (25% of the
> time in GC) and **18.3 GB** of peak RSS instead of 21.7: "~12 GB" is still wrong even with 14 GB of heap; condition 3
> AMENDED accordingly (24 GB of heap, 28 Gi limit, Vincent's decision of 2026-11-07); the CI keeps
> 24 GB (28Gi limit). The binary is not shipped.
>
> **Condition 3 MET on 2026-11-08** on the CI: `graal-native-manual-jjvmx` (SHA `fd290ce1`), green in
> 35 min: `package` 2 min 19, `native` 31 min 28 (tracing agent on a new database then `native-image` in 22 min 52 with
> 8 CPUs, **22.0 GB** of peak RSS, under the 28Gi limit), `smoke` 15/15 (ready in 11 s on a new database, 10 changelogs
> applied by the binary, 11 ports in 501 with the flag off). 550 MB binary. Four actions to get there: ADR 0107
> "Native", "CI on `build`".

## Consequences

- **The cache must be produced in the final stage.** The JVM checks the path, size and timestamp of each jar:
  a jar copied or touched after training invalidates the cache (measured: "timestamp has changed").
- **A JVM option that touches modules invalidates part of the cache** (measured with JFR: "Mismatched values for
  property jdk.module.addmods", 13.5 s instead of 11.3 s). `-XX:+ExitOnOutOfMemoryError`, `-XX:MaxRAMPercentage`,
  `-Duser.timezone` have no effect. Before adding an option to the chart's `JAVA_TOOL_OPTIONS`, look at the log.
- **A GC different from the training one** (Serial instead of G1): the cache is used, without warning (measured).
- **A database hand-edited behind Liquibase** is no longer repaired by a mere restart: set
  `GRAAL_LIQUIBASE_SKIP_WHEN_UNCHANGED=false` for one startup, or `delete from s_system.migration_fingerprint`.
- **Built by Kaniko and in service** (2026-11-04): the training step passes in CI (`graal-api-b5772`, image
  `sha256:42d42a66…e63e`), the image runs on dev (#559) and is set for prod (#562). **Not verified from here** (the measurement
  session reaches neither the cluster nor Tekton): the pod log: no `[error][aot]` line, `Started GraalApplication in`
  under 10 s, "fingerprint … recorded" then "already applied".

## What would change our mind

- **To go native sooner**: a need for sub-second startup (scale to zero, one pod per
  tenant), or memory divided by three; and the decision to freeze the flags per binary. The three conditions
  of §Decision remain the way.
- **To remove the AOT cache**: a startup on dev that gains nothing (permanent `[error][aot]` log), a registry
  cost judged too heavy (+125 MB per image), or a JDK upgrade that breaks it without fallback.
- **To remove the Liquibase skip**: a database edited outside Liquibase that is no longer repaired at restart
  without the documented action being enough, or a divergence between the fingerprint and what Liquibase would have applied.

## Next leads (not done)

- Richer training (a few requests before exit): would cover the classes of the request path; requires
  a full startup, hence a database, in the build.
- `merged.yaml`: reading it in PARALLEL with the context (a thread started from `main`) was tried on 2026-11-04 and **removed**,
  with no measurable gain (2 CPUs, three startups per image alternating: 11.0 to 12.4 s versus 10.7 to 12.1 s: the second
  CPU is already used by the JIT). An index produced at build time remains possible, but at the price of regenerating it at every change of the
  contract; only to be attempted with a profile that shows this item above the noise.
- Background initialization of slow beans (`@Bean(bootstrap = BACKGROUND)`, Spring 6.2+) after per-bean profiling.
- JDK 26+: compiled code in the AOT cache (Leyden), to re-measure at the version upgrade.
