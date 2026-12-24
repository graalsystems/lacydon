# SPDX-License-Identifier: Apache-2.0
"""Code injection in the generated code: each payload is refused (422) or inert.

Workstream C2 (b) of the 2026-09-27 review. The review measured that a filter value
`x') ; __import__('os').system('id') ; ('` produced a valid PySpark that called
`os.system`, and that an apostrophe ("Côte d'Azur") broke the code.

For each node that carries a user string, each framework and each
payload, we go through the real route (`POST /tasks/actions`, action `code`) and require
one of two results:

- **422 refusal**, with a message that says what is refused: for what becomes a variable
  or method name (task id, dependency, sort direction), a SQL identifier,
  or a line of `flink-conf.yaml`;
- **200 and an inert payload**: the code parses (`ast.parse` in Python, Java lexical
  analyzer otherwise), it has exactly the **same shape** as the code produced with a
  harmless value (so the payload added neither a call nor a statement), and the payload
  is found intact in a string literal.

`test_java_sources_parse_with_javac` additionally has javac analyze all the
Java and Flink sources produced (if a JDK is present).
"""

import json
import re
from dataclasses import dataclass
from typing import Callable, Dict, Optional, Tuple

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from etl.dag import codegen, portable
from etl.dag.router import router
from etl.dag.runtime import runtime_source
from tests.unit.dag.codegen_checks import (
    RUNNER_FILE,
    RUNTIME_FILE,
    code_file,
    java_available,
    java_shape,
    java_strings,
    javac_parse,
    py_forbidden_calls,
    py_shape,
    py_strings,
    sql_shape,
    sql_strings,
    unzip,
)

PYTHON = ("pandas", "pyspark", "dask", "beam")
JAVA = ("java", "flink")
# Exports of 2026-10-27: Polars (Python, same AST checks) and DuckDB (SQL
# script: same token SHAPE as harmless SQL, frozen Python launcher).
EXPORTS = ("polars", "duckdb")
ALL = PYTHON + JAVA + EXPORTS
BENIGN = "value"

PAYLOADS: Dict[str, str] = {
    "apostrophe": "x' ; __import__('os').system('id') ; '",
    "quote": 'x" ; __import__("os").system("id") ; "',
    "fermeture-call": "x') ; __import__('os').system('id') ; ('",
    "triple-apostrophe": "x''' + __import__('os').system('id') + '''",
    "triple-quote": 'x""" + __import__("os").system("id") + """',
    "antislash": "x\\' ; __import__('os').system('id') #",
    "antislash-final": "x\\",
    "newline": "x\n__import__('os').system('id')\n",
    "return-chariot": "x\r\n__import__('os').system('id')",
    "import-nu": "__import__('os').system('id')",
    "f-string": "{__import__('os').system('id')}",
    "comment": "x # __import__('os').system('id')",
    "java-quote": 'x"); Runtime.getRuntime().exec("id"); ("',
    "java-unicode": "x\\u0022); Runtime.getRuntime().exec(\\u0022id\\u0022); (\\u0022",
    "java-comment": 'x */ Runtime.getRuntime().exec("id"); /* ',
    "controle": "x\x00\x1b\x7f",
    "cote-d-azur": "Provence-Alpes-Côte d'Azur",
    "backtick-sql": "x` STRING, `y",
}

# Characters that `flink-conf.yaml` cannot carry (see `etl.dag.codegen.conf_value`).
CONF_FORBIDDEN = re.compile(r"[\x00-\x1f\x7f#]")


# ── DAG builders ──────────────────────────────────────────────────────────────


def read(task_id="src", columns=("k", "v"), path="/data/in", connector=None, obj=None):
    return {
        "id": task_id,
        "type": "read",
        "dependency": [],
        "params": {
            "type": "file",
            "connector": connector or {"type": "local"},
            "structure": [{"name": column, "type": "str"} for column in columns],
            "object": obj or {"type": "csv", "header": True, "path": path},
        },
    }


def write(dependency, obj=None, connector=None):
    return {
        "id": "out",
        "type": "write",
        "dependency": [dependency],
        "params": {
            "type": "file",
            "connector": connector or {"type": "local"},
            "object": obj or {"type": "parquet", "path": "/data/out"},
        },
    }


def dag(*tasks):
    return {"id": "injection", "tasks": list(tasks)}


def one(task_type, params, columns=("k", "v"), task_id="t", dependency=("src",)):
    """read → <task> → write."""
    return dag(
        read(columns=columns),
        {
            "id": task_id,
            "type": task_type,
            "dependency": list(dependency),
            "params": params,
        },
        write(task_id),
    )


def filter_dag(params):
    return one("filter", params)


def sql_read(
    url="postgresql://db", db="base", user="u", password="${secret:s1}", table="t"
):
    return {
        "id": "src",
        "type": "read",
        "dependency": [],
        "params": {
            "type": "sql",
            "connector": {"type": "sql"},
            "structure": [{"name": "k", "type": "str"}],
            "object": {
                "type": "jdbc",
                "url": url,
                "port": "5432",
                "db": db,
                "schema_db": "public",
                "table": table,
                "user": user,
                "password": password,
            },
        },
    }


def join_dag(p):
    return dag(
        read("a", columns=("k", p)),
        read("b", columns=("k", p)),
        {
            "id": "j",
            "type": "join",
            "dependency": ["a", "b"],
            "params": {"join_type": "inner", "columns": [{"left": p, "right": "k"}]},
        },
        write("j"),
    )


