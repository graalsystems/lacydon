# ADR 0140 — An add-on module declares a kind of database

**Date**: 2026-12-25 · **Status**: proposed · **Scope**: `backend/app` (`core.extension.DatabaseKind`,
`DatabaseKinds`, `ExternalJdbc`, data connections, external warehouses, run bindings), contract (`type: module`,
`GET /connections/kinds`), console

## Context

The databases a connection or an external warehouse can reach are a closed list: each engine has its options class,
its address in `ExternalJdbc` and its entry in the contract. An add-on module
([ADR 0130](0130-add-on-modules-next-to-the-platform.md)) cannot add one: it would have to open JDBC
connections of its own, outside the destination rule, the removal of dangerous driver properties and the permission
checks that the platform applies.

## Decision

1. **A kind only describes.** A module contributes a `DatabaseKind` bean: identifier, label, driver class, where to
   find the driver, whether it was verified on a real system, whether it takes a database name, what it may be used
   for (test, browse, warehouse, jobs), and, for each encryption mode it knows, a default port and **one address
   template**. It never sees a value typed by a user and never opens a connection.
2. **The address carries every setting.** There is no property map: the driver receives the address, the user and the
   password. The template is `jdbc:<name>://{host}` followed by `:{port}` or `/`; the rest has no dot, colon or `@`,
   so that no second address can be written there; `[...]` is a part dropped when its `{database}` or `{schema}` is
   absent.
3. **The platform checks the declaration at startup** and refuses to start on an invalid one: the settings that the
   platform removes from its own connections (class loading, local files, key stores, proxies) are refused in a
   template, as well as credentials, a second host or port, and any flag that lets a server read a file unless written
   `false`. After `,`, `;` or `&` comes `name=value`: some drivers read a bare word
   there as another host. The identifier cannot be a type of the platform. The drivers of Trino, of
   the two Presto projects it comes from and of Snowflake are refused: they read results at whatever address the server
   gives, and nothing turns that off. The platform knows no other; a module checks its own driver.
4. **The platform substitutes the values**, after the same checks as for its own engines: host name or IP literal,
   port, database and schema restricted to letters, digits, `_`, `.`, `-`. The destination rule
   (`DestinationPolicy`) applies before the driver is called. The driver the kind names opens the connection, never
   another one that takes the same address: what keeps a driver on the checked host is set for that driver.
5. **Stored form**: connection `type: module` with `kind`; warehouse options `type: module` with `kind`. The port of
   the chosen mode is written on the record: the destination does not depend on the module being there. Without
   `ssl_mode`, the strongest mode of the kind is used.
6. **Drivers** come from the classpath or from `graal.datawarehouse.drivers-dir`, as for DB2
   ([ADR 0094](0094-db2-and-snowflake-external-warehouses.md)). Connecting is given up after 30 seconds, because the
   platform does not know which property bounds it for an unknown driver. A driver that never returns keeps its
   thread and socket, so at most 16 attempts to one address are inside the driver at once on a server instance.
7. **A module removed leaves readable records.** A connection or a warehouse whose kind is no longer declared is
   listed, read and deleted; testing says why it cannot, a run that binds it is refused before its secret is read, a
   warehouse query answers 501 `datawarehouse.kind.<id>`. Editing it is refused.
8. `GET /connections/kinds` lists the kinds and says whether each driver is present. Like the list of runtimes, it is
   open to any member of the tenant: it holds nothing of the tenant.

## What it does not do

- **No low-code.** The low-code SQL steps accept the address forms of the platform's own databases only, and the
  editor does not offer connections of a declared kind there.
- **The driver is not sent to runs.** A run receives the JDBC address, the user and the password
  (`<PREFIX>_JDBC_URL`, …, no `_URL` nor `_CREDENTIALS`); the job brings the driver itself (its image, or a library
  and the matching Spark or Java classpath setting). This was not tried on a cluster.
- **Read-only is what the driver makes of it.** The platform opens the connection read-only and rolls back, and only
  accepts statements it classifies as reads; some drivers treat read-only as a hint. Give the account read rights
  only.
- One address has one authentication method: a second method is a second kind.
