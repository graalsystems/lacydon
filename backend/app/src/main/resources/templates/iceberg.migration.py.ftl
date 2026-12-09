<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- La conversion Hive → Iceberg de graal (ADR 0105, lot H4). FIXE : le plan arrive en un argument JSON (un mot
     inerte), validé par graal-api (IcebergMigration) ET revalidé ici avant tout SQL. -->
<#noparse>
"""Conversion de tables Hive (catalogue de session sur le métastore du client) en tables Iceberg du catalogue `graal`.

Argument : {"action": "copy|snapshot|add_files|migrate", "tables": ["base.table", ...]}. Le namespace cible est celui
du locataire (GRAAL_ICEBERG_NS, posé par la plateforme), le seul que la façade lui ouvre.
Dernières lignes : GRAAL_RUN_REPORT (une étape par table) puis GRAAL_RUN_RESULTS.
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
        fail("un argument attendu : le plan JSON")
    plan = json.loads(argv[1])
    action = plan.get("action")
    if action not in ACTIONS:
        fail("action inconnue")
    # Sans catalogue `graal` configuré (pas de jeton de run : façade coupée, identité sans /catalog/read), seul
    # `migrate` (qui écrit dans le métastore du client) a un sens. Un namespace explicite ne suffit pas : Spark finissait
    # sur `_LEGACY_ERROR_TEMP_1055` (graal.<ns>) au lieu de dire ce qui manque (mesuré sur k3s le 2026-11-05).
    if action != "migrate" and not os.environ.get("GRAAL_ICEBERG_NS"):
        fail("le catalogue Iceberg graal du locataire n'est pas configuré pour ce run (façade coupée, ou identité du "
             "job sans /catalog/read) : rien n'est converti")
    # Le namespace est celui du locataire, posé par la plateforme ; un `namespace` dans le plan est ignoré (champ
    # `target_namespace` retiré le 2026-11-05). `migrate` n'écrit pas dans le catalogue graal : il n'en a pas besoin.
    namespace = os.environ.get("GRAAL_ICEBERG_NS") or ""
    if action != "migrate" and not NAMESPACE.fullmatch(namespace):
        fail("le catalogue Iceberg du locataire est indisponible (façade coupée ou identité sans droit), "
             "ou le namespace est hors forme : rien n'est converti")
    tables = []
    for table in plan.get("tables") or []:
        parts = table.split(".")
        if len(parts) != 2 or not all(IDENT.fullmatch(p) for p in parts):
            fail("table hors forme : " + repr(table)[:80])
        tables.append((parts[0], parts[1]))
    if not tables:
        fail("aucune table")
    return action, namespace, tables


def q(name):
    return "`" + name + "`"


def partition_columns(spark, database, table):
    # Nom à trois parties : le catalogue PAR DÉFAUT du run est graal (spark.conf du catalogue), pas la session.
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
        return spark.table(target).count(), "réécrite dans l'entrepôt de graal" + (" (partitions : " + ", ".join(parts) + ")" if parts else "")
    if action == "snapshot":
        # Noms QUALIFIÉS : la procédure résout les deux contre le catalogue COURANT (graal), pas contre le sien. Sans
        # `spark_catalog.`, la source était cherchée dans graal (« isn't in the session catalog »), sur tout métastore.
        spark.sql("CALL graal.system.snapshot(source_table => 'spark_catalog." + database + "." + table + "', table => 'graal."
                  + namespace + "." + table + "')")
        return None, "instantané : la table Iceberg référence les fichiers en place"
    if action == "add_files":
        if not spark.catalog.tableExists(target):
            # add_files exige la table cible : créée vide, même schéma et mêmes partitions que la table Hive.
            empty = spark.table(source).limit(0).writeTo(target).using("iceberg")
            parts = partition_columns(spark, database, table)
            if parts:
                from pyspark.sql.functions import col
                empty = empty.partitionedBy(*[col(p) for p in parts])
            empty.create()
        spark.sql("CALL graal.system.add_files(table => '" + namespace + "." + table + "', source_table => '"
                  + database + "." + table + "')")
        return None, "fichiers ajoutés : la table Iceberg les référence en place"
    spark.sql("CALL spark_catalog.system.migrate('" + database + "." + table + "')")
    return None, "migrée DANS le métastore du client (la table Hive est devenue Iceberg)"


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
        except Exception as e:  # une table en échec n'arrête pas les suivantes
            failed += 1
            reason = (type(e).__name__ + " : " + str(e).splitlines()[0])[:500] if str(e) else type(e).__name__
            step = {"id": "table." + name, "name": name, "kind": "table", "status": action, "outcome": "failure",
                    "duration_seconds": round(time.time() - t0, 1), "message": reason}
            print("iceberg-migration : " + name + " — échec : " + reason, file=sys.stderr, flush=True)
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