def typed_one(task_type, params, structure, task_id="t"):
    """read (typed columns) → <task> → write: for the tasks that require a number."""
    source = read(columns=())
    source["params"]["structure"] = [
        {"name": name, "type": kind} for name, kind in structure.items()
    ]
    return dag(
        source,
        {"id": task_id, "type": task_type, "dependency": ["src"], "params": params},
        write(task_id),
    )


def pivot_dag(p):
    return typed_one(
        "pivot",
        {
            "index": ["k"],
            "pivot_column": p,
            "value_column": "v",
            "aggregation": "mean",
            "pivot_values": [p, "other"],
        },
        {"k": "str", p: "str", "v": "double"},
    )


def _refused(check, payload: str) -> bool:
    """True if the `check` door (`etl.dag.portable`) refuses the payload."""
    try:
        check(payload)
    except Exception:  # UnsafeValueError
        return True
    return False


@dataclass(frozen=True)
class Case:
    build: Callable[[str], dict]
    languages: Tuple[str, ...] = ALL
    # Always refused: the value becomes a variable name, a method name, or a
    # SQL identifier.
    rejected: bool = False
    # The value is also written in flink-conf.yaml.
    flink_conf: bool = False
    # Languages that do not emit this field: the payload must then be absent from the code.
    unused: Tuple[str, ...] = ()
    # Refusal depending on the payload (closed form that excludes only certain characters).
    rejects: Optional[Callable[[str], bool]] = None
    # Languages that refuse the field whatever the value (closed form specific to
    # the language: join type of Polars and DuckDB, one-character separator).
    refused_in: Tuple[str, ...] = ()


