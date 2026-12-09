<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Le comparateur de graal (ADR 0105, lot H8). FIXE : le plan arrive en un argument JSON (un mot inerte), validé par
     graal-api (Compare) ET revalidé ici avant tout accès aux données. -->
<#noparse>
"""Compare deux jeux de données (double run) : comptes, statistiques par colonne, lignes divergentes.

Argument : {"left": {...}, "right": {...}, "keys": [], "columns": [], "tolerance": 0.0, "sample_rows": 20,
"fail_on_difference": false}. Dernières lignes : GRAAL_RUN_REPORT (une étape par contrôle) puis GRAAL_RUN_RESULTS
(`equal` : lisible par une ConditionTask, steps.<tâche>.results.equal).
"""
import json
import os
import re
import sys
import time

IDENT = re.compile(r"[A-Za-z0-9_]{1,128}")
COLUMN = re.compile(r"[A-Za-z_][A-Za-z0-9_]{0,127}")
PATH = re.compile(r"s3a://[a-z0-9][a-z0-9.-]{1,61}[a-z0-9](/[A-Za-z0-9._=/-]{0,1023})?")
NUMERIC = {"tinyint", "smallint", "int", "bigint", "float", "double"}


def fail(message):
    print("compare : " + message, file=sys.stderr, flush=True)
    sys.exit(2)


def q(name):
    return "`" + name + "`"


def check_side(side):
    kind = side.get("kind")
    if kind in ("graal", "hive"):
        if not (IDENT.fullmatch(side.get("database", "")) and IDENT.fullmatch(side.get("table", ""))):
            fail("table hors forme")
    elif kind in ("parquet", "orc"):
        if not PATH.fullmatch(side.get("path", "")) or ".." in side["path"]:
            fail("chemin hors forme")
    else:
        fail("côté hors forme")
    return side


def parse(argv):
    if len(argv) != 2:
        fail("un argument attendu : le plan JSON")
    plan = json.loads(argv[1])
    check_side(plan["left"])
    check_side(plan["right"])
    if "graal" in (plan["left"]["kind"], plan["right"]["kind"]) and not os.environ.get("GRAAL_ICEBERG_NS"):
        fail("un côté graal: exige le catalogue Iceberg du locataire, non configuré pour ce run (façade coupée, ou "
             "identité du job sans /catalog/read)")
    for field in ("keys", "columns"):
        for name in plan.get(field) or []:
            if not COLUMN.fullmatch(name):
                fail(field + " : colonne hors forme")
    return plan


def load(spark, side):
    kind = side["kind"]
    if kind == "graal":
        return spark.table("graal." + q(side["database"]) + "." + q(side["table"]))
    if kind == "hive":
        return spark.table("spark_catalog." + q(side["database"]) + "." + q(side["table"]))
    return spark.read.format(kind).load(side["path"])


def label(side):
    return side["kind"] + ":" + (side["database"] + "." + side["table"] if "table" in side else side["path"])


def is_numeric(dtype):
    # Les noms de DataFrame.dtypes (simpleString de Spark) : int, bigint, double, decimal(10,2)…
    return dtype in NUMERIC or dtype.startswith("decimal(")


def close(a, b, tolerance):
    if a is None or b is None:
        return a is None and b is None
    a, b = float(a), float(b)
    if a == b:
        return True
    return abs(a - b) <= tolerance * max(abs(a), abs(b))


