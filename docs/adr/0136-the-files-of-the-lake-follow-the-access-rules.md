# ADR 0136 — The files of the lake follow the access rules too

**Date**: 2026-12-24 · **Status**: proposed · **Scope**: `backend/app` (`system/iceberg`: `LakeFiles`, `LakeRelayRules`,
the relay of Polaris, the JDBC catalog facade, the run token endpoint, the column statistics; `meta`: where the tables keep
their files).

## Context

A Spark or Python run, a notebook job or a low-code pipeline does not read the lake through the SQL engine: it asks the
Iceberg catalog for a table and reads the Parquet files itself. Column masks and row filters (ADR 0133) are expressions of
the engine; they do not exist there.

The catalog has two modes (`trino.catalog.type`, `GRAAL_ICEBERG_CATALOG`). **The chart deploys `jdbc` by default**: graal-api
serves the Iceberg REST protocol itself and signs each S3 request of a run, with credentials bounded to the prefix of the
tenant. In `rest` mode Polaris is the catalog, runs reach it through graal-api's relay, and Polaris hands them storage
credentials for one table.

## Decision

**A table of which anything is hidden from an identity does not have its files handed over to it.** The question is the one
of the engine: the reader is the identity of the run (or of the application, or the person calling), and **the table is
judged whole**: it is read again where the engine keeps it, so that a column added since the last synchronization is asked
about too (the files hold it). A table the engine has dropped is judged on what the catalog remembers of it. An answer that
is not empty is a refusal (403, in the Iceberg error shape, saying to query through SQL or to have the identity cleared).
An error is a 503. Each access listener is told of every table opened (`Via.FILES`, the run, all columns) before anything
is served. An engine token is not asked: the engine asks by itself. **Without an add-on module nothing is asked, and
nothing changes.**

**A rule follows a table, and a table owns its files**, also those it left when it was dropped, as long as the platform's
catalog remembers where they were. Whoever opens a directory opens what others have there: a table is loaded, created,
committed to or dropped only if every other table that keeps, or kept, files in the same place is open to the caller too.
Which ones do is one question to the platform's catalog (`LakeCatalogAdapter.sharing`), which holds the location and the
write paths of each table, dropped or not.

### Creating a table

A module that hides what it does not know would refuse the name of a table that is about to exist, and no run could
create one. A creation, a staged creation, the commit that carries `assert-create` and the destination of a rename
therefore first read the table where the catalog keeps it (`LakeCatalogAdapter.refresh`): **a name nobody has ever known
holds nothing to hide** — nothing is asked of it and nothing recorded, only about the tables that left files where it would
be. A name the catalog knows, or remembers after a drop, is asked like any other: the files left behind could come back under
the new table. A commit or a load without `assert-create` on an unknown name is asked. A **load** of such a name is answered
"no such table" (404): a client about to create a table asks that first, and it hands over nothing.

A name shaped like the directories the SQL engine makes (`<table>-<32 hexadecimal digits>`) is refused to a run: the catalog
remembers one place per name, and such a table could take over the files of a former one that it no longer remembers.

### How long an answer holds

- Signing a file read in `jdbc` mode: an **open** answer is kept for **30 seconds** per reader, run and table, for files
  only, and one question serves all those who ask it at once. A refusal or an error is never kept; loads and listings are
  always asked. A rule added now closes the files of that table within 30 seconds.
- What the catalog says of a directory is kept as long, except when it says that a file is of no table: it is then asked
  again, the table may just have been created.
- In `rest` mode, the storage credentials Polaris has already handed over are not revoked by a new rule: they hold until
  they expire, which Polaris and its STS decide (not set by the platform).

### `rest` mode

- The relay asks before relaying every request of a run that reaches a table: loading it, its credentials, a server-side
  plan or its tasks, and also a commit, a rename and a drop — a table renamed or dropped and created again would be a
  new one to the rules, over the same files.
- While the reads are governed the relay only lets through the shapes of request it knows (`LakeRelayRules`). `register`
  is refused, and so is any body that declares a location other than the table's own directory (a view or a namespace
  declares none).