CASES: Dict[str, Case] = {
    "filter-value": Case(
        lambda p: filter_dag({"type": "equal", "left": "k", "right": p})
    ),
    "filter-column": Case(
        lambda p: filter_dag({"type": "equal", "left": p, "right": "x"})
    ),
    "filter-in": Case(
        lambda p: filter_dag({"type": "in", "left": "k", "right": ["a", p]})
    ),
    "filter-between": Case(
        lambda p: filter_dag({"type": "between", "left": "k", "right": ["a", p]})
    ),
    "filter-like": Case(
        lambda p: filter_dag({"type": "like", "left": "k", "right": p})
    ),
    "filter-non-nul": Case(lambda p: filter_dag({"type": "not_null", "left": p})),
    "filter-imbrique": Case(
        lambda p: filter_dag(
            {
                "type": "and",
                "conditions": [
                    {
                        "type": "or",
                        "conditions": [
                            {"type": "equal", "left": "k", "right": p},
                            {
                                "type": "not",
                                "condition": {"type": "less", "left": p, "right": p},
                            },
                        ],
                    },
                    {"type": "greater", "left": "v", "right": "1"},
                ],
            }
        )
    ),
    "rename": Case(
        lambda p: one("rename", {"old_name": p, "new_name": p + "_2"}, columns=("k", p))
    ),
    "suppression": Case(lambda p: one("drop", {"columns": [p]}, columns=("k", p))),
    "dedoublonnage": Case(
        lambda p: one("distinct", {"columns": [p]}, columns=("k", p))
    ),
    # Beam refuses sorting (FrameworkVisitor: "OrderBy not compatible").
    "tri": Case(
        lambda p: one(
            "order", {"columns": [{"name": p, "direction": "desc"}]}, columns=("k", p)
        ),
        languages=("pandas", "pyspark", "dask", "java", "flink") + EXPORTS,
    ),
    "join": Case(join_dag),
    "join-type": Case(
        lambda p: dag(
            read("a"),
            read("b"),
            {
                "id": "j",
                "type": "join",
                "dependency": ["a", "b"],
                "params": {"join_type": p, "columns": [{"left": "k", "right": "k"}]},
            },
            write("j"),
        ),
        unused=("flink",),
        # Polars and DuckDB: closed list (inner, left, right, outer, full).
        refused_in=EXPORTS,
    ),
    "agregation": Case(
        lambda p: one(
            "aggregation",
            {
                "group_columns": [p],
                "aggregations": [
                    {"type": "mean", "columns": [p]},
                    {"type": "count", "columns": [p]},
                ],
            },
            columns=(p, "v"),
        )
    ),
    "read-path": Case(lambda p: dag(read(path=p), write("src"))),
    "read-csv-options": Case(
        lambda p: dag(
            read(
                obj={
                    "type": "csv",
                    "header": True,
                    "path": "/in",
                    "separator": p,
                    "delimiter": p,
                }
            ),
            write("src"),
        ),
        # Polars: a ONE-character separator.
        refused_in=("polars",),
    ),
    "read-structure": Case(
        lambda p: dag(read(columns=("k", p)), write("src")), unused=("beam",)
    ),
    "write-csv": Case(
        lambda p: dag(
            read(),
            write(
                "src", obj={"type": "csv", "path": p, "separator": p, "delimiter": p}
            ),
        ),
        # Polars: a ONE-character separator.
        refused_in=("polars",),
    ),
    "write-partition": Case(
        lambda p: dag(
            read(),
            write(
                "src",
                obj={
                    "type": "parquet",
                    "path": "/o",
                    "mode": "append",
                    "partition_by": [p],
                },
            ),
        ),
        unused=("beam", "flink", "pandas", "dask") + EXPORTS,
    ),
    "connector-s3": Case(
        lambda p: dag(
            read(
                obj={"type": "parquet", "path": p},
                connector={
                    "type": "s3",
                    # The credentials are references with fixed names: a key (hence a payload) is
                    # refused there at validation, see
                    # `test_s3_credentials.py`.
                    "options": {
                        "bucket": p,
                        "access_key": "${AWS_ACCESS_KEY_ID}",
                        "secret_key": "${AWS_SECRET_ACCESS_KEY}",
                        # The endpoint comes from the bucket: only the reference goes through.
                        "endpoint": "${AWS_ENDPOINT_URL}",
                        "region_name": p,
                    },
                },
            ),
            write("src"),
        ),
        flink_conf=True,
    ),
    # Flink refuses to read on Azure (FrameworkVisitor): `conf_value` is tested separately there.
    "connector-azure": Case(
        lambda p: dag(
            read(
                connector={
                    "type": "azure",
                    # The token is no longer a free field (debt 34): only a reference goes through.
                    "options": {
                        "storage_name": p,
                        "container": p,
                        "sas_token": "${secret:s1}",
                    },
                }
            ),
            write("src"),
        ),
        languages=PYTHON + ("java",),
        # 2026-10-02 review (item 2): account and container have a closed form,
        # any payload is refused there.
        rejected=True,
    ),
    # Beam has no SQL connector (NotImplementedError, before as after).
    "connector-sql": Case(
        # The password is no longer a free field (debt 34): only a reference goes through.
        lambda p: dag(
            sql_read(url=p, db=p, user=p, password="${secret:s1}"), write("src")
        ),
        languages=("pandas", "pyspark", "dask", "java", "flink"),
        # 2026-10-02 review (item 2): the URL and the database have a closed form.
        rejected=True,
    ),
    # The only free field left in a SQL connector: the user, emitted inert.
    "connector-sql-user": Case(
        lambda p: dag(sql_read(user=p, password="${secret:s1}"), write("src")),
        # Dask + SQL is refused (2026-10-02 review, item 11).
        languages=("pandas", "pyspark", "java", "flink"),
    ),
    "model": Case(
        lambda p: one(
            "train_model",
            {
                "model": "random_forest",
                "test_size": 0.25,
                "predict_column": p,
                "features_column": [p, "v"],
                "number_trees": 10,
                "max_depth": 3,
            },
            columns=(p, "v"),
        ),
        languages=("pandas", "pyspark"),
    ),
    # ── Data preparation (2026-09-28) ──
    "selection": Case(lambda p: one("select", {"columns": [p, "k"]}, columns=("k", p))),
    "column-calculee": Case(
        lambda p: typed_one(
            "compute",
            {
                "column": p + "_2",
                "expression": {
                    "type": "divide",
                    "left": {"type": "column", "name": p},
                    "right": {"type": "literal", "value": 2.5},
                },
            },
            {"k": "str", p: "double"},
        )
    ),
    "conversion": Case(
        lambda p: one(
            "cast", {"columns": [{"name": p, "type": "int64"}]}, columns=("k", p)
        )
    ),
    "replacement-nulls": Case(
        lambda p: one("fill_null", {"values": {p: p}}, columns=("k", p))
    ),
    "suppression-nulls": Case(
        lambda p: one("drop_null", {"columns": [p], "how": "all"}, columns=("k", p))
    ),
    "pivot": Case(pivot_dag),
    "depivot": Case(
        lambda p: one(
            "unpivot",
            {
                "id_columns": ["k"],
                "value_columns": [p],
                "variable_column": p + "_var",
                "value_column": p + "_val",
            },
            columns=("k", p),
        )
    ),
    # Beam refuses windows (UnsupportedTaskError), Dask refuses `rank`.
    "fenetre-rank": Case(
        lambda p: one(
            "window",
            {
                "function": "rank",
                "partition_by": ["k"],
                "order_by": [{"name": p, "direction": "desc"}],
                "output": p + "_rank",
            },
            columns=("k", p),
        ),
        languages=("pandas", "pyspark", "java", "flink") + EXPORTS,
    ),
    "fenetre-total": Case(
        lambda p: typed_one(
            "window",
            {
                "function": "cumulative_sum",
                "partition_by": [p],
                "order_by": [{"name": "k"}],
                "column": "v",
                "output": p + "_total",
            },
            {"k": "str", p: "str", "v": "double"},
        ),
        languages=("pandas", "pyspark", "dask", "java", "flink") + EXPORTS,
    ),
    # Flink refuse l'explosion (UnsupportedTaskError).
    "explosion-column": Case(
        lambda p: one("explode", {"column": p, "separator": ","}, columns=("k", p)),
        languages=PYTHON + ("java",) + EXPORTS,
    ),
    # Spark and Java receive the separator as an escaped regular expression
    # (`literal_regex`): see `test_explode_separator_is_an_escaped_regex`.
    "explosion-separateur": Case(
        lambda p: one("explode", {"column": "k", "separator": p}),
        languages=("pandas", "dask", "beam") + EXPORTS,
    ),
    "text": Case(
        lambda p: one(
            "string",
            {"column": p, "operation": "trim", "output": p + "_net"},
            columns=("k", p),
        )
    ),
    "date": Case(
        lambda p: one(
            "date_part",
            {"column": p, "part": "quarter", "output": p + "_t"},
            columns=("k", p),
        )
    ),
    # Lot "functions" (2026-10-27).
    "dedoublonnage-ordonne": Case(
        lambda p: one(
            "deduplicate",
            {"keys": [p], "order_by": [{"name": "k", "direction": "desc"}]},
            columns=("k", p),
        ),
        languages=tuple(language for language in ALL if language != "beam"),
    ),
    "fenetre-decalage": Case(
        lambda p: one(
            "window",
            {
                "function": "lag",
                "partition_by": ["k"],
                "order_by": [{"name": "k"}],
                "column": p,
                "offset": 2,
                "output": p + "_before",
            },
            columns=("k", p),
        ),
        languages=("pandas", "pyspark", "java", "flink") + EXPORTS,
    ),
    "fenetre-glissante": Case(
        lambda p: typed_one(
            "window",
            {
                "function": "rolling_mean",
                "partition_by": [p],
                "order_by": [{"name": "k"}],
                "column": "v",
                "size": 3,
                "output": p + "_average",
            },
            {"k": "str", p: "str", "v": "double"},
        ),
        languages=("pandas", "pyspark", "java", "flink") + EXPORTS,
    ),
    "regex-column": Case(
        lambda p: one(
            "regex",
            {
                "column": p,
                "operation": "replace",
                "pattern": "a",
                "replacement": "b",
                "output": p + "_r",
            },
            columns=("k", p),
        )
    ),
    "regex-reason": Case(
        lambda p: one(
            "regex",
            {"column": "k", "operation": "extract", "pattern": p, "group": 0},
        ),
        rejects=lambda p: _refused(portable.check_portable_regex, p),
    ),
    "regex-replacement": Case(
        lambda p: one(
            "regex",
            {"column": "k", "operation": "replace", "pattern": "a", "replacement": p},
        ),
        rejects=lambda p: _refused(portable.check_literal_replacement, p),
    ),
    "read-date": Case(
        lambda p: one(
            "date_parse",
            {"column": p, "format": "DD/MM/YYYY", "output": p + "_iso"},
            columns=("k", p),
        )
    ),
    "discretisation": Case(
        lambda p: typed_one(
            "bin",
            {
                "column": "v",
                "edges": [0, 1.5, 10],
                "labels": [p, "other"],
                "output": p + "_slice",
            },
            {"k": "str", "v": "double"},
        )
    ),
    "task-id": Case(
        lambda p: dag(
            read(),
            {
                "id": p,
                "type": "filter",
                "dependency": ["src"],
                "params": {"type": "equal", "left": "k", "right": "x"},
            },
        ),
        rejected=True,
    ),
    "dependance": Case(
        lambda p: dag(
            read(),
            {
                "id": "f",
                "type": "filter",
                "dependency": [p],
                "params": {"type": "equal", "left": "k", "right": "x"},
            },
        ),
        rejected=True,
    ),
    "sort-direction": Case(
        lambda p: one("order", {"columns": [{"name": "k", "direction": p}]}),
        rejected=True,
    ),
    "table-sql": Case(lambda p: dag(sql_read(table=p), write("src")), rejected=True),
}


