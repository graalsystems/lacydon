# SPDX-License-Identifier: Apache-2.0
"""Spark probe (local mode, one pod) of the native binary proof: a computation, returned through GRAAL_RUN_RESULTS."""
import json

from pyspark.sql import SparkSession

spark = SparkSession.builder.getOrCreate()
amount_sum = spark.sparkContext.parallelize(range(100_000), 4).map(lambda x: x * 2).sum()
print("GRAAL_RUN_RESULTS " + json.dumps({"sum": amount_sum, "master": spark.sparkContext.master}))
spark.stop()
