# ADR 0105: graal is a way out of Hadoop: read-only cohabitation, copy and conversion to Iceberg, jobs taken over by the YARN bridge then ported

**Date**: 2026-10-29 · **Status**: proposed (request from Vincent, 2026-10-29: "I want Graal to be a way
out for customers on Hadoop") · **Scope**: data connections (Kerberos, Hive metastore), HDFS → S3 copy,
Hive → Iceberg conversion, YARN bridge ([ADR 0054](0054-yarn-bridge-one-application-one-run.md)), workflows
([ADR 0046](0046-orchestration-lives-in-the-database-workflows-retries-backfill-triggers.md)), assessment and translation tools · **Refines**: [ADR 0020](0020-iceberg-jdbc-catalog.md)
§6 (Hive → Iceberg conversion "documented procedure, not a v1 function"), [ADR 0021](0021-design-decisions-of-09-27.md)
D-O14 (token only in v1) · **File**: `docs/design/hadoop-exit.md` (lots H0 to H12),
`docs/strategy/hadoop-exit.md` (customer method)

## Context

Targets chosen by Vincent on 2026-10-29: **Cloudera CDP/CDH** first, then **ODP and Apache Hadoop**. Exit mode:
**progressive switchover**. graal reads the existing estate during cohabitation, then the data is copied and converted
table by table, and the cluster is shut down last.

What graal already does (inventory of 2026-10-29, `main` @ `0acb56a`, read-only, nothing replayed):

| Building block | In graal | State |
|---|---|---|
| YARN submission | ADR 0054 bridge: unmodified Hadoop/Spark client, `yarn jar`, `spark-submit --master yarn --deploy-mode cluster`, one container = one pod, persisted state (`s_system.yarn_application_state`) | proven on dev on 23/10 (register F1.5); ≤ 8 containers per application; not exposed outside the cluster |
| MapReduce, Hive, Sqoop | Types `apachehadoop`/`apachemapreduce` (local mode), `hive` (spark-sql on Iceberg), `apachesqoop` (Spark JDBC facade): [ADR 0045](0045-jvm-streaming-and-hadoop-job-types.md) | proven (k3d, dev on 24/10); one pod each |
| HDFS | `hdfs` connection (WebHDFS and RPC), low-code read: [ADR 0071](0071-data-connections-of-a-project.md) | proven on k3d on 11/10, single-node HDFS, **without Kerberos** |
| Orchestration | Database workflows, cron with catch-up, backfill, S3 sensor, `PUT /projects/{id}/apply/workflows/{name}` | proven on k3d; **no Oozie import** |
| Hive metastore, HDFS → S3 copy, Kerberos, Ranger, Atlas | — | **absent** |

The website already describes the target ("kerberized HDFS and Hive", "taking over a Hadoop estate in stages":
`web/apps/site/src/content/useCases/fr/platform-migration.md`, `comparisons/fr/cloudera.md`, `platform/fr/connectors.md`).
This is allowed by ADR 0023, provided each function has its line
in the gap register. But **none of these functions may go into a tender**.

## Decision

1. **Iceberg on S3 is the only data target.** We maintain neither HDFS nor the Thrift metastore in graal
   (ADR 0020 unchanged). The customer's Hive metastore is only **read** during cohabitation.
2. **Cohabitation is read-only.** graal reads the customer's HDFS and metastore through project connections;
   it never writes into the cluster. Writes go to graal's buckets and Iceberg catalog.
3. **Kerberos is done on the connections side, not the bridge side.** graal authenticates with the customer's KDC to read HDFS
   and Hive: keytab = sealed project secret ([ADR 0015](0015-tenant-secrets-are-encrypted-in-the-database.md)),
   `kinit` in a platform init container only, ticket cache in a memory `emptyDir`. This **amends rule
   9** of `backend/CLAUDE.md` (run Secret, [ADR 0025](0025-one-secret-per-run-owned-by-its-job.md)) when
   this lot is delivered. The YARN bridge, for its part, keeps the graal tokens of ADR 0054: the client authenticates with graal,
   not with the KDC.
4. **By default, the bulk copy is pushed from the customer's cluster.** graal generates the plan and the
   `hadoop distcp` command: temporary S3 key limited to the prefix, S3A `core-site`, composite checksums. The customer
   runs it on their own YARN capacity, and graal verifies the result. The mode pulled by graal (distcp submitted to the bridge
   in distributed mode) is a second engine, for small estates.
5. **The Hive → Iceberg conversion goes through Iceberg's procedures** (`snapshot`, `add_files`, `migrate`,
   `register_table`). It is a graal job type, which runs on distributed Spark
   ([ADR 0047](0047-distributed-spark-standalone-per-run-without-an-operator.md)). We do not write a homegrown converter.