# ── Lot L07 (2026-10-10): connectors, formats, sources, checks ───────────────

FRAMES = ("pandas", "pyspark")
FINGERPRINT = "SHA256:" + "A" * 43
CONTROL = re.compile(r"[\x00-\x1f\x7f]")


def refused_by(check) -> Callable[[str], bool]:
    """True if the `codegen` door refuses the payload."""

    def predicate(payload: str) -> bool:
        try:
            check(payload)
        except Exception:  # UnsafeValueError, re.error
            return True
        return False

    return predicate


def sftp_connector(**options):
    return {
        "type": "sftp",
        "options": {
            "host": "sftp.example",
            "username": "graal",
            "password": "${secret:sftp-pass}",
            "host_key": FINGERPRINT,
            **options,
        },
    }


def hdfs_connector(**options):
    return {"type": "hdfs", "options": {"namenode": "nn.example", **options}}


def http_read(connector_options=None, **obj):
    return {
        "id": "src",
        "type": "read",
        "dependency": [],
        "params": {
            "type": "http",
            "connector": {
                "type": "http",
                "options": {
                    "base_url": "https://api.example",
                    **(connector_options or {}),
                },
            },
            "object": {"path": "/v1/items", **obj},
            "structure": [{"name": "k", "type": "str"}],
        },
    }


def iceberg_write(dependency, keys=None, table="t"):
    obj = {"type": "iceberg", "mode": "merge", "keys": keys or ["k"]}
    return {
        "id": "out",
        "type": "write",
        "dependency": [dependency],
        "params": {
            "type": "iceberg",
            "connector": {"type": "iceberg", "options": {"table": table}},
            "object": obj,
        },
    }


def cdc_read(**options):
    return {
        "id": "src",
        "type": "read",
        "dependency": [],
        "params": {
            "type": "cdc",
            "connector": {
                "type": "postgresql_cdc",
                "options": {
                    "url": "postgresql://db",
                    "db": "base",
                    "user": "u",
                    "password": "${secret:db-pass}",
                    "slot": "graal_slot",
                    "publication": "graal_pub",
                    "table": "public.t",
                    **options,
                },
            },
            "structure": [{"name": "k", "type": "str"}],
        },
    }


def expect_dag(check, columns=("k", "v")):
    return one("expect", {"checks": [check]}, columns=columns)


def _regex(payload):
    import re as regex

    regex.compile(payload)


