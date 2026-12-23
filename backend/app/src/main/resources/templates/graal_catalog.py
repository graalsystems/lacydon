"""graal: the tenant's `graal` Iceberg catalog, by table NAME (lot 0, engines part).

Written by the `catalog.python.sh.ftl` template into /tmp/graal-catalog/python/graal/__init__.py, put on
PYTHONPATH, in every python, dask, ray, dbt and notebook run. No S3 path, no key: the
configuration comes from secrets/iceberg.json (under the run's workspace), set by the
`pull-secrets-and-files` init container (the RUN's token, graal-api's REST facade, remote
S3 signing — ADR 0029).

    import graal
    df = graal.read_table("ventes")                    # pandas; "schema.table" or "graal.schema.table" too
    graal.write_table(df, "ventes_agregees")           # creates the table on first call (append by default)
    ddf = graal.read_table_dask("ventes")              # dask.dataframe: one partition per data file
    table = graal.load_table("ventes")                 # pyiceberg Table (scan, history, to_duckdb, to_ray…)
    catalog = graal.catalog()                          # pyiceberg Catalog

The module knows neither the address nor the authentication of the catalog: it passes the
`properties` of iceberg.json to pyiceberg as they are. Changing catalog server (standard REST, OAuth2)
only changes the init container. It is STATIC: no job data is interpolated into it.

Long runs (#447, 2026-10-29): a catalog with VENDED credentials (Polaris) gives them for a bounded
duration (STS, 1 h on dev) and pyiceberg keeps them in the FileIO of the loaded table. `read_*` reload
the table on each call, and dask workers renew their FileIO every 30 min
(`REFRESH_SECONDS`). A table held by the job's code (`load_table`) must be reloaded before each read
when the run exceeds the hour: otherwise ACCESS_DENIED on the first GetObject after expiry. A single
read of more than an hour is not covered.
"""

from __future__ import annotations

import functools
import json
import os
import time

CONFIG = "/workspace/secrets/iceberg.json"
CATALOG_NAME = "graal"
# Maximum age of a dask worker's FileIO: half the lifetime of the vended credentials (1 h on dev).
REFRESH_SECONDS = 1800

__all__ = [
    "CatalogUnavailable",
    "catalog",
    "config",
    "identifier",
    "load_table",
    "namespace",
    "read_arrow",
    "read_table",
    "read_table_dask",
    "write_table",
]


class CatalogUnavailable(RuntimeError):
    """The run has no catalog: identity without the `/catalog/read` permission, or Iceberg facade turned off."""


def config() -> dict:
    """The catalog configuration, reread on each call (the file does not change during the run)."""
    path = os.environ.get("GRAAL_CATALOG_CONFIG") or CONFIG
    if not os.path.isfile(path):
        raise CatalogUnavailable(
            f"graal Iceberg catalog unavailable for this run: {path} missing (the job's identity does not have "
            "the /catalog/read permission on the tenant, or graal-api's Iceberg facade is disabled)"
        )
    with open(path, encoding="utf-8") as handle:
        return json.load(handle)


def _properties(cfg: dict) -> dict:
    properties = cfg.get("properties")
    if properties is None:  # iceberg.json from before lot 0: uri and token only
        properties = {"type": "rest", "uri": cfg["uri"], "token": cfg["token"]}
    return dict(properties)


def namespace(cfg: dict | None = None) -> str:
    """The default namespace: the tenant's schema (`t_<tenant>`)."""
    return (cfg or config()).get("namespace") or "default"


def catalog():
    """The pyiceberg `graal` catalog, built from the properties of iceberg.json alone."""
    from pyiceberg.catalog import load_catalog

    cfg = config()
    return load_catalog(cfg.get("catalog") or CATALOG_NAME, **_properties(cfg))


def identifier(name, cfg: dict | None = None) -> tuple:
    """`table` → (tenant namespace, table); `schema.table` as is; `graal.schema.table` without the
    catalog name. A tuple is returned as is."""
    if isinstance(name, (tuple, list)):
        return tuple(name)
    cfg = cfg or config()
    parts = [part for part in str(name).split(".") if part]
    if not parts:
        raise ValueError("empty table name")
    if len(parts) >= 3 and parts[0] == (cfg.get("catalog") or CATALOG_NAME):
        parts = parts[1:]
    if len(parts) == 1:
        return (namespace(cfg), parts[0])
    return tuple(parts)


def load_table(name):
    """The pyiceberg table. Its vended S3 credentials expire (1 h on dev): reload it before a
    read if it was loaded more than half an hour ago."""
    cfg = config()
    return catalog().load_table(identifier(name, cfg))


def _scan(name, columns=None, row_filter=None, snapshot_id=None, limit=None, case_sensitive=True):
    from pyiceberg.expressions import AlwaysTrue

    table = load_table(name)
    scan = table.scan(
        row_filter=AlwaysTrue() if row_filter is None else row_filter,
        selected_fields=tuple(columns) if columns else ("*",),
        snapshot_id=snapshot_id,
        limit=limit,
        case_sensitive=case_sensitive,
    )
    return table, scan


def read_arrow(name, columns=None, row_filter=None, snapshot_id=None, limit=None):
    """The table (or its projection) as a pyarrow.Table. `row_filter`: pyiceberg expression or string
    (`"amount > 100"`)."""
    return _scan(name, columns, row_filter, snapshot_id, limit)[1].to_arrow()


