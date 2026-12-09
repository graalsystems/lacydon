# SPDX-License-Identifier: Apache-2.0
"""Preuve du lot 0 (catalogue, volet moteurs) : un job Spark natif écrit puis relit une table du catalogue
Iceberg `graal` par son NOM — aucun chemin S3, aucune clé, aucune conf de catalogue dans le job : le run
les reçoit du gabarit (spark.run.sh → catalog.spark.sh → /workspace/secrets/catalog/spark.conf)."""
import sys

from pyspark.sql import SparkSession
from pyspark.sql.functions import lit

table = sys.argv[1] if len(sys.argv) > 1 else "preuve_spark"
spark = SparkSession.builder.getOrCreate()
print(f"GRAAL_SPARK_CATALOG {spark.conf.get('spark.sql.defaultCatalog')} {spark.catalog.currentDatabase()}", flush=True)
spark.sql(f"CREATE TABLE IF NOT EXISTS {table} (id BIGINT, groupe BIGINT) USING iceberg")
df = spark.range(0, 1000).selectExpr("id", "id % 7 AS groupe")
df.writeTo(table).overwrite(lit(True))
n = spark.table(table).count()
s = spark.sql(f"SELECT sum(id) FROM {table}").first()[0]
print(f"GRAAL_SPARK_COUNT {table} {n} {s}", flush=True)
spark.stop()
assert n == 1000 and s == sum(range(1000)), (n, s)