L07_CASES: Dict[str, Case] = {
    "sftp-host": Case(
        lambda p: dag(read(connector=sftp_connector(host=p)), write("src")),
        languages=FRAMES,
        rejected=True,
    ),
    "sftp-fingerprint": Case(
        lambda p: dag(read(connector=sftp_connector(host_key=p)), write("src")),
        languages=FRAMES,
        rejected=True,
    ),
    "sftp-user": Case(
        lambda p: dag(read(connector=sftp_connector(username=p)), write("src")),
        languages=FRAMES,
        rejects=lambda p: bool(CONTROL.search(p)),
    ),
    "sftp-path": Case(
        lambda p: dag(read(path=p, connector=sftp_connector()), write("src")),
        languages=FRAMES,
        rejects=refused_by(codegen.check_remote_path),
    ),
    "sftp-write": Case(
        lambda p: dag(
            read(),
            write("src", obj={"type": "csv", "path": p}, connector=sftp_connector()),
        ),
        languages=FRAMES,
        rejects=refused_by(codegen.check_remote_path),
    ),
    "hdfs-namenode": Case(
        lambda p: dag(read(connector=hdfs_connector(namenode=p)), write("src")),
        languages=FRAMES,
        rejected=True,
    ),
    "hdfs-user": Case(
        lambda p: dag(read(connector=hdfs_connector(user=p)), write("src")),
        languages=FRAMES,
        rejected=True,
    ),
    "hdfs-path": Case(
        lambda p: dag(read(path=p, connector=hdfs_connector()), write("src")),
        languages=FRAMES,
        rejects=refused_by(codegen.check_remote_path),
    ),
    "sas7bdat-path": Case(
        lambda p: dag(read(obj={"type": "sas7bdat", "path": p}), write("src")),
        languages=FRAMES,
    ),
    "json-read": Case(
        lambda p: dag(read(obj={"type": "json", "path": p}), write("src")),
        languages=FRAMES,
    ),
    "json-write": Case(
        lambda p: dag(read(), write("src", obj={"type": "json", "path": p})),
        languages=FRAMES,
    ),
    "http-base-url": Case(
        lambda p: dag(http_read({"base_url": p}), write("src")),
        languages=FRAMES,
        rejected=True,
    ),
    "http-path": Case(
        lambda p: dag(http_read(path="/" + p), write("src")),
        languages=FRAMES,
        rejects=lambda p: refused_by(codegen.check_http_path)("/" + p),
    ),
    "http-params": Case(
        lambda p: dag(http_read(params={p: p}), write("src")),
        languages=FRAMES,
        rejects=lambda p: bool(CONTROL.search(p)),
    ),
    "http-records-path": Case(
        lambda p: dag(http_read(records_path=p), write("src")),
        languages=FRAMES,
        rejected=True,
    ),
    "http-pagination": Case(
        lambda p: dag(
            http_read(pagination={"type": "cursor", "param": p, "cursor_path": "next"}),
            write("src"),
        ),
        languages=FRAMES,
        rejects=lambda p: bool(CONTROL.search(p)),
    ),
    "http-header": Case(
        lambda p: dag(
            http_read(
                {"auth": {"type": "header", "header": p, "token": "${secret:t1}"}}
            ),
            write("src"),
        ),
        languages=FRAMES,
        rejected=True,
    ),
    "http-basic-user": Case(
        lambda p: dag(
            http_read(
                {"auth": {"type": "basic", "username": p, "password": "${secret:t1}"}}
            ),
            write("src"),
        ),
        languages=FRAMES,
        rejects=lambda p: bool(CONTROL.search(p)),
    ),
    "iceberg-table": Case(
        lambda p: dag(read(), iceberg_write("src", table=p)),
        languages=FRAMES,
        rejected=True,
    ),
    "iceberg-keys": Case(
        lambda p: dag(read(columns=("k", p)), iceberg_write("src", keys=[p])),
        languages=FRAMES,
    ),
    "cdc-slot": Case(
        lambda p: dag(cdc_read(slot=p), write("src")), languages=FRAMES, rejected=True
    ),
    "cdc-table": Case(
        lambda p: dag(cdc_read(table=p), write("src")), languages=FRAMES, rejected=True
    ),
    "cdc-user": Case(
        lambda p: dag(cdc_read(user=p), write("src")),
        languages=FRAMES,
        rejects=lambda p: bool(CONTROL.search(p)),
    ),
    "expect-column": Case(
        lambda p: expect_dag({"check": "not_null", "column": p}, columns=("k", p)),
        languages=FRAMES,
    ),
    "expect-unique": Case(
        lambda p: expect_dag(
            {"check": "unique", "columns": [p, "k"]}, columns=("k", p)
        ),
        languages=FRAMES,
    ),
    "expect-regex": Case(
        lambda p: expect_dag({"check": "regex", "column": "k", "pattern": p}),
        languages=FRAMES,
        rejects=refused_by(_regex),
    ),
    "expect-set": Case(
        lambda p: expect_dag({"check": "in_set", "column": "k", "values": [p, "x"]}),
        languages=FRAMES,
    ),
    "preview": Case(
        lambda p: one("preview", {"limit": 5}, columns=("k", p)),
        languages=FRAMES,
    ),
}
CASES.update(L07_CASES)


# ── Non-SQL managed data stores (ADR 0120, 2026-11-14): Neo4j, Qdrant, Milvus, OpenSearch ─
# Each new string: name (label, type, property, collection, index, field, column) →
# always refused (allowlist); filter value → inert (literal of the filter passed to the runtime
# module), except Milvus, which refuses what its expression cannot carry.

CONNECTION = "0e1d3c4b-5a69-4788-9a0b-1c2d3e4f5061"


def datastore_connector(kind, connection=CONNECTION):
    return {"type": kind, "options": {"connection": connection}}


