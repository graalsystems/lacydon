# SPDX-License-Identifier: Apache-2.0
"""Dataset and cases of the preparation tasks (2026-09-28): a tool, not a suite.

Each case is a DAG `read CSV → task(s) → write CSV`, the schema that verification
must infer for the task, and the rows expected at execution. The same cases are used:

- for generation in the six languages (`test_prep_generation.py`): parseable code,
  or EXPLICIT refusal when the language cannot carry the task (`REFUSED`);
- for real execution of the generated code (`test_prep_execution.py`): Pandas always,
  Dask, PySpark and Beam when they are installed.

The data deliberately carries an apostrophe ("Côte d'Azur"), a separator that
is a regular expression metacharacter ("|") and nulls.
"""

import csv
import glob
import math
from dataclasses import dataclass, field
from pathlib import Path
from typing import Callable, Dict, List, Optional, Tuple

PACA = "Provence-Alpes-Côte d'Azur"
BZH = "Bretagne"

STRUCTURE = [
    {"name": "region", "type": "str"},
    {"name": "city", "type": "str"},
    {"name": "period", "type": "str"},
    {"name": "product", "type": "str"},
    {"name": "qty", "type": "double"},
    {"name": "price", "type": "double"},
    {"name": "tags", "type": "str"},
    # 2026-10-27: a date in French format (including an impossible one and a malformed one)
    # and an order reference, for the `date_parse` and `regex` blocks.
    {"name": "date_fr", "type": "str"},
    {"name": "ref", "type": "str"},
]
HEADER = [column["name"] for column in STRUCTURE]
# `qty` is read as double: an integer column with a null has no non-nullable pandas
# type, and the generated Pandas reader imposes `dtype`.
ROWS = [
    [
        PACA,
        "Nice",
        "2024-01-15",
        "pear",
        "3",
        "1.5",
        "bio|local",
        "15/01/2024",
        "CMD-0042/A",
    ],
    [
        PACA,
        "Nice",
        "2024-02-10",
        "apple",
        "1",
        "2.0",
        "local",
        "10/02/2024",
        "CMD-0007/B",
    ],
    [PACA, "Toulon", "2024-01-20", "pear", "5", "1.5", "", "31/02/2024", ""],
    [BZH, "Rennes", "2024-03-05", "pear", "2", "1.25", "bio", "5/3/2024", "REF 12"],
    [BZH, "Rennes", "2024-03-05", "apple", "", "2.5", "bio|promo", "", "cmd-0099/C"],
]

LANGUAGES = ("pandas", "pyspark", "dask", "beam", "java", "flink", "polars", "duckdb")
# Exports of 2026-10-27: code generated, executed and compared with Pandas here, without a run runtime.
EXPORTS = ("polars", "duckdb")


def normalize(value):
    """A CSV cell, whatever the engine: null → None, `3.0` → 3, `1.50` → 1.5."""
    if value is None:
        return None
    text = str(value).strip()
    if text in ("", "nan", "NaN", "<NA>", "None", "null"):
        return None
    try:
        number = float(text)
    except ValueError:
        return text
    if math.isfinite(number) and number == int(number):
        return int(number)
    return number


def write_input(folder: Path, header: bool = True) -> Path:
    with (folder / "input.csv").open("w", newline="", encoding="utf-8") as handle:
        writer = csv.writer(handle)
        if header:
            writer.writerow(HEADER)
        writer.writerows(ROWS)
    return folder / "input"


# ── Building the DAGs ─────────────────────────────────────────────────────────


def read(task_id: str, path: str, structure=None, header: bool = True) -> dict:
    return {
        "id": task_id,
        "type": "read",
        "params": {
            "type": "file",
            "connector": {"type": "local"},
            "structure": structure or STRUCTURE,
            "object": {"type": "csv", "header": header, "path": path},
        },
    }


def write(task_id: str, dependency: str, path: str, header: bool = True) -> dict:
    return {
        "id": task_id,
        "type": "write",
        "dependency": [dependency],
        "params": {
            "type": "file",
            "connector": {"type": "local"},
            "object": {"type": "csv", "header": header, "path": path},
        },
    }


def step(task_id: str, task_type: str, dependency, params: dict) -> dict:
    if isinstance(dependency, str):
        dependency = [dependency]
    return {
        "id": task_id,
        "type": task_type,
        "dependency": dependency,
        "params": params,
    }