6. **Oozie is translated, not emulated.** A graal-api import (contract addition, with a dry run) turns
   workflows, coordinators and bundles into jobs, workflows and triggers, applied through the idempotent path of
   `ApplyManager` (F10.6). What cannot be translated appears in a report; never a silent approximation.
   **Estate assessment and translation live in graal** (API, console, MCP tools, and a run that reaches the
   cluster through the project's connections), not in a CLI: the `graalsystems/graalctl` repository contains no
   source (a README and the 2022 binaries, re-read on 2026-10-29).
7. **Existing jobs first go through the YARN bridge, without recompilation**, as soon as their inputs are on S3.
   They are then ported to the native types, at the customer's pace. The bridge is not a target state, it is a
   gateway.
8. **No "Cloudera compatible" or "ODP compatible" claim without a tested compatibility matrix** (lot H12),
   in line with rule 6 of `CLAUDE.md` and `yarn-bridge.md` §0.4.

## Consequences

- Thirteen lots (H0 to H12, in three waves V1 "Cohabitation", V2 "Migration", V3 "Decommissioning and scale") in
  `docs/design/hadoop-exit.md`. Each lot has its required proof and its line in the gap
  register.
- The customer method (six phases, from assessment to decommissioning) lives in
  `docs/strategy/hadoop-exit.md`. Today it only sells what is proven.
- **Debts opened by the inventory, handled in lot H0**:
  - the old `hadoop` job type writes `env` and the token file into the run log
    (`templates/hadoop.run.sh.ftl`, `KubernetesJobSchedulerAdapter.java:1829-1887`);
  - the `yarn-site.xml.ftl` and `mapred-site.xml.ftl` templates reference `GraalRecordFactoryPBImpl`, the client
    library of the legacy (`graal.systems:yarn-rpc`). This path is dead when the bridge is active (`BridgeManager.enrich`);
  - `examples/hadoop-examples` still depends on `yarn-rpc`.
- **`sdk` repository**: the ADR 0054 bridge needs neither `yarn-rpc` nor `sasl` (stock client, Hadoop's SASL).
  Removing them (commit `cfa51d8`, branch `claude/dreamy-planck-fauz82`, not merged) is technically right. But
  its rationale, "the bridge no longer exists", is wrong. Vincent's decision: merge with a corrected message, or abandon.

## Progress

| Lot | Status | What is delivered |
|---|---|---|
| H0 | done (code), 2026-10-29 | `hadoop` type in 501 `job-type/hadoop`, old bridge rendering removed, `examples` on the stock client |
| H1 | done (code), 2026-10-29 | Kerberos for `hdfs` connections: SPNEGO probe (JAAS per call), `kinit` in an init container, keytab never in the user's container (rule 9 amended); not proven on k3d |
| H2a | done (code), 2026-10-29 | `hive-metastore` connection and minimal Thrift client ([ADR 0106](0106-the-hive-metastore-is-read-by-a-minimal-thrift-client.md)); probe tested against a real Hive 4.0.1 |
| H2b | done (code), 2026-10-29 | explicit publication (`catalog_sync`, `/catalog/create`) of a metastore's tables into the reserved `hive` layer of the catalog |
| H2c | done (code), 2026-10-29 | read-only `hive` catalog in the dedicated Trino (`hive_catalog`, `/project/edit`), Kerberos, /32 egress; console form to do |
| H2d | done (code), 2026-10-29 | a Spark job reads the customer's metastore through its connection; old enricher and "GRAALSYSTEMS" token in a ConfigMap removed |
| H6 | done (code), 2026-10-29 | `hadoop-assess` job type (image `runtime-images/hadoop-assess`, Python without pip dependencies): ResourceManager, JobHistory, Oozie, Ranger, WebHDFS read; classification per method §4; partial report when a source is missing; image not published (501 `runtime-image/hadoop-assess` until CI), not proven on a real cluster; **proven on the test bench on 2026-11-05** (real services, production run.sh in the image under pod conditions: `dev/smoke/types-plateforme-banc.sh`, `docs/handoff/job-types-bientot.md` §7); **proven in a cluster through the API on 2026-11-05** (k3s, graal-run PSA restricted, the run's NetworkPolicy, real Iceberg facade: `dev/smoke/types-plateforme-k3s.sh`, handoff §8) |
| H11 | done (code), 2026-10-29; **proven on dev from outside the cluster on 2026-11-05** | NGINX TransportServer (RM, history; 8030 never exposed), temporary S3 keys through the operator's STS (fail closed), explicit refusal of `yarn logs`; on the host platform side (listeners `graal-yarn-rm-tcp` 8032 and `graal-yarn-history-tcp` 10020, VPN exposures `graal-yarn-bridge` and `graal-rgw-s3`) and #616 (`yarnBridge.exposure` of dev, `yarn.dev.graal.systems`); proof: stock Hadoop 3.4.3 client of a workstation joined over the VPN, `yarn jar` wordcount in s3a **SUCCEEDED** (code 0, output re-read), `mapred job -status` SUCCEEDED from the history server, client without a token refused with an explicit message; bridge metadata `s3_endpoint: http://<rgw>:7480`. Found along the way and fixed: the image of a bridge's job was frozen at its creation (#621, realignment proven on dev). **Prod exposed on 2026-11-06**: 3.4.3 client of a workstation → prod RM, explicit refusal without a token; no `yarn jar` proven in prod (no prod tenant bridge). **Security (2026-11-06)**: the dev bridge handed out the keys of `graal-app-dev` (RGW caps `users=*`, `buckets=*`); RGW exposure removed, guard "never the S3 administration key" (#642), demo bucket served by a dedicated RGW user (`graal-dev-energie-demo`, no caps, `max-buckets -1`, policy of that bucket only), exposure reopened. **STS armed on 2026-11-07 (dev and prod)**: AssumeRole of the RGW role `graal-bridge` by `graal-sts`, session policy bounded to the bridge's bucket only (#649, #651; ADR 0101, addendum of 2026-11-06); GetSessionToken, refused by the RGW, is no longer used; `yarn jar` wordcount SUCCEEDED on dev with the temporary keys (`AWS_SESSION_TOKEN`). `graal-app-dev` key rotated (vault, Secret, graal-api; old one deleted). Only `energie-demo` belonged to an RGW administration account (dev and prod re-read) |
| H3 | done (code), 2026-10-29 | `hdfs-copy` job type (local distcp of the `hadoop` image, H1 Kerberos, keys of the run's bucket, verification of files and bytes, per-directory report); no real copy proven; **proven on the test bench on 2026-11-05** (real services, production run.sh in the image under pod conditions: `dev/smoke/types-plateforme-banc.sh`, `docs/handoff/job-types-bientot.md` §7); **proven in a cluster through the API on 2026-11-05** (k3s, graal-run PSA restricted, the run's NetworkPolicy, real Iceberg facade: `dev/smoke/types-plateforme-k3s.sh`, handoff §8) |
| H4 | done (code), 2026-10-29 | `iceberg-migration` job type (copy, snapshot, add_files; migrate under `allow_migrate`), platform Spark script, per-table report; no real Spark run; **proven on the test bench on 2026-11-05** (real services, production run.sh in the image under pod conditions: `dev/smoke/types-plateforme-banc.sh`, `docs/handoff/job-types-bientot.md` §7); **proven in a cluster through the API on 2026-11-05** (k3s, graal-run PSA restricted, the run's NetworkPolicy, real Iceberg facade: `dev/smoke/types-plateforme-k3s.sh`, handoff §8) |
| H12 | done (code and local test bench), 2026-10-29 | test bench `runtime-images/yarn-bridge/compat/compat.sh`: Hadoop clients 3.1.1, 3.3.6, 3.4.3 → 7/7 checks of the emulated RM each (JDK 21); "HiveQL compatibility" page FR/EN; bench extended on 2026-11-04 (SeaweedFS, faithful fake graal-api): end-to-end `yarn jar` and history OK with 3.1.1 and 3.4.3, KO with 3.3.6 (S3A defect of the client), ViewFS proven with 3.4.3 (`hdfs_mounts`), Spark 3.5.3 submission in cluster mode OK; Java 8/11 clients (3.1.1, 3.4.3) OK and Spark 2.4.8 on JDK 8 (submission) OK; Spark in client mode excluded (decision of 2026-11-01); distribution builds (CDP, ODP) and k3d test bench to do |
| H10 | done (code), 2026-10-29 | external Kafka stream connected (`external-kafka`: brokers, TLS, SASL), `kafka-mirror` job type (dedicated MirrorMaker 2, `kafka` image, SASL passwords through the job's secrets, egress to the brokers only); managed multi-broker remains in 501 `stream.multi-node`; no real run; **proven on the test bench on 2026-11-05** (real services, production run.sh in the image under pod conditions: `dev/smoke/types-plateforme-banc.sh`, `docs/handoff/job-types-bientot.md` §7); **proven in a cluster through the API on 2026-11-05** (k3s, graal-run PSA restricted, the run's NetworkPolicy, real Iceberg facade: `dev/smoke/types-plateforme-k3s.sh`, handoff §8) |
| H9 | done (code), 2026-10-29 | Ranger import (assignment proposals, dry run only), Atlas import (glossary terms, classifications), `ParquetCryptoJobEnricher` removed; OpenLineage of Spark jobs (spark, hive, apachesqoop, compare, iceberg-migration) over the reprinted `file` transport, done (code) on 2026-11-01; `spark-py` image rebuilt locally on 2026-11-04 (smoke all PASS, real events re-read by the platform); console screens and MCP tools of the imports to do |
| H8 | done (code), 2026-10-29 | `compare` job type (counts, per-column statistics, divergent rows by key or as a multiset; `equal` verdict in the run results); no real Spark run; switchover dashboard to do; **proven on the test bench on 2026-11-05** (real services, production run.sh in the image under pod conditions: `dev/smoke/types-plateforme-banc.sh`, `docs/handoff/job-types-bientot.md` §7); **proven in a cluster through the API on 2026-11-05** (k3s, graal-run PSA restricted, the run's NetworkPolicy, real Iceberg facade: `dev/smoke/types-plateforme-k3s.sh`, handoff §8) |
| H7 | done (code), 2026-10-29 | incremental Sqoop (`--incremental`, `--check-column`, `--merge-key` as Iceberg `MERGE INTO`; last value re-read from the last successful run); per-tenant bridge ceilings (`yarn.*` quotas); YARN containers reserved against the run quota and billed (H7a, 2026-11-01); `hive`/`apachesqoop` in distributed Spark with `number_executors` ≥ 2 (H7b, 2026-11-04); k3d proofs to do |
| H5 | done (code), 2026-10-29 | `POST /projects/{id}/imports/oozie`: hardened XML (`XmlSafety`), pure translator, dry run by default, idempotent apply through `ApplyManager`; console and MCP; translated workflow not run on k3d |

## What would change our mind

- A pilot customer whose cluster can provide **no** YARN capacity for the copy (cluster saturated or already at
  end of contract): the engine pulled by graal would become the default engine, and lot H7 (bridge ceilings)
  would move to V1.
- An estate where HBase or Impala weigh more than Hive and Spark: a dedicated product lot would be needed, whereas today it
  is only a guidance sheet of the method.
- A customer who requires keeping their tables in Hive format (no Iceberg): ADR 0020 would have to be reopened and
  a writable `hive` catalog added.
