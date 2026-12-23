# ADR 0106: The Hive metastore is read by a minimal Thrift client in graal-api

**Date**: 2026-10-29 · **Status**: proposed · **Lot**: H2 of [ADR 0105](0105-graal-as-the-way-out-of-hadoop.md)
(`docs/design/hadoop-exit.md` §H2)

## Context

Lot H2 reads the customer's Hive metastore (Cloudera CDP/CDH, ODP): a `hive-metastore` connection, a probe that lists
databases and tables, then the harvesting of those tables into the graal catalog, a read-only `hive` catalog in Trino and the
reading of Hive tables by Spark. What the inventory of 2026-10-29 established:

- **No Thrift or Hive library** in graal-api. `hive-standalone-metastore` pulls `libthrift`, `datanucleus`,
  `hive-storage-api` and `hadoop-*` again; the image was trimmed from 286 to 194 MB (debt 11 of
  `backend/CLAUDE.md`), and every CVE of these jars would become ours.
- **The metastore speaks binary Thrift**, unframed, on 9083; with Kerberos, wrapped in SASL GSSAPI (RFC 4752,
  `TSaslTransport` frame: one status byte, four length bytes, the payload).
- **Kerberos**: lot H1 set the rule: one JAAS `Subject` per call, never `UserGroupInformation`, the JDK
  configuration set under a bounded lock and the service named with its realm ([ADR 0105](0105-graal-as-the-way-out-of-hadoop.md),
  security review of H1).
- **The technical catalog has only one source** (the platform's Iceberg, `CatalogSyncManager.LAYER = "iceberg"`,
  lease per `(tenant, layer)`), whereas a connection is carried by a **project**.

## Decision

1. **A minimal Thrift client, written in graal-api, without dependencies**: binary protocol, unframed transport, and in
   Kerberos mode the SASL GSSAPI negotiation of RFC 4752 through the JDK's GSS-API (Kerberos mechanism, full
   service principal `hive/<host>@REALM`, never resolved by the configuration). Read-only:
   `get_all_databases`, `get_all_tables`, and reading a table with `get_table_req` (Hive 4 removed `get_table`,
   measured on 2026-10-29: "Invalid method name"), falling back to `get_table` if the metastore does not know the former
   (Hive 2.x). Every other metastore method remains out of reach: the client cannot write.
2. **The `hive-metastore` connection** follows the `hdfs` model: host, port (9083), `kerberos_principal`, `kerberos_kdcs`,
   `kerberos_service_principal` (default `hive/_HOST@REALM`, `_HOST` replaced by the host), keytab as a project secret
   carrying the label `graal.systems/kerberos-keytab`. Host and KDC pass the destination policy before any
   connection. Bounded responses (message size, number of databases and tables): a metastore is not a trusted
   source.
3. **Breakdown of the lot**, each with its proof:
   - **H2a**: connection type, probe (list of databases, tables of a database), console, MCP;
   - **H2b**: harvesting into the reserved `hive` layer of the graal catalog: one graal database per (connection, Hive database),
     one lease per `(tenant, hive)`. The catalog is readable by the whole tenant, a connection belongs to a
     project: publication is therefore an EXPLICIT action (`catalog_sync` on the connection), which requires
     `/catalog/create` on the tenant in addition to the permission to write the connection;
   - **H2c**: read-only `hive` catalog in the dedicated Trino (ADR 0100): catalog file, rules, explicit egress
     to the metastore, KDC and HDFS;
   - **H2d**: a Spark job that references the connection reads `spark_catalog` on the customer's metastore; the old
     `HiveMetastoreKubernetesJobEnricher` (tenant metadata, proprietary signature) is removed.

## Consequences

- No Thrift or Hive jar in the image; the client code is short, read and tested here, and its surface is closed by
  construction (three read methods).
- The client does not follow the evolutions of the protocol: it targets the binary of Hive 2.x to 4.x (same encoding for these three
  calls). Framed transport (`hive.metastore.thrift.framed.transport.enabled`) and TLS are not served in H2a:
  explicit refusal at the probe.
- The periodic harvest of a kerberized metastore goes back through the `KerberosSpnego` lock: one login per round and per
  connection, bounded to 10 s of waiting. Beyond a few dozen connections per platform, this lock becomes the
  bottleneck: see below.
- **Addendum of 2026-11-07: RUNS on a 4.x metastore.** This minimal client serves the probe, inspection and
  harvest; Spark runs, for their part, go through Spark's Hive client (2.3.9), which calls `get_table`, absent from Hive 4.
  The connection therefore carries its major version (`hive_version`, additive): at `4`, Spark's session catalog loads
  an ISOLATED Hive 3.1.3 client embedded in `spark-py` (`spark.sql.hive.metastore.jars=path`), never on the main
  classpath. `migrate` of `iceberg-migration` remains refused on 4.x (Iceberg's `HiveCatalog` only has the main
  client). Measurements and set of jars: `docs/handoff/job-types-bientot.md` §7.

## What would change our mind

- A customer who asks for framed transport, TLS or a Hive 1.x metastore: we reconsider `libthrift` alone, with the IDL
  vendored in the repository.
- A harvest at scale (hundreds of metastores): the harvest moves into an ephemeral run, like the H6 assessment,
  and graal-api only keeps the probe.
- A vulnerability or a protocol gap found against a real distribution metastore (H12).