@dataclass
class Case:
    """`tasks(src)`: the tasks between the read `src` and the write; the last one is
    the one whose schema is checked and whose result is written."""

    tasks: Callable[[str], List[dict]]
    schema: List[Tuple[str, str]]
    rows: Optional[List[tuple]] = None
    # Alternative check when the result is not deterministic.
    check: Optional[Callable[[List[str], List[tuple]], None]] = None
    extra_reads: Tuple[str, ...] = ()
    # Languages that do not compare the rows (the code runs, the result differs
    # in a documented way): none today, the slot is kept to say so.
    loose: Tuple[str, ...] = field(default=())

    def dag(self, input_path: str, output_path: str, header: bool = True) -> dict:
        """`header=False` for Flink: it does not write a CSV header (FrameworkVisitor)."""
        tasks = self.tasks("src")
        reads = [
            read(name, input_path, header=header) for name in ("src", *self.extra_reads)
        ]
        return {
            "id": "preparation",
            "tasks": reads
            + tasks
            + [write("out", tasks[-1]["id"], output_path, header)],
        }


def input_rows() -> List[tuple]:
    return [tuple(normalize(value) for value in row) for row in ROWS]


def expect_subset(size: int):
    def check(header, rows):
        assert header == HEADER
        assert len(rows) == size, rows
        assert set(rows) <= set(input_rows()), rows

    return check


