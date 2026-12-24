# SPDX-License-Identifier: Apache-2.0
"""Proof of lot 0 (catalog, engines part): a Dask job reads back by its NAME the table written by Spark,
as a distributed dask.dataframe (`graal.read_table_dask`: plan_files on the client, files read by the
workers with pyiceberg's signed FileIO). The `graal` module comes from the run (catalog.python.sh)."""
import graal


def run(client, table="proof_spark"):
    ddf = graal.read_table_dask(table)
    rows = int(ddf.shape[0].compute())
    total = int(ddf["id"].sum().compute())
    print(f"GRAAL_DASK_COUNT {table} {rows} {total} partitions={ddf.npartitions}", flush=True)
    return {"table": table, "rows": rows, "sum": total, "partitions": ddf.npartitions}
