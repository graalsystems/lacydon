# ADR 0070 — SQL drivers for external connections: MariaDB Connector/J for MySQL and MariaDB, ojdbc11 for Oracle, mssql-jdbc for SQL Server

**Date**: 2026-10-10 · **Status**: proposed (lot L07, "complete graal" brief) ·
**Scope**: `backend/app` (`ExternalJdbc`, external warehouses, data connections),
`runtime-images/{python,spark-py}`, `lowcode/` engine

## Context

`ExternalJdbc` (security review of 2026-10-02) only supported PostgreSQL and SQL Server (Synapse):
MySQL, MariaDB and Oracle answered 501 `datawarehouse.driver.<type>`, "their licenses need a
decision". Low-code could only run PostgreSQL (debt 54 of `backend/CLAUDE.md`). The website
advertises PostgreSQL, Oracle, SQL Server and MySQL (F1.1).

## Decision

| DBMS | Java (graal-api, spark-py) | Python (`python` image, generated pandas code) |
|---|---|---|
| PostgreSQL | pgjdbc (BSD-2) — already there | psycopg2-binary (LGPL, already there) |
| MySQL | **MariaDB Connector/J** 3.5.10 (LGPL-2.1), URL `jdbc:mariadb://` | PyMySQL 1.2.3 (MIT) |
| MariaDB | MariaDB Connector/J | PyMySQL |
| SQL Server | mssql-jdbc 13.4 (MIT) — already there; new warehouse type `sqlserver` | python-tds + sqlalchemy-pytds (MIT) |
| Oracle | **ojdbc11** 23.26.3 (Oracle Free Use Terms and Conditions) | oracledb 3.4 (UPL-1.0 or Apache-2.0), thin mode |

1. **No Oracle Connector/J (GPL-2.0 + FOSS exception)**: the MariaDB driver speaks the same
   protocol and handles MySQL 8's `caching_sha2_password`. The LGPL libraries are shipped
   **unmodified**, loaded dynamically: the LGPL imposes nothing further on the product.
2. **ojdbc11 and oracledb**: de facto permissive licenses (free redistribution, no copyleft),
   none is AGPL, SSPL or BSL (rule of the brief). Oracle TLS (TCPS, wallet) is out of
   scope: `ssl_mode` `require|verify` is **refused** for Oracle rather than ignored (changed by ADR 0141).
3. **`ssl_mode`** (`disable|require|verify`, additive `NON_EMPTY`) is translated per driver; SQL Server is
   encrypted and verified by default; `allowPublicKeyRetrieval` (MySQL without TLS) is only set if
   the user chose `disable`.
4. **Operator exception**: the anti-SSRF rule (private addresses refused) moves to
   `graal.systems.core.net.DestinationPolicy`; `graal.connections.allowed-cidrs` (empty by default)
   opens private ranges for an on-premises installation — never loopback, link-local or
   "any address".

## Consequences

- graal-api jar: +8.6 MB (MariaDB 0.8 MB, ojdbc11 7.8 MB); spark-py: same three jars (sha1 =
  Maven Central, sha256 pinned in the Dockerfile).
- Evidence: `ExternalEnginesContainersTest` (one real database per DBMS, Testcontainers),
  the engine's `tests/e2e_connectors` (pandas and PySpark against the same images).
- DB2 and Snowflake remain at 501 (drivers absent). — Lifted on 2026-10-27 by [ADR 0094](0094-db2-and-snowflake-external-warehouses.md): Snowflake shipped, DB2 provided by the operator.

## What would change our mind

A customer requirement for a driver certified by the vendor (Oracle Connector/J with a commercial license)
or for Oracle TCPS: one more driver or option, behind the same closed shape.