CASES: Dict[str, Case] = {
    "select": Case(
        lambda s: [step("t", "select", s, {"columns": ["product", "region"]})],
        [("product", "str"), ("region", "str")],
        rows=[
            ("pear", PACA),
            ("apple", PACA),
            ("pear", PACA),
            ("pear", BZH),
            ("apple", BZH),
        ],
    ),
    "union": Case(
        # The second input has its columns in another order: the union is BY NAME.
        lambda s: [
            step("reverse", "select", "src2", {"columns": list(reversed(HEADER))}),
            step("t", "union", [s, "reverse"], {"distinct": False}),
        ],
        [(column["name"], column["type"]) for column in STRUCTURE],
        rows=input_rows() * 2,
        extra_reads=("src2",),
    ),
    "union-distinct": Case(
        lambda s: [step("t", "union", [s, "src2"], {"distinct": True})],
        [(column["name"], column["type"]) for column in STRUCTURE],
        rows=input_rows(),
        extra_reads=("src2",),
    ),
    "limit": Case(
        lambda s: [step("t", "limit", s, {"n": 2})],
        [(column["name"], column["type"]) for column in STRUCTURE],
        check=expect_subset(2),
    ),
    "sample": Case(
        lambda s: [step("t", "sample", s, {"fraction": 1.0, "seed": 7})],
        [(column["name"], column["type"]) for column in STRUCTURE],
        rows=input_rows(),
    ),
    "compute": Case(
        lambda s: [
            step(
                "t",
                "compute",
                s,
                {
                    "column": "buyer's amount",
                    "expression": {
                        "type": "multiply",
                        "left": {"type": "column", "name": "qty"},
                        "right": {
                            "type": "add",
                            "left": {"type": "column", "name": "price"},
                            "right": {"type": "literal", "value": 1},
                        },
                    },
                },
            ),
            step(
                "t2",
                "compute",
                "t",
                {
                    "column": "half",
                    "expression": {
                        "type": "divide",
                        "left": {"type": "literal", "value": 5},
                        "right": {"type": "literal", "value": 2},
                    },
                },
            ),
            step(
                "t3", "select", "t2", {"columns": ["city", "buyer's amount", "half"]}
            ),
        ],
        [("city", "str"), ("buyer's amount", "double"), ("half", "double")],
        rows=[
            ("Nice", 7.5, 2.5),
            ("Nice", 3, 2.5),
            ("Toulon", 12.5, 2.5),
            ("Rennes", 4.5, 2.5),
            ("Rennes", None, 2.5),
        ],
    ),
    "cast": Case(
        lambda s: [
            step(
                "t",
                "cast",
                s,
                {
                    "columns": [
                        {"name": "price", "type": "int32"},
                        {"name": "qty", "type": "str"},
                    ]
                },
            ),
            step("t2", "select", "t", {"columns": ["city", "price", "qty"]}),
        ],
        [("city", "str"), ("price", "int32"), ("qty", "str")],
        # `qty` read as double then converted to text: "3.0", normalized to 3.
        rows=[
            ("Nice", 1, 3),
            ("Nice", 2, 1),
            ("Toulon", 1, 5),
            ("Rennes", 1, 2),
            ("Rennes", 2, None),
        ],
    ),
    "fill-null": Case(
        lambda s: [
            step("t", "fill_null", s, {"values": {"qty": 0, "tags": "none"}}),
            step("t2", "select", "t", {"columns": ["product", "qty", "tags"]}),
        ],
        [("product", "str"), ("qty", "double"), ("tags", "str")],
        rows=[
            ("pear", 3, "bio|local"),
            ("apple", 1, "local"),
            ("pear", 5, "none"),
            ("pear", 2, "bio"),
            ("apple", 0, "bio|promo"),
        ],
    ),
    "drop-null": Case(
        lambda s: [
            step("t", "drop_null", s, {"columns": ["qty", "price"], "how": "any"})
        ],
        [(column["name"], column["type"]) for column in STRUCTURE],
        rows=[row for row in input_rows() if row[4] is not None],
    ),
    "pivot": Case(
        lambda s: [
            step(
                "t",
                "pivot",
                s,
                {
                    "index": ["region"],
                    "pivot_column": "product",
                    "value_column": "qty",
                    "aggregation": "sum",
                    "pivot_values": ["pear", "apple", "kiwi"],
                },
            )
        ],
        [
            ("region", "str"),
            ("pear", "double"),
            ("apple", "double"),
            ("kiwi", "double"),
        ],
        # (Bretagne, apple: apple) only has a null quantity: null, not 0; kiwi does not exist.
        rows=[(PACA, 8, 1, None), (BZH, 2, None, None)],
    ),
    "unpivot": Case(
        lambda s: [
            step(
                "t",
                "unpivot",
                s,
                {
                    "id_columns": ["city", "product"],
                    "value_columns": ["qty", "price"],
                    "variable_column": "measure",
                    "value_column": "value",
                },
            )
        ],
        [("city", "str"), ("product", "str"), ("measure", "str"), ("value", "double")],
        rows=[
            ("Nice", "pear", "qty", 3),
            ("Nice", "apple", "qty", 1),
            ("Toulon", "pear", "qty", 5),
            ("Rennes", "pear", "qty", 2),
            ("Rennes", "apple", "qty", None),
            ("Nice", "pear", "price", 1.5),
            ("Nice", "apple", "price", 2),
            ("Toulon", "pear", "price", 1.5),
            ("Rennes", "pear", "price", 1.25),
            ("Rennes", "apple", "price", 2.5),
        ],
    ),
    "window-row-number": Case(
        lambda s: [
            step(
                "t",
                "window",
                s,
                {
                    "function": "row_number",
                    "partition_by": ["region"],
                    "order_by": [
                        {"name": "period", "direction": "asc"},
                        {"name": "product"},
                    ],
                    "output": "rank",
                },
            ),
            step(
                "t2", "select", "t", {"columns": ["region", "period", "product", "rank"]}
            ),
        ],
        [("region", "str"), ("period", "str"), ("product", "str"), ("rank", "int32")],
        rows=[
            (PACA, "2024-01-15", "pear", 1),
            (PACA, "2024-01-20", "pear", 2),
            (PACA, "2024-02-10", "apple", 3),
            (BZH, "2024-03-05", "apple", 1),
            (BZH, "2024-03-05", "pear", 2),
        ],
    ),
    "window-rank": Case(
        lambda s: [
            step(
                "t",
                "window",
                s,
                {
                    "function": "rank",
                    "partition_by": ["region"],
                    "order_by": [{"name": "period", "direction": "desc"}],
                    "output": "rank",
                },
            ),
            step(
                "t2", "select", "t", {"columns": ["region", "period", "product", "rank"]}
            ),
        ],
        [("region", "str"), ("period", "str"), ("product", "str"), ("rank", "int32")],
        rows=[
            (PACA, "2024-02-10", "apple", 1),
            (PACA, "2024-01-20", "pear", 2),
            (PACA, "2024-01-15", "pear", 3),
            (BZH, "2024-03-05", "apple", 1),
            (BZH, "2024-03-05", "pear", 1),
        ],
    ),
    "window-dense-rank": Case(
        lambda s: [
            step(
                "t",
                "window",
                s,
                {
                    "function": "dense_rank",
                    "order_by": [{"name": "price", "direction": "desc"}],
                    "output": "rank",
                },
            ),
            step("t2", "select", "t", {"columns": ["city", "product", "rank"]}),
        ],
        [("city", "str"), ("product", "str"), ("rank", "int32")],
        rows=[
            ("Rennes", "apple", 1),
            ("Nice", "apple", 2),
            ("Nice", "pear", 3),
            ("Toulon", "pear", 3),
            ("Rennes", "pear", 4),
        ],
    ),
    "window-cumulative-sum": Case(
        lambda s: [
            step(
                "t",
                "window",
                s,
                {
                    "function": "cumulative_sum",
                    "partition_by": ["region"],
                    "order_by": [{"name": "period"}, {"name": "product"}],
                    "column": "price",
                    "output": "total",
                },
            ),
            step(
                "t2", "select", "t", {"columns": ["region", "period", "product", "total"]}
            ),
        ],
        [("region", "str"), ("period", "str"), ("product", "str"), ("total", "double")],
        rows=[
            (PACA, "2024-01-15", "pear", 1.5),
            (PACA, "2024-01-20", "pear", 3),
            (PACA, "2024-02-10", "apple", 5),
            (BZH, "2024-03-05", "apple", 2.5),
            (BZH, "2024-03-05", "pear", 3.75),
        ],
    ),
    "explode": Case(
        lambda s: [
            step("t", "explode", s, {"column": "tags", "separator": "|"}),
            step("t2", "select", "t", {"columns": ["city", "product", "tags"]}),
        ],
        [("city", "str"), ("product", "str"), ("tags", "str")],
        rows=[
            ("Nice", "pear", "bio"),
            ("Nice", "pear", "local"),
            ("Nice", "apple", "local"),
            ("Toulon", "pear", None),
            ("Rennes", "pear", "bio"),
            ("Rennes", "apple", "bio"),
            ("Rennes", "apple", "promo"),
        ],
    ),
    "string": Case(
        lambda s: [
            step(
                "t",
                "string",
                s,
                {"column": "region", "operation": "upper", "output": "REGION"},
            ),
            step("t2", "string", "t", {"column": "city", "operation": "lower"}),
            step("t3", "select", "t2", {"columns": ["REGION", "city"]}),
        ],
        [("REGION", "str"), ("city", "str")],
        rows=[
            (PACA.upper(), "nice"),
            (PACA.upper(), "nice"),
            (PACA.upper(), "toulon"),
            (BZH.upper(), "rennes"),
            (BZH.upper(), "rennes"),
        ],
    ),
    "date-part": Case(
        lambda s: [
            step(
                "t", "date_part", s, {"column": "period", "part": "month", "output": "m"}
            ),
            step(
                "t2",
                "date_part",
                "t",
                {"column": "period", "part": "year", "output": "order_year"},
            ),
            step("t3", "select", "t2", {"columns": ["period", "m", "order_year"]}),
        ],
        [("period", "str"), ("m", "int32"), ("order_year", "int32")],
        rows=[
            ("2024-01-15", 1, 2024),
            ("2024-02-10", 2, 2024),
            ("2024-01-20", 1, 2024),
            ("2024-03-05", 3, 2024),
            ("2024-03-05", 3, 2024),
        ],
    ),
    # ── Lot "functions" (2026-10-27) ────────────────────────────────────────
    "deduplicate": Case(
        # The most RECENT row per city; Rennes has two rows on the same day,
        # separated by the product.
        lambda s: [
            step(
                "t",
                "deduplicate",
                s,
                {
                    "keys": ["city"],
                    "order_by": [
                        {"name": "period", "direction": "desc"},
                        {"name": "product", "direction": "asc"},
                    ],
                },
            ),
            step("t2", "select", "t", {"columns": ["city", "period", "product"]}),
        ],
        [("city", "str"), ("period", "str"), ("product", "str")],
        rows=[
            ("Nice", "2024-02-10", "apple"),
            ("Toulon", "2024-01-20", "pear"),
            ("Rennes", "2024-03-05", "apple"),
        ],
    ),
    "window-lag-lead": Case(
        lambda s: [
            step(
                "t",
                "window",
                s,
                {
                    "function": "lag",
                    "partition_by": ["region"],
                    "order_by": [{"name": "period"}, {"name": "product"}],
                    "column": "price",
                    "output": "price_previous",
                },
            ),
            step(
                "t2",
                "window",
                "t",
                {
                    "function": "lead",
                    "partition_by": ["region"],
                    "order_by": [{"name": "period"}, {"name": "product"}],
                    "column": "qty",
                    "offset": 1,
                    "output": "qty_next",
                },
            ),
            step(
                "t3",
                "select",
                "t2",
                {
                    "columns": [
                        "region",
                        "period",
                        "product",
                        "price_previous",
                        "qty_next",
                    ]
                },
            ),
        ],
        [
            ("region", "str"),
            ("period", "str"),
            ("product", "str"),
            ("price_previous", "double"),
            ("qty_next", "double"),
        ],
        rows=[
            (PACA, "2024-01-15", "pear", None, 5),
            (PACA, "2024-01-20", "pear", 1.5, 1),
            (PACA, "2024-02-10", "apple", 1.5, None),
            (BZH, "2024-03-05", "apple", None, 2),
            (BZH, "2024-03-05", "pear", 2.5, None),
        ],
    ),
    "window-rolling": Case(
        lambda s: [
            step(
                "t",
                "window",
                s,
                {
                    "function": "rolling_mean",
                    "partition_by": ["region"],
                    "order_by": [{"name": "period"}, {"name": "product"}],
                    "column": "price",
                    "size": 2,
                    "output": "price_medium_2",
                },
            ),
            # Without partition, over the whole dataset; the null of Rennes (apple) is ignored.
            step(
                "t2",
                "window",
                "t",
                {
                    "function": "rolling_sum",
                    "order_by": [{"name": "period"}, {"name": "product"}],
                    "column": "qty",
                    "size": 2,
                    "output": "qty_2",
                },
            ),
            step(
                "t3",
                "select",
                "t2",
                {"columns": ["period", "product", "price_medium_2", "qty_2"]},
            ),
        ],
        [
            ("period", "str"),
            ("product", "str"),
            ("price_medium_2", "double"),
            ("qty_2", "double"),
        ],
        rows=[
            ("2024-01-15", "pear", 1.5, 3),
            ("2024-01-20", "pear", 1.5, 8),
            ("2024-02-10", "apple", 1.75, 6),
            ("2024-03-05", "apple", 2.5, 1),
            ("2024-03-05", "pear", 1.875, 2),
        ],
    ),
    "regex-extract": Case(
        # Group 2 of the first match, then the whole match (group 0);
        # case sensitive ("cmd-0099/C" does not match the first pattern).
        lambda s: [
            step(
                "t",
                "regex",
                s,
                {
                    "column": "ref",
                    "operation": "extract",
                    "pattern": "([A-Z]+)-(\\d+)",
                    "group": 2,
                    "output": "ref_number",
                },
            ),
            step(
                "t2",
                "regex",
                "t",
                {
                    "column": "ref",
                    "operation": "extract",
                    "pattern": "\\d+",
                    "group": 0,
                    "output": "digits",
                },
            ),
            step("t3", "select", "t2", {"columns": ["ref", "ref_number", "digits"]}),
        ],
        [("ref", "str"), ("ref_number", "str"), ("digits", "str")],
        rows=[
            ("CMD-0042/A", "0042", "0042"),
            ("CMD-0007/B", "0007", "0007"),
            (None, None, None),
            ("REF 12", None, "12"),
            ("cmd-0099/C", None, "0099"),
        ],
    ),
    "regex-replace": Case(
        lambda s: [
            step(
                "t",
                "regex",
                s,
                {
                    "column": "ref",
                    "operation": "replace",
                    "pattern": "[0-9]",
                    "replacement": "#",
                    "output": "masked",
                },
            ),
            step("t2", "select", "t", {"columns": ["city", "masked"]}),
        ],
        [("city", "str"), ("masked", "str")],
        rows=[
            ("Nice", "CMD-####/A"),
            ("Nice", "CMD-####/B"),
            ("Toulon", None),
            ("Rennes", "REF ##"),
            ("Rennes", "cmd-####/C"),
        ],
    ),
    "date-parse": Case(
        # 31/02 does not exist, "5/3/2024" does not have the JJ/MM/AAAA shape: nulls everywhere.
        lambda s: [
            step(
                "t",
                "date_parse",
                s,
                {"column": "date_fr", "format": "DD/MM/YYYY", "output": "date_iso"},
            ),
            step(
                "t2",
                "date_part",
                "t",
                {"column": "date_iso", "part": "month", "output": "m"},
            ),
            step("t3", "select", "t2", {"columns": ["date_fr", "date_iso", "m"]}),
        ],
        [("date_fr", "str"), ("date_iso", "str"), ("m", "int32")],
        rows=[
            ("15/01/2024", "2024-01-15", 1),
            ("10/02/2024", "2024-02-10", 2),
            ("31/02/2024", None, None),
            ("5/3/2024", None, None),
            (None, None, None),
        ],
    ),
    "bin": Case(
        lambda s: [
            step(
                "t",
                "bin",
                s,
                {
                    "column": "price",
                    "edges": [0, 1.5, 2.5, 10],
                    "labels": ["low", "medium", "high"],
                    "output": "tier",
                },
            ),
            # 5 is outside the bounds [0, 4[: null; a null quantity too.
            step(
                "t2",
                "bin",
                "t",
                {
                    "column": "qty",
                    "edges": [0, 2, 4],
                    "labels": ["few", "many"],
                    "output": "volume",
                },
            ),
            step("t3", "select", "t2", {"columns": ["price", "tier", "qty", "volume"]}),
        ],
        [("price", "double"), ("tier", "str"), ("qty", "double"), ("volume", "str")],
        rows=[
            (1.5, "medium", 3, "many"),
            (2.0, "medium", 1, "few"),
            (1.5, "medium", 5, None),
            (1.25, "low", 2, "many"),
            (2.5, "high", None, None),
        ],
    ),
}