def main(argv):
    plan = parse(argv)
    from pyspark.sql import SparkSession
    from pyspark.sql import functions as F
    spark = SparkSession.builder.getOrCreate()
    started = time.time()
    steps = []
    left, right = load(spark, plan["left"]), load(spark, plan["right"])
    left_types = dict(left.dtypes)
    right_types = dict(right.dtypes)
    wanted = plan.get("columns") or [c for c in left.columns if c in right_types]
    missing = [c for c in wanted if c not in left_types or c not in right_types]
    columns = [c for c in wanted if c in left_types and c in right_types]
    keys = plan.get("keys") or []
    for k in keys:
        if k not in left_types or k not in right_types:
            fail("clé « " + k + " » absente d'un côté")
    tolerance = float(plan.get("tolerance") or 0.0)

    left_rows, right_rows = left.count(), right.count()
    steps.append({"id": "rows", "name": "nombre de lignes", "kind": "count", "status": "compared",
                  "outcome": "success" if left_rows == right_rows else "failure", "rows_affected": left_rows,
                  "message": label(plan["left"]) + " : " + str(left_rows) + ", " + label(plan["right"]) + " : " + str(right_rows)})
    if missing:
        steps.append({"id": "columns", "name": "colonnes", "kind": "schema", "status": "missing", "outcome": "failure",
                      "message": "absentes d'un côté : " + ", ".join(missing)})

    mismatched = []
    for c in columns:
        aggs = [F.count(F.col(q(c))).alias("n")]
        numeric = is_numeric(left_types[c]) and is_numeric(right_types[c])
        if numeric:
            aggs += [F.sum(F.col(q(c))).alias("s"), F.min(F.col(q(c))).alias("lo"), F.max(F.col(q(c))).alias("hi")]
        lrow, rrow = left.agg(*aggs).collect()[0], right.agg(*aggs).collect()[0]
        same = lrow["n"] == rrow["n"] and (not numeric or (close(lrow["s"], rrow["s"], tolerance)
                                                            and close(lrow["lo"], rrow["lo"], tolerance)
                                                            and close(lrow["hi"], rrow["hi"], tolerance)))
        if not same:
            mismatched.append(c)
        detail = "non nulles " + str(lrow["n"]) + "/" + str(rrow["n"])
        if numeric:
            detail += ", somme " + str(lrow["s"]) + "/" + str(rrow["s"]) + ", min " + str(lrow["lo"]) + "/" + str(rrow["lo"]) \
                      + ", max " + str(lrow["hi"]) + "/" + str(rrow["hi"])
        steps.append({"id": "column." + c, "name": c, "kind": "column", "status": left_types[c] + "/" + right_types[c],
                      "outcome": "success" if same else "failure", "message": detail})

    sample = int(plan.get("sample_rows", 20))
    projected = [q(c) for c in columns]
    if keys:
        lk = left.select(*projected).withColumn("_h", F.sha2(F.to_json(F.struct(*[F.col(q(c)) for c in columns if c not in keys])), 256))
        rk = right.select(*projected).withColumn("_h", F.sha2(F.to_json(F.struct(*[F.col(q(c)) for c in columns if c not in keys])), 256))
        joined = lk.alias("l").join(rk.alias("r"), on=keys, how="full_outer")
        only_left = joined.filter(F.col("r._h").isNull()).count()
        only_right = joined.filter(F.col("l._h").isNull()).count()
        different = joined.filter(F.col("l._h").isNotNull() & F.col("r._h").isNotNull() & (F.col("l._h") != F.col("r._h")))
        different_count = different.count()
        samples = [row.asDict() for row in different.select(*[q(k) for k in keys]).limit(sample).collect()] if sample else []
    else:
        cols = [F.col(c) for c in projected]
        only_left = left.select(*cols).exceptAll(right.select(*cols)).count()
        only_right = right.select(*cols).exceptAll(left.select(*cols)).count()
        different_count, samples = 0, []
    steps.append({"id": "rows.diff", "name": "lignes", "kind": "rows", "status": "keys" if keys else "multiset",
                  "outcome": "success" if only_left == only_right == different_count == 0 else "failure",
                  "rows_affected": only_left + only_right + different_count,
                  "message": "seulement à gauche " + str(only_left) + ", seulement à droite " + str(only_right)
                             + (", différentes " + str(different_count) if keys else "")
                             + (" ; exemples (clés) : " + json.dumps(samples, default=str, ensure_ascii=False)[:1500] if samples else "")})

    equal = left_rows == right_rows and not missing and not mismatched and only_left == only_right == different_count == 0
    code = 1 if (plan.get("fail_on_difference") and not equal) else 0
    print("compare : " + ("identiques" if equal else "différences trouvées"), flush=True)
    print("GRAAL_RUN_REPORT " + json.dumps({"producer": "graal-compare", "invocations": [
        {"command": "compare", "exit_code": code, "elapsed": round(time.time() - started, 1)}], "steps": steps},
        ensure_ascii=False, default=str), flush=True)
    print("GRAAL_RUN_RESULTS " + json.dumps({"equal": equal, "left_rows": left_rows, "right_rows": right_rows,
                                             "only_left": only_left, "only_right": only_right, "different": different_count,
                                             "columns_mismatch": mismatched + missing}), flush=True)
    return code


if __name__ == "__main__":
    sys.exit(main(sys.argv))
</#noparse>