- The token handed to a run is of another audience (`graal-polaris-relay`), which Polaris refuses: a run that reaches
  Polaris on the network gets 401. The relay accepts it and calls Polaris with a token of the same principal that the
  run never sees; the token exchange keeps working. **A token issued before the module was installed still opens Polaris
  for at most its lifetime (10 minutes).**
- With `polaris.runRelay=false` there is no way to ask: no run gets a catalog token (501 `feature_disabled`).
- The facade of the previous mode, which stays up for reads after the switch, then refuses every load and every read
  signature: what it remembers of the tables is not what the rules describe.
- Measured on Polaris 1.8.0 with a real STS (`PolarisCredentialsScopeLiveTest`): the credentials of one table read,
  write and list nothing of another; creating, registering or moving a table over, under or around the directory of
  another is refused, `write.data.path` and `write.metadata.path` included; renaming is allowed and keeps the files where
  they are, which is why the relay asks about the source of a rename.
- **A commit that names the files of another table opens nothing of it.** The SQL engine too reads each table with
  credentials of that table alone. Measured on 2026-12-25 with Trino 483, Polaris 1.8.0 and MinIO: the commit is accepted,
  then the storage answers 403 to the program and to the engine.

### `jdbc` mode

- No SQL engine reads a governed lake in this mode: the platform's engine asks nobody, so nothing of the lake goes through
  it, and a dedicated engine is given the lake in `rest` mode only. The programs are the only readers.
- Loading a table is asked and recorded, as is creating one; a commit and a drop are asked.
- **A file is signed for reading (`GET`, `HEAD`) only if every table it belongs to is open to the caller**, and its path alone
  says which: every table whose directory holds it, not the closest one. A commit that names the files of another table
  opens nothing of it.
- The table whose name the path carries is read again in the engine's catalog first, so that a table created a moment ago is
  read at once.
- **A file of no table** is that of a table being created: its writer asks whether it exists, and may read it back, before the
  table does. It is signed for who may write the lake, who could create that table there; for nobody at the root of the
  tenant's prefix, nor in a directory of the SQL engine's making.
- **A listing shows names, and partition values are in the names.** It is signed only inside the directory of a table, and if
  every table of which it would show names is open. The whole prefix of the tenant is not listed.
- `DROP TABLE … PURGE` by a client keeps working on a table that is open to it: the files stay those of that table.
- A body may not declare a location other than the table's own directory.
- Writing (`PUT`, multipart, `DELETE`) is unchanged.

### The values graal-api computes itself

The statistics of a table carry the minimum and maximum of each column, computed by graal-api with its own credentials.
For the caller: a masked column shows none, a table with a row filter shows none at all, and when the rules cannot be known
none either. The counters (rows, nulls, distinct values) stay: they count hidden rows too, and are not values. Snapshot
summaries and the partition specification carry no value.

They are read in the manifests of the table, which a commit names: while the reads are governed, a manifest list or a
manifest outside the table's own directories is refused, since its bounds could be those of a hidden table.

## What this does not cover

- **Copies.** Job result files, RAG collections, low-code previews and logs made by someone who was allowed to read hold
  what that reader saw at that time, and follow the rights of the place where they are.
- **Feeding a restricted table.** Every engine loads a table before it appends to it: the identity of a run that writes
  into a restricted table has to be cleared to read it whole.
- **What the platform's catalog does not know.** It remembers one place per name, the last, and forgets a table whose row is
  deleted. A table written by something else than graal-api, at a place of its own, is known once it is loaded or
  synchronized; a file its table no longer declares, because its write path has changed since, is of no table. Such files
  are refused to who may only read the lake; who may write it reads them, if they know their names, unless they are in a
  directory of the SQL engine's making.
- A module that only listens makes the reads governed too: the same requests are refused as are refused for their shape.

## Consequences

- While a module governs the reads, a run cannot choose where a table it creates or moves keeps its files, register a
  table, or use a nested namespace.
- An opening is recorded once per minute, reader, run and table (per replica), however many files it reads.
