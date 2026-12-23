<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- graal's Hive → Iceberg conversion (ADR 0105, lot H4). FIXED: the plan arrives as one JSON argument (an inert
     word), validated by graal-api (IcebergMigration) AND revalidated here before any SQL. -->
<#noparse>
"""Conversion of Hive tables (session catalog on the customer's metastore) into Iceberg tables of the `graal` catalog.

Argument: {"action": "copy|snapshot|add_files|migrate", "tables": ["base.table", ...]}. The target namespace is the one
of the tenant (GRAAL_ICEBERG_NS, set by the platform), the only one the façade opens to it.
Last lines: GRAAL_RUN_REPORT (one step per table) then GRAAL_RUN_RESULTS.
"""
import json
import os
import re
import sys
import time

IDENT = re.compile(r"[A-Za-z0-9_]{1,128}")
NAMESPACE = re.compile(r"[a-z][a-z0-9_]{0,62}")
ACTIONS = ("copy", "snapshot", "add_files", "migrate")


def fail(message):
    print("iceberg-migration : " + message, file=sys.stderr, flush=True)
    sys.exit(2)


def parse(argv):
    if len(argv) != 2:
        fail("one argument expected: the JSON plan")
    plan = json.loads(argv[1])
    action = plan.get("action")
    if action not in ACTIONS:
        fail("action unknown")
    # Without a configured `graal` catalog (no run token: façade disabled, identity without /catalog/read), only
    # `migrate` (which writes to the customer's metastore) makes sense. An explicit namespace is not enough: Spark ended
    # up on `_LEGACY_ERROR_TEMP_1055` (graal.<ns>) instead of saying what is missing (measured on k3s on 2026-11-05).
    if action != "migrate" and not os.environ.get("GRAAL_ICEBERG_NS"):
        fail("the tenant's graal Iceberg catalog is not configured for this run (façade disabled, or job identity "
             "without /catalog/read): nothing is converted")
    # The namespace is the tenant's, set by the platform; a `namespace` in the plan is ignored (field
    # `target_namespace` removed on 2026-11-05). `migrate` does not write to the graal catalog: it does not need it.
    namespace = os.environ.get("GRAAL_ICEBERG_NS") or ""
    if action != "migrate" and not NAMESPACE.fullmatch(namespace):
        fail("the tenant's Iceberg catalog is unavailable (façade disabled or identity without permission), "
             "or the namespace is malformed: nothing is converted")
    tables = []
    for table in plan.get("tables") or []:
        parts = table.split(".")
        if len(parts) != 2 or not all(IDENT.fullmatch(p) for p in parts):
            fail("malformed table: " + repr(table)[:80])
        tables.append((parts[0], parts[1]))
    if not tables:
        fail("no table")
    return action, namespace, tables


def q(name):
    return "`" + name + "`"


def partition_columns(spark, database, table):
    # Three-part name: the run's DEFAULT catalog is graal (catalog spark.conf), not the session.
    return [c.name for c in spark.catalog.listColumns("spark_catalog." + q(database) + "." + q(table)) if c.isPartition]


def convert(spark, action, namespace, database, table):
    source = "spark_catalog." + q(database) + "." + q(table)
    target = "graal." + q(namespace) + "." + q(table)
    if action == "copy":
        frame = spark.table(source)
        writer = frame.writeTo(target).using("iceberg")
        parts = partition_columns(spark, database, table)
        if parts:
            from pyspark.sql.functions import col
            writer = writer.partitionedBy(*[col(p) for p in parts])
        writer.createOrReplace()
        return spark.table(target).count(), "rewritten in the graal warehouse" + (" (partitions: " + ", ".join(parts) + ")" if parts else "")
    if action == "snapshot":
        # QUALIFIED names: the procedure resolves both against the CURRENT catalog (graal), not its own. Without
        # `spark_catalog.`, the source was looked up in graal ("isn't in the session catalog"), on any metastore.
        spark.sql("CALL graal.system.snapshot(source_table => 'spark_catalog." + database + "." + table + "', table => 'graal."
                  + namespace + "." + table + "')")
        return None, "snapshot: the Iceberg table references the files in place"
    if action == "add_files":
        if not spark.catalog.tableExists(target):
            # add_files requires the target table: created empty, same schema and same partitions as the Hive table.
            empty = spark.table(source).limit(0).writeTo(target).using("iceberg")
            parts = partition_columns(spark, database, table)
            if parts:
                from pyspark.sql.functions import col
                empty = empty.partitionedBy(*[col(p) for p in parts])
            empty.create()
        spark.sql("CALL graal.system.add_files(table => '" + namespace + "." + table + "', source_table => '"
                  + database + "." + table + "')")
        return None, "files added: the Iceberg table references them in place"
    spark.sql("CALL spark_catalog.system.migrate('" + database + "." + table + "')")
    return None, "migrated IN the customer's metastore (the Hive table has become Iceberg)"


def main(argv):
    action, namespace, tables = parse(argv)
    from pyspark.sql import SparkSession
    spark = SparkSession.builder.getOrCreate()
    if action != "migrate":
        spark.sql("CREATE NAMESPACE IF NOT EXISTS graal." + q(namespace))
    steps, failed, started = [], 0, time.time()
    for database, table in tables:
        t0 = time.time()
        name = database + "." + table
        try:
            rows, message = convert(spark, action, namespace, database, table)
            step = {"id": "table." + name, "name": name, "kind": "table", "status": action, "outcome": "success",
                    "duration_seconds": round(time.time() - t0, 1), "message": message}
            if rows is not None:
                step["rows_affected"] = rows
            print("iceberg-migration : " + name + " — " + message, flush=True)
        except Exception as e:  # a failed table does not stop the following ones
            failed += 1
            reason = (type(e).__name__ + " : " + str(e).splitlines()[0])[:500] if str(e) else type(e).__name__
            step = {"id": "table." + name, "name": name, "kind": "table", "status": action, "outcome": "failure",
                    "duration_seconds": round(time.time() - t0, 1), "message": reason}
            print("iceberg-migration: " + name + " — failed: " + reason, file=sys.stderr, flush=True)
        steps.append(step)
    code = 1 if failed else 0
    print("GRAAL_RUN_REPORT " + json.dumps({"producer": "graal-iceberg-migration", "invocations": [
        {"command": action, "exit_code": code, "elapsed": round(time.time() - started, 1)}], "steps": steps},
        ensure_ascii=False), flush=True)
    print("GRAAL_RUN_RESULTS " + json.dumps({"action": action, "namespace": namespace, "converted": len(tables) - failed,
                                             "failed": failed}), flush=True)
    return code


if __name__ == "__main__":
    sys.exit(main(sys.argv))
</#noparse>
