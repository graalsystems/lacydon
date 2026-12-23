# ADR 0008 — Spring Boot 4.1 and Java 25 from S1

- **Status**: accepted
- **Date**: 2026-09-24
- **Decider**: Vincent Devillers
- **Replaces**: line P2 of `../relaunch-plan.md` ("Boot 2.7.18 only if
  a 3 h timebox is enough. Boot 3 outside the 2 weeks")

## Context

The relaunch plan kept the backend on Spring Boot 2.6.2 and Java 17, with an explicit
justification: "Boot 3 is blocked by the R2DBC forks and preview mode". Preview mode was
removed at S0 (`backend/IMPORT.md` §3). That left the three R2DBC forks, given as the real
blocker.

The first task of S1 was therefore to investigate them, fork by fork, before any other decision:
find the upstream bug each one fixed, compare it with the original class of the time,
look for the upstream fix and the version where it landed.

## Verdict on the three R2DBC forks

Method: whitespace-insensitive diff between each fork and the original source of the jar of the
time (`spring-r2dbc-5.3.14-sources.jar`, `spring-data-r2dbc-1.5.10-sources.jar`,
`r2dbc-postgresql-1.0.1.RELEASE-sources.jar`), then against the sources of the versions shipped by
Boot 4.1.1 (`spring-r2dbc-7.0.9`, `spring-data-r2dbc-4.1.1`, `r2dbc-postgresql-1.1.2.RELEASE`).
The forks had been re-indented (tabs → spaces), which hides their real content behind
a raw diff of several hundred lines.

| # | Fork | Real difference from upstream | Cause | Verdict |
|---|---|---|---|---|
| 1 | `org.springframework.r2dbc.core.DefaultDatabaseClient` (563 lines) | **a single line**: `Collectors.summingInt(Integer::intValue)` → `summingLong(Long::longValue).map(e -> e.intValue())` | This is not an upstream bug. The legacy had pinned `r2dbc-spi 1.0.0` / `r2dbc-postgresql 1.0.1` under Boot 2.6.2, while Spring Framework 5.3 was compiled against `r2dbc-spi 0.8` where `Result.getRowsUpdated()` returns `Publisher<Integer>`. In 1.0 it returns `Publisher<Long>`: a binary incompatibility, not a code defect | **Removable.** Spring Framework 6.0 took `r2dbc-spi 1.0` as its base; `spring-r2dbc 7.0.9` natively writes `.cast(Number.class).collect(Collectors.summingLong(Number::longValue))` and `sumRowsUpdated` returns `Mono<Long>` |
| 2 | `org.springframework.data.r2dbc.core.DefaultDatabaseClient` (1,709 lines) | **the same single line**, at the same place | Same | **Removable, twice over.** (a) Fixed upstream like no. 1; (b) the forked class was already `@Deprecated since 1.2` and **no longer exists at all** in `spring-data-r2dbc 4.1.1` (checked: 0 `DatabaseClient` entries in the jar). Moreover it was already **dead** in our code: the 47 imports of `DatabaseClient` all target `org.springframework.r2dbc.core.DatabaseClient` |
| 3 | `io.r2dbc.postgresql.codec.InstantCodec` (77 lines) | `TIMESTAMPTZ`/`TIMESTAMPTZ_ARRAY` → `TIMESTAMP`/`TIMESTAMP_ARRAY` in the constructor, and `getDefaultType()` returning `null` | **This is not a bug fix**: it is a choice to align with the schema. The schema's 99 date columns are declared `timestamp` without time zone (Liquibase property `timestamp.type`, `value="timestamp" dbms="postgresql"`). The native codec sends `Instant` parameters with the OID `TIMESTAMPTZ` (1184); PostgreSQL then applies an assignment conversion whose result depends on the `TimeZone` setting of the server session. `r2dbc-postgresql 1.1.2` still makes this choice: upstream will never "fix" it | **Still necessary — but rewritten, and it is no longer a fork.** See below |

### What replaces fork no. 3

Rather than putting back a class that **shadows** `io.r2dbc.postgresql.codec.InstantCodec` on the
classpath — which depends on load order and breaks silently at every driver upgrade —
the behavior is reexpressed through the driver's public API:

- `io.r2dbc.postgresql.codec.GraalInstantCodec`: a class **named differently**, which shadows
  nothing. It stays in the `io.r2dbc.postgresql.codec` package because its parent class
  `AbstractTemporalCodec` is package-private there — that is the only remaining constraint;
- `graal.systems.jdbc.r2dbc.GraalCodecRegistrar`: a `CodecRegistrar` (public SPI of the driver) that
  does `registry.addFirst(...)`, hence **deterministic** precedence over the native codec;
- declared in `META-INF/services/io.r2dbc.postgresql.extension.Extension`: extension
  auto-detection is on by default, including when Spring Boot builds the `ConnectionFactory`
  from an R2DBC URL.

`ForkedClassesWinTest` (in `shared/jdbc-core`, name set by `.claude/agents/java-merge.md`)
proves the four points: no upstream class is shadowed (each class does come from its original
jar), spring-data's `DatabaseClient` has disappeared, the registrar is indeed discovered by
`ServiceLoader` and registers itself first, and an `Instant` goes out with OID 1114 and not 1184.

Known and accepted gap: the decoding time zone is `ZoneId.systemDefault()` (the driver's default);
an explicit `timeZone` in the R2DBC URL would not be picked up.

### What it would take to remove no. 3 too

Migrate the columns to `timestamptz`. The current decoding already applies `ZoneId.systemDefault()`
on the JVM side, so the whole setup implicitly assumes JVM = server = UTC. This is schema
work (Liquibase) and verification on a real database: outside S1, to be scheduled at S2.

## Consequence: the migration is not blocked

The announced blocker did not exist. Two forks out of three were dead code or fixed upstream
since Spring Framework 6.0; the third was never a bug fix and is reexpressed in
40 lines of public API. Vincent's decision of 2026-09-24 is therefore tenable:

- **Spring Boot 2.6.2 → 4.1.1** (Spring Framework 7.0.9, Spring Data 2026.0.1);
- **Java 17 → 25 LTS** (`maven.compiler.release`);
- **Jackson 2 → 3** (`tools.jackson.*`), with `jackson-2-bom 2.21.5` kept for third-party SDKs;
- `javax.*` → `jakarta.*`;
- `META-INF/spring.factories` → `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`.

The real hard points of S1 are elsewhere, and the plan had not identified them:

| Hard point | Nature |
|---|---|
| `clients/*` (9 Feign modules) | `OAuth2FeignRequestInterceptor`, `OAuth2ClientContext` and `ClientCredentialsResourceDetails` come from `spring-security-oauth2`, a project at end of life since 2019. `spring-cloud-openfeign 5.0.3` only publishes `OAuth2AccessTokenInterceptor` |
| `spring-cloud-openfeign 5.0.3` | Published against Boot **4.0.8**, not 4.1.x: combination not covered by the Spring Cloud release train |
| `shared/kubernetes-core` | Pulls `azure-spring-boot 2.3.5` (artifact of the Boot 2.3 era) for the `gke`/`aks` modes of `DefaultKubernetesClientFactory`, although all the `aws-*`/`azure-*`/`gcp-*` modules were removed at S0 |
| `org.mlflow:mlflow-client` | Third-party SDK frozen on Jackson 2 and protobuf |
| `openapi-generator-maven-plugin 5.3.1` | Generates `javax` + Jackson 2 + Spring Cloud OpenFeign 3 in 8 `clients/*` modules |

## Alternatives rejected

- **Staying on Boot 2.6.2**: out of support since 2022, and Java 25 cannot compile against
  Spring 5.3.
- **Intermediate step through Boot 3**: a double pass `javax`→`jakarta` then Jackson 2→3, for a
  foundation we would leave immediately. The cost of the double migration exceeds that of the direct jump.
- **Keeping fork no. 3 in `app` with classpath shadowing** (the solution planned by the brief):
  works, but makes the correctness of writes depend on classpath order. `addFirst` on
  the registry gives the same precedence without that fragility.

## Postscript: there were five forks, not three

The plan only knew of three. Investigating the three led to finding three more, by
the same method (whitespace-insensitive diff against the original source of the version used,
then against the target version):

| Fork | Discovered by | Real difference | Verdict |
|---|---|---|---|
| `org.zalando.jackson.datatype.money.*` (3 classes, split package) | the Jackson 3 upgrade | the support for `@JsonUnwrapped`, absent from `org.zalando:jackson-datatype-money:1.3.0` | **removable** — that support exists **verbatim** upstream in `tools.jackson.datatype.javax.money.MonetaryAmountSerializer` 3.1.5. `FieldNames` was an exact copy, `BigDecimalAmountWriter` differed only by a removed `@API` annotation |
| `org.springframework.cloud.openfeign.support.CustomSpringEncoder` | the Spring Cloud upgrade | **none**: token for token identical to upstream 3.1.0, once a `@SuppressWarnings` and a qualified name are neutralized. The `// TODO <------ WHAT THE HELL` fixed nothing | **removable** — the class had been copied to debug multipart and was never modified. In any case it would not have compiled against upstream 5.0.3 (`FeignUtils.getHeaders` removed, constructor changed) |
| `com.github.fge.jsonpatch.ReplaceOperation` | the Jackson 3 upgrade | being investigated at the time of writing | see the report of the JSON Patch workstream |

Total: **four "removable" verdicts out of five investigated**. The only fork that survives — the
`Instant` codec — was never an upstream bug fix, and it no longer shadows anything.

The lesson is worth writing down: an undocumented fork ends up being invoked as an architecture
constraint ("Boot 3 is blocked by the R2DBC forks") when nobody remembers anymore what
it was fixing. The cost of investigating was a few hours; the cost of the belief was
staying on a version at end of support.
