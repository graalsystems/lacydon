# SPDX-License-Identifier: Apache-2.0
"""Sonde Spark (mode local, un pod) de la preuve du binaire natif : un calcul, rendu par GRAAL_RUN_RESULTS."""
import json

from pyspark.sql import SparkSession

spark = SparkSession.builder.getOrCreate()
somme = spark.sparkContext.parallelize(range(100_000), 4).map(lambda x: x * 2).sum()
print("GRAAL_RUN_RESULTS " + json.dumps({"sum": somme, "master": spark.sparkContext.master}))
spark.stop()
