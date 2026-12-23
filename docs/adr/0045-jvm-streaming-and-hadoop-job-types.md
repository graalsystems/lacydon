# ADR 0045 — JVM, streaming and Hadoop types: one pod of the existing image, a Sqoop facade on Spark

**Date**: 2026-10-10 · **Status**: proposed · **Scope**: `JvmOptions` and its seven types, `HiveOptions`,
`SqoopOptions`, `JvmRuntimeMode`, the `jvm.run.sh`, `hadoop.jar.run.sh`, `pulsar.run.sh`,
`hive.run.sh`, `sqoop.run.sh` (+ `sqoop.facade.py`) templates, `DockerOptions` as a one-off job, the low-code modes
`java`, `flink` and `beam`

## Context

The type registry (`docs/porting/job-type-register.md` §0) requires that each type be creatable,
launchable and `complete` on k3d under PSA restricted, without CRD, without SA or RoleBinding (ADR 0018), each run
behind its NetworkPolicy (ADR 0019). Nine types had no schema in the contract (`hive`, `apachesqoop`,
`apachehadoop`, `apachemapreduce`, `beam`, `spring-batch`, `spring-cloud-data-flow`, `akka-data-pipeline`,
`pulsar`); `docker` answered 501 (no "docker" image to resolve); the low-code modes `java`,
`flink` and `beam` answered 501 `lowcode-mode/<mode>` (debt 54). All the necessary images
exist in `runtime-images/` and are published at SHA 9ff29ca0 (`jvm`, `beam-java`, `beam-python`,
`hadoop`, `pulsar`, `flink`), except two: `jvm-builder` (never published — 8 CRITICAL in its offline
Maven repository, Trivy of 2026-10-10) and Sqoop, absent from `hadoop` because Sqoop 1.4.7 does not run on
Hadoop 3.4 (commons-cli 1.2 against 1.9, measured on 2026-09-28, at the top of `runtime-images/hadoop/Dockerfile`).

## Decision