def read_table(name, columns=None, row_filter=None, snapshot_id=None, limit=None):
    """The table as a pandas.DataFrame, in THIS process (positional delete files applied
    by pyiceberg)."""
    return _scan(name, columns, row_filter, snapshot_id, limit)[1].to_pandas()


def _arrow(data):
    """A pandas frame or a pyarrow table, with the types that Iceberg accepts (an entirely
    null column has no Iceberg type: it becomes text)."""
    import pyarrow as pa

    if not isinstance(data, pa.Table):
        data = pa.Table.from_pandas(data, preserve_index=False)
    columns = []
    for field, column in zip(data.schema, data.columns):
        if pa.types.is_null(field.type):
            column = column.cast(pa.string())
        columns.append(column)
    return pa.Table.from_arrays(columns, names=data.column_names)


def _align(arrow, table):
    """Columns and types of the existing table; a column absent from the data is null in it, a
    column unknown to the table is REFUSED (no silent loss)."""
    import pyarrow as pa

    target = table.schema().as_arrow()
    unknown = [name for name in arrow.column_names if name not in target.names]
    if unknown:
        raise ValueError(
            f"columns missing from table {'.'.join(table.name())}: {', '.join(unknown)} "
            "(evolve the schema first: table.update_schema())"
        )
    columns = []
    for field in target:
        if field.name in arrow.column_names:
            column = arrow.column(field.name)
            if column.type != field.type:
                column = column.cast(field.type)
        else:
            column = pa.nulls(len(arrow), type=field.type)
        columns.append(column)
    return pa.Table.from_arrays(columns, schema=target)


def write_table(data, name, mode="append", create=True):
    """Writes a pandas frame or a pyarrow table: `append` (default) or `overwrite`. The table is
    created on first call from the data's schema (`create=False`: it must exist). Returns the
    pyiceberg table read back."""
    if mode not in ("append", "overwrite"):
        raise ValueError(f"mode {mode!r}: append or overwrite")
    cfg = config()
    cat = catalog()
    ident = identifier(name, cfg)
    arrow = _arrow(data)
    if create:
        try:
            cat.create_namespace_if_not_exists(ident[:-1])
        except Exception:  # the facade only opens the tenant's namespace, which it creates itself
            pass
        table = cat.create_table_if_not_exists(ident, schema=arrow.schema)
    else:
        table = cat.load_table(ident)
    rows = _align(arrow, table)
    if mode == "append":
        table.append(rows)
    else:
        table.overwrite(rows)
    return cat.load_table(ident)


# ── Dask: one partition per data file, read BY THE WORKER ──────────────────────────────────────────


@functools.lru_cache(maxsize=32)
def _worker_io(ident, location, period):
    """On the worker: the table's FileIO (remote S3 signing), rebuilt by the worker ITSELF
    from the catalog, hence from iceberg.json (the pod's 0600 file, inherited through GRAAL_CATALOG_CONFIG).
    Once per table, per process and per `period` (REFRESH_SECONDS slice): vended credentials
    expire, a FileIO kept for the whole life of the worker ended in ACCESS_DENIED (#447). The properties of the
    client's FileIO (`table.io.properties`) carry the run token (and, on a catalog with vended credentials, S3
    keys): they NEVER travel in the task graph, which dask serializes to the scheduler and the workers."""
    return catalog().load_table(ident).io


def _read_task(task, ident, metadata, projected_schema, row_filter, case_sensitive, target):
    """On the worker: the only file of this partition, read with the worker's FileIO."""
    from pyiceberg.io.pyarrow import ArrowScan

    io = _worker_io(tuple(ident), metadata.location, int(time.time() // REFRESH_SECONDS))
    arrow = ArrowScan(metadata, io, projected_schema, row_filter, case_sensitive).to_table([task])
    return arrow.cast(target).to_pandas()


def read_table_dask(name, columns=None, row_filter=None, snapshot_id=None, case_sensitive=True):
    """The table as a DISTRIBUTED dask.dataframe: `plan_files()` on the client, then each worker reads its
    files itself (no data goes through the client), with a FileIO that it builds from the
    run's catalog (the token does not go through the task graph). A table that carries delete
    files (merge-on-read) is REFUSED: `read_table` (pandas, one process) applies them."""
    import dask.dataframe as dd
    table, scan = _scan(name, columns, row_filter, snapshot_id, None, case_sensitive)
    tasks = list(scan.plan_files())
    with_deletes = [task.file.file_path for task in tasks if task.delete_files]
    if with_deletes:
        raise NotImplementedError(
            f"read_table_dask: table {'.'.join(table.name())} carries delete files "
            f"({len(with_deletes)} data file(s) concerned); distributed reading not handled — "
            "graal.read_table() applies them, or compact the table first"
        )
    projected = scan.projection()
    target = projected.as_arrow()
    meta = target.empty_table().to_pandas()
    if not tasks:
        return dd.from_pandas(meta, npartitions=1)
    return dd.from_map(
        _read_task,
        tasks,
        # No FileIO or its properties (run token): only the table name, read back by the worker.
        args=[tuple(table.name()), table.metadata, projected, scan.row_filter, case_sensitive, target],
        meta=meta,
        label="graal-iceberg",
        enforce_metadata=False,
    )