def datastore_read(
    kind, obj, structure=(("k", "str"),), task_id="src", connection=CONNECTION
):
    params = {
        "type": kind,
        "connector": datastore_connector(kind, connection),
        "object": obj,
    }
    if structure is not None:
        params["structure"] = [{"name": n, "type": t} for n, t in structure]
    return {"id": task_id, "type": "read", "dependency": [], "params": params}


def datastore_write(kind, obj, dependency="src", connection=CONNECTION):
    return {
        "id": "out",
        "type": "write",
        "dependency": [dependency],
        "params": {
            "type": kind,
            "connector": datastore_connector(kind, connection),
            "object": obj,
        },
    }


def vector_read(columns=("k",), vector="emb"):
    """Typed Qdrant source: `columns` as text, `vector` as `vector`."""
    return datastore_read(
        "qdrant",
        {"collection": "source", "with_vectors": True, "vector_column": vector},
        structure=[(c, "str") for c in columns] + [(vector, "vector")],
    )


def filtered(kind, obj, condition):
    return dag(datastore_read(kind, {**obj, "filter": condition}), write("src"))


DATASTORE_CASES: Dict[str, Case] = {
    "neo4j-label": Case(
        lambda p: dag(datastore_read("neo4j", {"label": p}), write("src")),
        languages=FRAMES,
        rejected=True,
    ),
    "neo4j-base": Case(
        lambda p: dag(
            datastore_read("neo4j", {"label": "L", "database": p}), write("src")
        ),
        languages=FRAMES,
        rejected=True,
    ),
    "neo4j-proprietes": Case(
        lambda p: dag(
            datastore_read("neo4j", {"label": "L", "properties": [p]}), write("src")
        ),
        languages=FRAMES,
        rejected=True,
    ),
    "neo4j-relation": Case(
        lambda p: dag(
            datastore_read(
                "neo4j",
                {
                    "mode": "relationships",
                    "relationship": p,
                    "from_label": p,
                    "from_key": p,
                    "to_label": "B",
                    "to_key": "id",
                },
            ),
            write("src"),
        ),
        languages=FRAMES,
        rejected=True,
    ),
    "neo4j-write": Case(
        lambda p: dag(
            read(columns=("k", p)),
            datastore_write("neo4j", {"label": p, "key": p, "properties": ["k"]}),
        ),
        languages=FRAMES,
        rejected=True,
    ),
    "neo4j-write-relation": Case(
        lambda p: dag(
            read(columns=(p, "target")),
            datastore_write(
                "neo4j",
                {
                    "mode": "relationships",
                    "relationship": "R",
                    "from_label": "A",
                    "from_key": "id",
                    "to_label": "B",
                    "to_key": "id",
                    "source_column": p,
                },
            ),
        ),
        languages=FRAMES,
        rejected=True,
    ),
    "qdrant-collection": Case(
        lambda p: dag(datastore_read("qdrant", {"collection": p}), write("src")),
        languages=FRAMES,
        rejected=True,
    ),
    "qdrant-fields": Case(
        lambda p: dag(
            datastore_read("qdrant", {"collection": "c", "fields": [p]}), write("src")
        ),
        languages=FRAMES,
        rejected=True,
    ),
    "qdrant-filter-field": Case(
        lambda p: filtered(
            "qdrant", {"collection": "c"}, {"type": "equal", "left": p, "right": "x"}
        ),
        languages=FRAMES,
        rejected=True,
    ),
    "qdrant-filter-value": Case(
        lambda p: filtered(
            "qdrant",
            {"collection": "c"},
            {
                "type": "or",
                "conditions": [
                    {"type": "equal", "left": "k", "right": p},
                    {
                        "type": "not",
                        "condition": {"type": "in", "left": "k", "right": [p]},
                    },
                ],
            },
        ),
        languages=FRAMES,
    ),
    "qdrant-write": Case(
        lambda p: dag(
            vector_read(columns=(p,)),
            datastore_write(
                "qdrant",
                {
                    "collection": p,
                    "id_column": p,
                    "vector_column": "emb",
                    "dimension": 3,
                },
            ),
        ),
        languages=FRAMES,
        rejected=True,
    ),
    "milvus-collection": Case(
        lambda p: dag(datastore_read("milvus", {"collection": p}), write("src")),
        languages=FRAMES,
        rejected=True,
    ),
    "milvus-fields": Case(
        lambda p: dag(
            datastore_read("milvus", {"collection": "c", "output_fields": [p]}),
            write("src"),
        ),
        languages=FRAMES,
        rejected=True,
    ),
    "milvus-filter-value": Case(
        lambda p: filtered(
            "milvus",
            {"collection": "c"},
            {"type": "between", "left": "k", "right": [p, p]},
        ),
        languages=FRAMES,
        rejects=lambda p: bool(CONTROL.search(p)),
    ),
    "milvus-filter-like": Case(
        lambda p: filtered(
            "milvus", {"collection": "c"}, {"type": "like", "left": "k", "right": p}
        ),
        languages=FRAMES,
        rejects=lambda p: bool(CONTROL.search(p)) or "%" in p or "_" in p,
    ),
    "milvus-write": Case(
        lambda p: dag(
            vector_read(columns=(p,)),
            datastore_write(
                "milvus",
                {
                    "collection": p,
                    "id_column": p,
                    "vector_column": "emb",
                    "dimension": 3,
                },
            ),
        ),
        languages=FRAMES,
        rejected=True,
    ),
    "opensearch-index": Case(
        lambda p: dag(datastore_read("opensearch", {"index": p}), write("src")),
        languages=FRAMES,
        rejected=True,
    ),
    "opensearch-fields": Case(
        lambda p: dag(
            datastore_read("opensearch", {"index": "i", "fields": [p]}), write("src")
        ),
        languages=FRAMES,
        rejected=True,
    ),
    "opensearch-filter-value": Case(
        lambda p: filtered(
            "opensearch",
            {"index": "i"},
            {
                "type": "and",
                "conditions": [
                    {"type": "like", "left": "k", "right": p},
                    {"type": "in", "left": "k", "right": [p, "x"]},
                    {"type": "greater", "left": "n", "right": p},
                ],
            },
        ),
        languages=FRAMES,
    ),
    "opensearch-write": Case(
        lambda p: dag(
            read(columns=("k", p)),
            datastore_write("opensearch", {"index": p, "id_column": p}),
        ),
        languages=FRAMES,
        rejected=True,
    ),
}
CASES.update(DATASTORE_CASES)


