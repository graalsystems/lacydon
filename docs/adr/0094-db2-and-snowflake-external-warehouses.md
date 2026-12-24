# ADR 0094 — DB2 and Snowflake as full-fledged external warehouses: Snowflake shipped, DB2 driver provided by the operator

**Date**: 2026-10-27 · **Status**: proposed (Vincent's decision of 2026-10-27: "DB2 and Snowflake,
it is worthwhile to be able to interact with them, do it") · **Scope**: `backend/app` (`ExternalJdbc`,
`ExternalDrivers`, `JdbcDataWarehouseSqlAdapter`), contract (`SnowflakeOptions`, `DB2Options`, `ssl_mode`),
console ("New warehouse")

> Number: `0094`, not the first free one on `main` (`0090`) — on 2026-10-27, three parallel branches
> were already writing an `0090` (invoice numbering, secrets vault, data resource permissions);
> `0091` to `0093` are left to them for renumbering at merge.

## Context

External PostgreSQL, MySQL, MariaDB, Oracle and SQL Server warehouses have been reached for real since
lot L07 ([ADR 0070](0070-sql-drivers-for-external-connections.md)). DB2 and Snowflake existed in the contract
but answered 501 `datawarehouse.driver.<type>`: `snowflake-jdbc` had been removed on 2026-10-03
(debt 11, 85 MB), IBM's driver had never been added.

Official drivers, checked on Maven Central on 2026-10-27:

| Driver | Version | License (pom) | Size | Mandatory dependencies |
|---|---|---|---|---|
| `net.snowflake:snowflake-jdbc` | **4.4.0** (2026-09-30) | Apache-2.0 | 98.6 MB (shaded libraries) | none (`jna` optional) |
| `com.ibm.db2:jcc` | **12.1.5.0** (2026-06-05; `12.1.5.0_special_89304` set aside) | "International Program License Agreement (IPLA)", term `L-HJHH-A2W6TH` | 6.6 MB | none |

**IBM's license cannot be verified as redistributable.** The IPLA is IBM's generic commercial
license: redistribution is granted there only to the components listed in a REDIST file that accompanies
the program (IPLA text reproduced by a third party; IBM's terms page requires a session). The Maven
Central jar carries neither a REDIST nor a license file (apart from classes: `MANIFEST.MF`, the
`java.sql.Driver` declaration, a `messages.properties` and an SQLJ profile; `unzip -l`, 2026-10-27). Nothing therefore allows us to assert that a public graal image can ship it.

## Decision

1. **Snowflake**: `snowflake-jdbc` 4.4.0 returns to the image, with `runtime` scope (no graal-api class
   imports it, `DependencyHygieneTest`). Class `net.snowflake.client.api.driver.SnowflakeDriver`
   (4.x).
   - **Host**: `<account>.snowflakecomputing.com` derived from the account, or an explicit host under
     `snowflakecomputing.com`/`.cn` (PrivateLink included), then the common anti-SSRF rule
     (`DestinationPolicy`). The driver follows the URLs the service returns to it (result chunks on S3,
     Azure, GCS): graal-api therefore only talks to Snowflake's domain, never to any arbitrary "Snowflake".
   - **Encryption**: always verified HTTPS; `ssl_mode` `disable`/`require` refused (400), `verify`
     or absent accepted; OCSP checked (`disableOCSPChecks=false`).
   - **Authentication**: password, or **key pair** (`authentication: key_pair`) — the warehouse secret
     carries the unencrypted PKCS#8 key in PEM, sealed in the tenant's vault (ADR 0015),
     read as a `PrivateKey` and passed to the driver as a `privateKey` object. Never `private_key_file`, never an
     `authenticator` (SSO, OAuth, Okta: URLs chosen by the user), never a proxy.
   - `enablePutGet=false` (PUT/GET would read and write graal-api's disk),
     `JDBC_QUERY_RESULT_FORMAT=JSON` (Arrow requires `--add-opens java.base/java.nio` on Java 17+).
   - Contract additions, `NON_EMPTY`: `account`, `warehouse` (compute), `role`, `authentication`.
2. **DB2**: IBM's driver **does not go into the image** (`test` scope, for the Testcontainers proof;
   guard `DependencyHygieneTest#ibmDriverIsNeverShipped`). An operator who holds the IBM rights drops
   `jcc-*.jar` into `GRAAL_DATAWAREHOUSE_DRIVERS_DIR` (`/opt/graal/drivers` by default: derived image or
   volume) and restarts graal-api. `ExternalDrivers` loads the jars of this directory into a loader whose
   parent is the Java platform (the driver only sees the JDK) and registers it with `DriverManager` through a
   wrapper. Without the jar: 501 `datawarehouse.driver.db2`, the existing mechanism.
   - URL `jdbc:db2://host:port/database` without parameters (JCC's `:prop=val;` syntax is closed off by
     name validation), `currentSchema` **folded to uppercase** (JCC sets it as is, case-sensitive:
     a schema "accounting" looked for `"accounting".ITEMS`, measured on DB2 12.1 on 2026-10-27),
     `loginTimeout`.
   - TLS: `require` = encrypted, chain verified by the JVM, host name not verified (JCC has no
     "without verification" mode); `verify` = in addition `sslClientHostnameValidation=BASIC`.
   - **Client reroute turned off** (`maxRetriesForClientReroute=0`, affinities, failover, Sysplex): a
     DB2 server announces SECONDARY servers at connection, which graal-api has not checked.
   - JCC properties that load a class, write a file or designate another server are removed
     (`traceFile`, `pluginClassName`, `sslTrustStoreLocation`, `clientRerouteAlternateServerName`…).
3. **SHOW TABLES** folds the schema to uppercase when the engine stores unquoted identifiers that way
   (DB2, Snowflake, Oracle), as `SHOW COLUMNS` already did.
4. A project's **data connections** (ADR 0071) do not take DB2 or Snowflake in this lot.

## Consequences

- graal-api jar: **+~99 MB** (Snowflake) — a third more; that is the price of an official shaded driver.
  The "thin" driver (`snowflake-jdbc-thin`, unshaded dependencies) would reduce the size at the price of likely
  conflicts (AWS SDK, Azure, Jackson 2, Netty): not retained without measurement.
- graal-api egress: a Snowflake warehouse goes out to `*.snowflakecomputing.com:443`, the authorities' OCSP
  responders, and the account's object storage (S3/Azure/GCS) for large results. graal-api's egress
  NetworkPolicy must open it if it is closed.
- DB2 proof: `ExternalEnginesContainersTest#db2` against `icr.io/db2_community/db2:12.1.5.0` (privileged,
  ~3 GB, several minutes to start); `ExternalDriversTest` replays dropping the REAL JCC jar into a
  directory, isolated loader. Snowflake proof: construction unit tests (`ExternalJdbcDb2SnowflakeTest`)
  only — **no real connection** without a Snowflake account.
- Console: DB2 and Snowflake in "New warehouse"; Snowflake with no host, port or encryption to choose.

## What would change our mind

- A text from IBM (the driver's License Information, or a written agreement) listing `db2jcc4.jar`/`jcc` among the
  Redistributables: the driver would move to `runtime` scope, with no other code change.
- A measurement of the `snowflake-jdbc-thin` jar without conflict in the reactor: −90 MB.
- A customer requirement for Snowflake OAuth or SSO: a closed `authenticator` (list of values, checked URL).
