# SPDX-License-Identifier: Apache-2.0
"""Preuve du lot 0 (catalogue, volet moteurs) : un job Dask relit par son NOM la table écrite par Spark,
en dask.dataframe distribué (`graal.read_table_dask` : plan_files sur le client, fichiers lus par les
workers avec le FileIO signé de pyiceberg). Le module `graal` vient du run (catalog.python.sh)."""
import graal


def run(client, table="preuve_spark"):
    ddf = graal.read_table_dask(table)
    rows = int(ddf.shape[0].compute())
    total = int(ddf["id"].sum().compute())
    print(f"GRAAL_DASK_COUNT {table} {rows} {total} partitions={ddf.npartitions}", flush=True)
    return {"table": table, "rows": rows, "sum": total, "partitions": ddf.npartitions}