# What each language refuses, with an explicit `UnsupportedTaskError` at verification.
REFUSED = {
    # 2026-10-27: DuckDB does not distinguish "REGION" from "region" (case-insensitive
    # identifiers); the `string` case produces both.
    ("string", "duckdb"),
    ("deduplicate", "beam"),
    ("window-lag-lead", "beam"),
    ("window-lag-lead", "dask"),
    ("window-rolling", "beam"),
    ("window-rolling", "dask"),
    ("limit", "beam"),
    ("window-row-number", "beam"),
    ("window-rank", "beam"),
    ("window-dense-rank", "beam"),
    ("window-cumulative-sum", "beam"),
    ("window-rank", "dask"),
    ("window-dense-rank", "dask"),
    ("explode", "flink"),
}


# ── Reading and comparing the results ─────────────────────────────────────────


def read_output(
    base: Path, names: Optional[List[str]] = None
) -> Tuple[List[str], List[tuple]]:
    """The written result: a file (Pandas, Dask), a directory of parts (Spark, Flink)
    or shards (Beam, `output.csv-00000-of-00001`). `names`: output without header."""
    target = Path(f"{base}.csv")
    if target.is_dir():
        files = sorted(glob.glob(str(target / "part-*")))
    elif target.exists():
        files = [str(target)]
    else:
        files = sorted(glob.glob(f"{target}-*"))
    assert files, f"no output under {target}"
    header: List[str] = []
    rows: List[tuple] = []
    for name in files:
        with open(name, encoding="utf-8", newline="") as handle:
            reader = list(csv.reader(handle))
        if names is not None:
            header = list(names)
            rows += [tuple(normalize(value) for value in row) for row in reader]
            continue
        if not reader:
            continue
        header = reader[0]
        rows += [tuple(normalize(value) for value in row) for row in reader[1:]]
    return header, rows


def sort_key(row: tuple):
    return tuple("" if value is None else str(value) for value in row)


def assert_result(case: Case, header: List[str], rows: List[tuple]):
    if case.check is not None:
        case.check(header, rows)
        return
    assert header == [name for name, _ in case.schema]
    expected = [tuple(normalize(value) for value in row) for row in case.rows]
    assert sorted(rows, key=sort_key) == sorted(expected, key=sort_key)
