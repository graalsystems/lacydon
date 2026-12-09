# SPDX-License-Identifier: Apache-2.0
"""Les dates SAS arrivent au lac en vraies dates (relevé sur dev le 2026-10-23).

`bilan_jour_region_2024`, écrite par le projet SAS de démo, avait sa colonne `date` (format DATE9.) en
`double` : 23376, le nombre de jours depuis le 1960-01-01. Trino, Spark et le catalogue n'y voyaient
qu'un nombre. Une variable au format date doit être écrite en `date32`, au format datetime en
`timestamp`, et revenir telle quelle dans graal-sas. Rouge sans le correctif.

    PYTHONPATH=. python3 -m pytest test_arrow_dates.py      (ou python3 test_arrow_dates.py)
"""
import datetime as dt
import tempfile

import pandas as pd
import pyarrow as pa

from graal_sas.libraries import IcebergLibrary, from_arrow, to_arrow
from graal_sas.table import Column, Table

JOUR = 23376.0          # 2024-01-01 en date SAS
INSTANT = 2019686400.5  # 2024-01-01T00:00:00.5 en datetime SAS


def table():
    cols = [Column("date", "N", 8, "DATE9."), Column("vu", "N", 8, "DATETIME19."),
            Column("conso", "N", 8, "COMMA10.2"), Column("region", "C", 12)]
    frame = pd.DataFrame({"date": [JOUR, float("nan")], "vu": [INSTANT, float("nan")],
                          "conso": [1500.25, float("nan")], "region": ["Bretagne", ""]})
    return Table(cols, frame)


def test_les_formats_date_et_datetime_donnent_des_types_arrow_temporels():
    at = to_arrow(table())
    assert at.schema.field("date").type == pa.date32()
    assert at.schema.field("vu").type == pa.timestamp("us")
    assert at.schema.field("conso").type == pa.float64()
    assert at.column("date")[0].as_py() == dt.date(2024, 1, 1)
    assert at.column("vu")[0].as_py() == dt.datetime(2024, 1, 1, 0, 0, 0, 500000)
    assert at.column("date")[1].as_py() is None


def test_graal_sas_relit_ses_dates_en_nombres_sas_avec_leur_format():
    back = from_arrow(to_arrow(table()))
    assert back.df["date"].iloc[0] == JOUR
    assert back.df["vu"].iloc[0] == INSTANT
    assert pd.isna(back.df["date"].iloc[1])
    assert back.col("date").format == "DATE9."
    assert back.col("vu").format == "DATETIME19."


def test_une_date_d_un_autre_moteur_devient_une_date_sas():
    at = pa.table({"jour": pa.array([dt.date(2024, 1, 1)], type=pa.date32())})
    back = from_arrow(at)
    assert back.df["jour"].iloc[0] == JOUR
    assert back.col("jour").format == "DATE9."


def test_iceberg_recree_une_table_dont_la_date_etait_un_double():
    from pyiceberg.catalog.sql import SqlCatalog
    with tempfile.TemporaryDirectory() as tmp:
        catalog = SqlCatalog("t", uri=f"sqlite:///{tmp}/c.db", warehouse=f"file://{tmp}")
        catalog.create_namespace("t_energie_demo")
        ancien = pa.table({"date": pa.array([JOUR]), "conso": pa.array([1.0]),
                           "region": pa.array(["Bretagne"]), "vu": pa.array([INSTANT])})
        catalog.create_table(("t_energie_demo", "bilan"), schema=ancien.schema).append(ancien)

        lac = IcebergLibrary.__new__(IcebergLibrary)
        lac.name, lac.catalog, lac.namespace = "LAC", catalog, "t_energie_demo"
        lac.put("bilan", table())

        types = {f.name: str(f.field_type) for f in catalog.load_table(("t_energie_demo", "bilan")).schema().fields}
        assert types == {"date": "date", "vu": "timestamp", "conso": "double", "region": "string"}
        back = lac.get("bilan")
        assert back.df["date"].iloc[0] == JOUR
        assert back.col("date").format == "DATE9."

        avant = catalog.load_table(("t_energie_demo", "bilan")).metadata.table_uuid
        lac.put("bilan", table())  # même schéma : réécrite en place, pas recréée
        assert catalog.load_table(("t_energie_demo", "bilan")).metadata.table_uuid == avant


if __name__ == "__main__":
    for name, fn in list(globals().items()):
        if name.startswith("test_"):
            fn()
            print("PASS", name)