def expect_rejection(case: Case, language: str, payload: str) -> bool:
    if case.rejected or language in case.refused_in:
        return True
    # DuckDB: the NUL character would truncate the query (`sql_ident`, `ansi_str`).
    if language == "duckdb" and "\x00" in payload and language not in case.unused:
        return True
    if case.rejects is not None and case.rejects(payload):
        return True
    return (
        language == "flink" and case.flink_conf and bool(CONF_FORBIDDEN.search(payload))
    )


# ── Calling the route ─────────────────────────────────────────────────────────


@pytest.fixture(scope="module")
def client() -> TestClient:
    app = FastAPI()
    app.include_router(router)
    return TestClient(app)


def post_code(client: TestClient, body: dict, language: str):
    return client.post(
        "/tasks/actions", json={"type": "code", "language": language, "dag": body}
    )


_BENIGN: Dict[Tuple[str, str], Dict[str, str]] = {}


def benign_files(client: TestClient, case_name: str, language: str) -> Dict[str, str]:
    key = (case_name, language)
    if key not in _BENIGN:
        response = post_code(client, CASES[case_name].build(BENIGN), language)
        assert response.status_code == 200, (case_name, language, response.text)
        _BENIGN[key] = unzip(response.content)
    return _BENIGN[key]


# Java and Flink sources produced, for the grouped javac analysis at the end of the module.
JAVA_SOURCES: Dict[str, str] = {}


PARAMS = [
    pytest.param(
        case_name, language, payload_name, id=f"{case_name}-{language}-{payload_name}"
    )
    for case_name, case in CASES.items()
    for language in case.languages
    for payload_name in PAYLOADS
]


@pytest.mark.parametrize("case_name, language, payload_name", PARAMS)
def test_payload_is_rejected_or_inert(client, case_name, language, payload_name):
    case = CASES[case_name]
    payload = PAYLOADS[payload_name]
    response = post_code(client, case.build(payload), language)

    if expect_rejection(case, language, payload):
        assert response.status_code == 422, response.text[:300]
        assert "refused" in json.dumps(response.json(), ensure_ascii=False)
        return

    assert response.status_code == 200, response.text[:300]
    files = unzip(response.content)
    benign = benign_files(client, case_name, language)
    assert sorted(files) == sorted(benign)
    code, benign_code = code_file(files), code_file(benign)

    emitted = language not in case.unused
    if language == "duckdb":
        # Same token sequence as harmless SQL; the payload stays a literal or an
        # identifier; the Python launcher keeps its shape.
        assert sql_shape(code) == sql_shape(benign_code)
        assert any(payload in value for value in sql_strings(code)) is emitted
        runner, benign_runner = files[RUNNER_FILE], benign[RUNNER_FILE]
        assert py_shape(runner) == py_shape(benign_runner)
        assert py_forbidden_calls(runner) == []
    elif language in PYTHON or language == "polars":
        # Same shape as the harmless code: the payload added no node.
        assert py_shape(code) == py_shape(benign_code)
        assert any(payload in value for value in py_strings(code)) is emitted
        assert py_forbidden_calls(code, allow_getattr=(language == "beam")) == []
    else:
        assert java_shape(code) == java_shape(benign_code)
        # A value can arrive in a SQL literal that is itself a Java literal (Flink):
        # apostrophes doubled (`sql_str`).
        doubled = payload.replace("'", "''")
        assert (
            any(payload in value or doubled in value for value in java_strings(code))
            is emitted
        )
        JAVA_SOURCES[f"{case_name}-{language}-{payload_name}"] = code
    if not emitted:
        assert code == benign_code

    # The other files of the archive do not carry the value, except the Flink
    # configuration, which carries the S3 keys: it then keeps the same number of lines.
    for name, content in files.items():
        if (
            name == RUNTIME_FILE
        ):  # runtime module: STATIC, never data from the DAG
            assert content == runtime_source()
            continue
        if name.endswith((".py", ".java", ".sql")):
            continue
        if name == "conf/flink-conf.yaml":
            assert len(content.splitlines()) == len(benign[name].splitlines())
            continue
        assert content == benign[name], name


