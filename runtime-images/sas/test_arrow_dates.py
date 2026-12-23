# SPDX-License-Identifier: Apache-2.0
"""SAS dates arrive in the lake as real dates (observed on dev on 2026-10-23).

`summary_day_region_2024`, written by the demo SAS project, had its `date` column (DATE9. format) as
`double`: 23376, the number of days since 1960-01-01. Trino, Spark and the catalog only saw
a number in it. A variable with a date format must be written as `date32`, with a datetime format as
`timestamp`, and come back unchanged into graal-sas. Red without the fix.

    PYTHONPATH=. python3 -m pytest test_arrow_dates.py      (or python3 test_arrow_dates.py)
"""
import datetime as dt
import tempfile

import pandas as pd
import pyarrow as pa

from graal_sas.libraries import IcebergLibrary, from_arrow, to_arrow
from graal_sas.table import Column, Table

DAY = 23376.0          # 2024-01-01 en date SAS
INSTANT = 2019686400.5  # 2024-01-01T00:00:00.5 en datetime SAS


def table():
    cols = [Column("date", "N", 8, "DATE9."), Column("vu", "N", 8, "DATETIME19."),
            Column("conso", "N", 8, "COMMA10.2"), Column("region", "C", 12)]
    frame = pd.DataFrame({"date": [DAY, float("nan")], "vu": [INSTANT, float("nan")],
                          "conso": [1500.25, float("nan")], "region": ["Bretagne", ""]})
    return Table(cols, frame)


def test_date_and_datetime_formats_give_arrow_temporal_types():
    at = to_arrow(table())
    assert at.schema.field("date").type == pa.date32()
    assert at.schema.field("vu").type == pa.timestamp("us")
    assert at.schema.field("conso").type == pa.float64()
    assert at.column("date")[0].as_py() == dt.date(2024, 1, 1)
    assert at.column("vu")[0].as_py() == dt.datetime(2024, 1, 1, 0, 0, 0, 500000)
    assert at.column("date")[1].as_py() is None


def test_graal_sas_rereads_its_dates_as_sas_numbers_with_their_format():
    back = from_arrow(to_arrow(table()))
    assert back.df["date"].iloc[0] == DAY
    assert back.df["vu"].iloc[0] == INSTANT
    assert pd.isna(back.df["date"].iloc[1])
    assert back.col("date").format == "DATE9."
    assert back.col("vu").format == "DATETIME19."


def test_a_date_from_another_engine_becomes_a_sas_date():
    at = pa.table({"day": pa.array([dt.date(2024, 1, 1)], type=pa.date32())})
    back = from_arrow(at)
    assert back.df["day"].iloc[0] == DAY
    assert back.col("day").format == "DATE9."


def test_iceberg_recreates_a_table_whose_date_was_a_double():
    from pyiceberg.catalog.sql import SqlCatalog
    with tempfile.TemporaryDirectory() as tmp:
        catalog = SqlCatalog("t", uri=f"sqlite:///{tmp}/c.db", warehouse=f"file://{tmp}")
        catalog.create_namespace("t_energie_demo")
        old = pa.table({"date": pa.array([DAY]), "conso": pa.array([1.0]),
                           "region": pa.array(["Bretagne"]), "vu": pa.array([INSTANT])})
        catalog.create_table(("t_energie_demo", "summary"), schema=old.schema).append(old)

        lac = IcebergLibrary.__new__(IcebergLibrary)
        lac.name, lac.catalog, lac.namespace = "LAC", catalog, "t_energie_demo"
        lac.put("summary", table())

        types = {f.name: str(f.field_type) for f in catalog.load_table(("t_energie_demo", "summary")).schema().fields}
        assert types == {"date": "date", "vu": "timestamp", "conso": "double", "region": "string"}
        back = lac.get("summary")
        assert back.df["date"].iloc[0] == DAY
        assert back.col("date").format == "DATE9."

        before = catalog.load_table(("t_energie_demo", "summary")).metadata.table_uuid
        lac.put("summary", table())  # same schema: rewritten in place, not recreated
        assert catalog.load_table(("t_energie_demo", "summary")).metadata.table_uuid == before


if __name__ == "__main__":
    for name, fn in list(globals().items()):
        if name.startswith("test_"):
            fn()
            print("PASS", name)