1. **One pod, the type's image, a fixed script.** Each type is a single-pod Job in an existing image,
   sized by `instance_type` (`JvmRuntimeMode`: `-Xmx` at 70%, never the node's cores), read-only
   rootfs, FIXED `run.sh` script where every user value is an inert word (`shq`, SEC-5),
   job secrets exposed as environment variables (`unseal.properties`, like dbt):
   - `spring-batch`, `spring-cloud-data-flow` (`task_name` → `spring.cloud.task.name`, without an SCDF server),
     `akka-data-pipeline` (Apache Pekko: Akka moved to BSL): `jvm` image, `java -jar` without a class, or
     `-cp … <class>`;
   - `beam`: `beam-java` image, DirectRunner in the pod, or FlinkRunner on the run's Flink cluster
     (ADR 0044, update of 2026-10-10); the Spark runner is not in the image: 400;
   - `apachehadoop`, `apachemapreduce`: `hadoop` image, `hadoop jar` in LOCAL MapReduce, `properties` as
     generic `-D` options (ToolRunner);
   - `pulsar`: `pulsar` image; graal starts a **standalone Pulsar in the pod** (data under `/tmp`),
     creates the `topics`, launches the jar with `PULSAR_SERVICE_URL`, stops the broker. Nothing survives the run;
   - `hive`: `spark` image, local `spark-sql` on the Iceberg catalog `graal` — the tenant's through
     the REST facade (ADR 0029, run token) when the run receives one, otherwise an ephemeral catalog named
     in the log. No Thrift metastore (ADR 0020).
2. **`apachesqoop` = a Sqoop facade on Spark JDBC** ("facade" option of the YARN bridge document, Q8),
   not Sqoop 1.4.7: `import`, `export`, `eval`, `list-tables`, `list-databases`, and the common options
   (`--connect`, `--table`/`--query $CONDITIONS`, `--columns`, `--where`, `--split-by`/`-m`, `--target-dir`,
   `--warehouse-dir`, `--delete-target-dir`, `--append`, `--as-textfile`/`--as-parquetfile`, separators,
   generic `-D` to `spark.hadoop.*`, `--hive-import --hive-table` to an Iceberg table). An option
   outside this list is refused at creation (400, `SqoopCommand`), as is a password on the command line
   (`--password`, `-P`, `--password-file`): `password_env` names the job secret. `spark` image.
3. **One-off `docker`**: the project's image (`image`, from an allowed registry, `ImageRegistryAllowlist`),
   its entrypoint or `command`, parameters as arguments; **enforced UID** (`runAsUser`/`runAsGroup` 10001);
   `credentials` refused (400) — rule 9: no registry Secret per run, the pull secret is the
   platform's.
4. **Low-code `java`, `flink`, `beam`**: the generated code is compiled in the pod, without Maven or network,
   by the `javac` of the `spark` image (JDK 17, the only image in `runtime-images/` that carries one):
   against `/opt/spark/jars` for `java` (then `spark-submit --class SparkPipeline`), against the jars of
   the `flink` image copied by an init container for `flink` (then local Flink). `beam`: `src/code.py`
   (Beam Python) in the `beam-python` image, DirectRunner. `jvm-builder` is not wired.

## Consequences

- No new image, no infra or Role change; additive contract (nine schemas, Flink
  `conf`). The wired images are those of SHA 9ff29ca0, published before mandatory signing
  (ADR 0030): they will be republished signed at the next change to their folder.
- The Sqoop facade is not Sqoop: no `codegen`, `merge`, `job`, nor the HBase, HCatalog,
  Accumulo or incremental options (`--incremental`, `--check-column`). They answer 400, naming it.
- A low-code Flink DAG that uses a connector absent from the `flink` image (Parquet, JDBC) fails at
  compilation, naming it; wiring `jvm-builder` (CRITICALs fixed) would lift the limit.
- A standalone Pulsar per run costs ~15 s of startup and shares the pod memory with the program.

## What would change our mind

- A request for distributed Hadoop execution: the YARN bridge (wave 5), not this model.
- A customer who requires original Sqoop (options outside the facade): a Sqoop fixed for Hadoop 3, as a
  separate image, published and scanned.

## Update of 2026-10-19 — "turnkey" Hadoop and Sqoop

- **S3A without configuration** (`apachehadoop`, `apachemapreduce`, `apachesqoop`): an `s3a://<bucket>` named in
  the job or run parameters, a property (`-D`) or the Sqoop command line designates the run's bucket
  (`HadoopS3Access`). Same rules as low-code: label `graal.systems/project` of the project on the bucket,
  `/bucket/read` AND `/bucket/edit` for the job's IDENTITY, a single bucket, otherwise 400 `LOWCODE_S3_BUCKET`. The
  keys go into the run Secret (ADR 0025, `secretKeyRef`); the run's `core-site.xml` (or `spark.hadoop.fs.s3a.*`
  for Sqoop) carries no credential (provider `EnvironmentVariableCredentialsProvider`). `hive` is not
  concerned: remote S3 signing through the Iceberg facade (ADR 0029). `fs.defaultFS` stays `file:///`.
- **Results**: an `apachehadoop`/`apachemapreduce` run publishes `GRAAL_RUN_RESULTS` (exit code, duration,
  each MapReduce job and its main counters).
- **Sqoop by connection**: `SqoopOptions.connection_id` (additive contract) designates a data connection of the
  project (ADR 0071, postgresql, mysql, mariadb, sqlserver, oracle database — the four drivers are in `spark-py`,
  MySQL through the MariaDB driver). graal builds `--connect` (safe settings of `ExternalJdbc`: timeouts, TLS according to
  `ssl_mode`, no LOCAL INFILE) and `--username`, hands over the password under the rules of low-code secrets (secret
  bound to the project and to the destination, `/secret/read` of the identity) through the run Secret (`GRAAL_SQOOP_PASSWORD`,
  read by `--password-env`), and opens the run's egress to the connection's destination only. With
  `connection_id`, `--connect`, `--username` and `password_env` are refused (400); without it, `--connect` is required.
  The original syntax (`--connect` + `password_env`) remains; if its `--connect` targets a destination declared
  by a connection of the project, egress opens to it (ADR 0071 §4). `--password-file` remains REFUSED: a
  password in a pod file is a clear-text password in a library.
- **Chain**: `--hive-import --hive-table` writes into the tenant's Iceberg catalog (run token from
  `pull-secrets-and-files`, identity with rights on the catalog), which `hive` reads back without configuration and which
  Trino queries. Replayable demo: `dev/smoke/hadoop-demo.sh --scenario chain`.