def test_java_sources_parse_with_javac(tmp_path):
    """javac analyzes all the Java and Flink sources produced by the previous test."""
    if not JAVA_SOURCES:
        pytest.skip("no Java source collected (test run alone)")
    if not java_available():
        pytest.skip("no JDK: lexical analysis only (see codegen_checks)")
    results = javac_parse(JAVA_SOURCES, tmp_path)
    errors = {
        name: result["errors"] for name, result in results.items() if result["errors"]
    }
    assert errors == {}
    # No `exec`/`getRuntime` invocation in the javac tree: the `Runtime…` payloads
    # stayed inside literals.
    for name, result in results.items():
        assert " exec " not in result["shape"], name
        assert " getRuntime " not in result["shape"], name


# ── Targeted cases ────────────────────────────────────────────────────────────


def test_review_probe_no_longer_calls_system(client):
    """The exact probe of the review (CW-03): no more `system` call at all in PySpark."""
    probe = "x') ; __import__('os').system('id') ; ('"
    response = post_code(
        client, filter_dag({"type": "equal", "left": "k", "right": probe}), "pyspark"
    )
    assert response.status_code == 200
    code = code_file(unzip(response.content))
    assert py_forbidden_calls(code) == []
    assert probe in py_strings(code)


def test_colliding_task_ids_are_rejected(client):
    """`a-b` and `a_b` would both give `df_a_b`: explicit refusal."""
    body = dag(
        read("a-b"),
        {
            "id": "a_b",
            "type": "filter",
            "dependency": ["a-b"],
            "params": {"type": "equal", "left": "k", "right": "x"},
        },
    )
    response = post_code(client, body, "pandas")
    assert response.status_code == 422
    assert "colliding" in response.text


def test_console_ids_with_hyphen_are_accepted(client):
    """The console's ids (`readS3-2`) stay accepted, as `df_readS3_2`."""
    body = dag(
        read("readS3-2"),
        {
            "id": "filter-3",
            "type": "filter",
            "dependency": ["readS3-2"],
            "params": {"type": "equal", "left": "k", "right": "x"},
        },
        write("filter-3"),
    )
    response = post_code(client, body, "pyspark")
    assert response.status_code == 200
    code = code_file(unzip(response.content))
    assert "df_filter_3 = df_readS3_2.filter(" in code


def test_flink_conf_rejects_newline_in_azure_key():
    """`conf_value` on the Azure side (the route refuses Flink + Azure before emission).

    Debt 34: the SAS token is no longer a free field: a literal value (here a configuration
    injection) is refused by the model, and Flink + Azure is no longer emitted at all.
    """
    from pydantic import ValidationError

    from etl.dag.codegen import UnsafeValueError
    from etl.dag.schemas.enums import LanguageType
    from tests.unit.dag.codegen_checks import generate

    body = dag(
        read(
            connector={
                "type": "azure",
                "options": {
                    "storage_name": "acct",
                    "container": "container",
                    "sas_token": "sv=1\nenv.java.opts: -javaagent:/x.jar",
                },
            }
        ),
        write("src"),
    )
    with pytest.raises(ValidationError) as refused:
        generate(body, LanguageType.FLINK)
    # Refused by the model, on the field: the HTTP response does not copy the input (REDACTED_FIELDS).
    assert any("sas_token" in error["loc"] for error in refused.value.errors())
    body["tasks"][0]["params"]["connector"]["options"]["sas_token"] = "${secret:s1}"
    # An injected configuration key (":"): refused by the model itself since 2026-10-02.
    body["tasks"][0]["params"]["connector"]["options"]["container"] = "c:x"
    with pytest.raises(ValidationError, match="Azure container"):
        generate(body, LanguageType.FLINK)
    body["tasks"][0]["params"]["connector"]["options"]["container"] = "container"
    with pytest.raises(UnsafeValueError, match="not available in Flink"):
        generate(body, LanguageType.FLINK)


def test_raw_string_condition_is_a_422(client):
    """A "string" condition was emitted by no visitor (500 then 400): 422."""
    body = filter_dag(
        {
            "type": "and",
            "conditions": ["k == 1", {"type": "equal", "left": "k", "right": "1"}],
        }
    )
    assert post_code(client, body, "pandas").status_code == 422


def test_between_needs_two_bounds(client):
    body = filter_dag({"type": "between", "left": "k", "right": ["1"]})
    assert post_code(client, body, "pandas").status_code == 422


def test_deprecated_code_route_maps_unsafe_values_to_422(client):
    """The deprecated route `/code?language=` shares the generator: same 422 refusal."""
    body = CASES["connector-s3"].build("key\nenv.java.opts: -javaagent:/tmp/x.jar")
    response = client.post("/code", params={"language": "flink"}, json=body)
    assert response.status_code == 422
    assert "flink-conf.yaml" in response.text


@pytest.mark.parametrize("language", ["pyspark", "java"])
@pytest.mark.parametrize("payload_name", list(PAYLOADS))
def test_explode_separator_is_an_escaped_regex(client, language, payload_name):
    """Spark `split` takes a regular expression: the separator arrives there escaped,
    and the code keeps the shape of the harmless code."""
    from etl.dag.codegen import literal_regex

    payload = PAYLOADS[payload_name]
    build = CASES["explosion-separateur"].build
    response = post_code(client, build(payload), language)
    assert response.status_code == 200, response.text[:300]
    code = code_file(unzip(response.content))
    benign = code_file(unzip(post_code(client, build(BENIGN), language).content))
    if language == "pyspark":
        assert py_shape(code) == py_shape(benign)
        assert literal_regex(payload) in py_strings(code)
        assert py_forbidden_calls(code) == []
    else:
        assert java_shape(code) == java_shape(benign)
        assert literal_regex(payload) in java_strings(code)
