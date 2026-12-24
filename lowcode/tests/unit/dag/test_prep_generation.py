# SPDX-License-Identifier: Apache-2.0
"""Preparation tasks (2026-09-28): generation in the six languages, inferred schema,
explicit refusals, and refusal of inconsistent DAGs.

- `test_code_is_generated_or_refused_by_name`: for each case × language, either code
  that parses (`ast.parse` in Python, lexical analyzer then javac in Java), or an
  `UnsupportedTaskError` that names the task and the language, at verification AND at
  generation. Never approximate code.
- `test_schema_is_inferred`: the output schema of each task, which lets the next
  one check itself.
- `test_frameworks_exclude_exactly_the_refusals`: with no language requested, verification
  returns the list of frameworks that can carry the DAG.
- `test_incoherent_dag_is_refused` / `test_invalid_params_are_rejected`: a missing
  column, an incompatible type, an out-of-bounds parameter → 400 or 422 saying why.
"""

import copy
import json
import re

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from etl.dag import service
from etl.dag.codegen import (
    UnsafeValueError,
    java_literal,
    java_number,
    literal_regex,
    sql_str,
)
from etl.dag.router import router
from etl.dag.schemas.dag import Dag
from tests.unit.dag import prep_cases
from tests.unit.dag.codegen_checks import (
    code_file,
    java_available,
    java_tokens,
    javac_parse,
    py_forbidden_calls,
    py_strings,
    sql_strings,
    sql_tokens,
    unzip,
)

PYTHON = ("pandas", "pyspark", "dask", "beam", "polars")


@pytest.fixture(scope="module")
def client() -> TestClient:
    app = FastAPI()
    app.include_router(router)
    return TestClient(app)


def dag_for(name: str, language: str = "pandas") -> dict:
    # Flink does not write a CSV header (existing FrameworkVisitor refusal).
    return prep_cases.CASES[name].dag(
        "/data/input", "/data/output", language != "flink"
    )


def post(client, action: str, dag: dict, language=None):
    body = {"type": action, "dag": dag}
    if language:
        body["language"] = language
    return client.post("/tasks/actions", json=body)


JAVA_SOURCES = {}

GENERATION = [
    pytest.param(name, language, id=f"{name}-{language}")
    for name in prep_cases.CASES
    for language in prep_cases.LANGUAGES
]


@pytest.mark.parametrize("name, language", GENERATION)
def test_code_is_generated_or_refused_by_name(client, name, language):
    dag = dag_for(name, language)
    verify = post(client, "verify", dag, language)
    code = post(client, "code", dag, language)

    steps = [task for task in dag["tasks"] if task["type"] not in ("read", "write")]
    if (name, language) in prep_cases.REFUSED:
        for response in (verify, code):
            assert response.status_code == 400, response.text[:300]
            detail = response.json()["detail"]
            assert detail.startswith("UnsupportedTaskError"), detail
            assert language in detail, detail
            assert any(
                f"task '{task['type']}' ({task['id']})" in detail for task in steps
            )
        return

    assert verify.status_code == 200, verify.text[:300]
    assert code.status_code == 200, code.text[:300]
    source = code_file(unzip(code.content))
    if language in PYTHON:
        assert py_forbidden_calls(source, allow_getattr=(language == "beam")) == []
        # Each column name cited by the task is a literal, not code.
        literals = " ".join(py_strings(source))
        cited = re.findall(r'"(?:name|column|output)": "([^"]+)"', json.dumps(steps))
        for column in cited:
            assert column in literals, column
    elif language == "duckdb":
        # SQL script: it splits into tokens, each cited column is an identifier
        # or a literal, never SQL.
        sql_tokens(source)
        quoted = sql_strings(source)
        cited = re.findall(r'"(?:name|column|output)": "([^"]+)"', json.dumps(steps))
        for column in cited:
            assert column in quoted, column
    else:
        java_tokens(source)
        JAVA_SOURCES[f"{name}-{language}"] = source


def test_prep_java_sources_parse_with_javac(tmp_path):
    """javac analyzes the Java and Flink sources of the previous test (if a JDK is there)."""
    if not JAVA_SOURCES:
        pytest.skip("no Java source collected (test run alone)")
    if not java_available():
        pytest.skip("no JDK: lexical analysis only")
    results = javac_parse(JAVA_SOURCES, tmp_path)
    assert {n: r["errors"] for n, r in results.items() if r["errors"]} == {}


@pytest.mark.parametrize("name", list(prep_cases.CASES))
def test_schema_is_inferred(name):
    dag = Dag.model_validate(dag_for(name))
    schemas = service.verify_schema(dag)
    last = dag_for(name)["tasks"][-2]["id"]
    assert [(c["name"], c["type"]) for c in schemas[last]] == prep_cases.CASES[
        name
    ].schema
    # The write inherits the schema: the next chain is checked.
    assert schemas["out"] == schemas[last]


@pytest.mark.parametrize("name", list(prep_cases.CASES))
def test_frameworks_exclude_exactly_the_refusals(client, name):
    response = post(client, "verify", dag_for(name, "flink"))
    assert response.status_code == 200, response.text[:300]
    _, frameworks = response.json()
    refused = {language for case, language in prep_cases.REFUSED if case == name}
    assert set(frameworks) == set(prep_cases.LANGUAGES) - refused


# ── Inconsistent DAGs ─────────────────────────────────────────────────────────


def one(task_type: str, params: dict, structure=None) -> dict:
    tasks = [
        prep_cases.read("src", "/data/input", structure),
        prep_cases.step("t", task_type, "src", params),
    ]
    return {"id": "incoherent", "tasks": tasks + [prep_cases.write("out", "t", "/o")]}


INCOHERENT = {
    "select-absent": (one("select", {"columns": ["region", "absent"]}), "absent"),
    "union-columns": (
        {
            "id": "u",
            "tasks": [
                prep_cases.read("a", "/a"),
                prep_cases.read("b", "/b", [{"name": "region", "type": "str"}]),
                prep_cases.step("t", "union", ["a", "b"], {}),
            ],
        },
        "same column names",
    ),
    "union-types": (
        {
            "id": "u",
            "tasks": [
                prep_cases.read("a", "/a", [{"name": "x", "type": "str"}]),
                prep_cases.read("b", "/b", [{"name": "x", "type": "double"}]),
                prep_cases.step("t", "union", ["a", "b"], {}),
            ],
        },
        "column 'x' is str",
    ),
    "compute-on-text": (
        one(
            "compute",
            {
                "column": "y",
                "expression": {
                    "type": "add",
                    "left": {"type": "column", "name": "region"},
                    "right": {"type": "literal", "value": 1},
                },
            },
        ),
        "needs numbers",
    ),
    "compute-column-absent": (
        one("compute", {"column": "y", "expression": {"type": "column", "name": "zz"}}),
        "zz",
    ),
    "conversion-absent": (
        one("cast", {"columns": [{"name": "zz", "type": "str"}]}),
        "zz",
    ),
    "replacement-type": (
        one("fill_null", {"values": {"price": "zero"}}),
        "does not fit",
    ),
    "suppression-absent": (one("drop_null", {"columns": ["zz"]}), "zz"),
    "pivot-on-number": (
        one(
            "pivot",
            {
                "index": ["region"],
                "pivot_column": "price",
                "value_column": "qty",
                "pivot_values": ["1"],
            },
        ),
        "must be text",
    ),
    "pivot-sum-of-text": (
        one(
            "pivot",
            {
                "index": ["region"],
                "pivot_column": "product",
                "value_column": "city",
                "pivot_values": ["apple"],
            },
        ),
        "needs numbers",
    ),
    "depivot-types": (
        one("unpivot", {"id_columns": ["region"], "value_columns": ["city", "price"]}),
        "share one type",
    ),
    "fenetre-total-text": (
        one(
            "window",
            {
                "function": "cumulative_sum",
                "order_by": [{"name": "period"}],
                "column": "city",
                "output": "c",
            },
        ),
        "needs numbers",
    ),
    "fenetre-tri-absent": (
        one(
            "window", {"function": "rank", "order_by": [{"name": "zz"}], "output": "r"}
        ),
        "zz",
    ),
    "explosion-number": (
        one("explode", {"column": "price", "separator": ","}),
        "needs text",
    ),
    "text-on-number": (
        one("string", {"column": "price", "operation": "upper"}),
        "needs text",
    ),
    "date-on-number": (
        one("date_part", {"column": "price", "part": "year", "output": "a"}),
        "ISO date",
    ),
    # Lot "functions" (2026-10-27)
    "dedoublonnage-key-absent": (
        one("deduplicate", {"keys": ["zz"], "order_by": [{"name": "period"}]}),
        "zz",
    ),
    "dedoublonnage-order-absent": (
        one("deduplicate", {"keys": ["city"], "order_by": [{"name": "zz"}]}),
        "zz",
    ),
    "rolling-on-text": (
        one(
            "window",
            {
                "function": "rolling_mean",
                "order_by": [{"name": "period"}],
                "column": "city",
                "size": 3,
                "output": "m",
            },
        ),
        "needs numbers",
    ),
    "decalage-column-absent": (
        one(
            "window",
            {
                "function": "lag",
                "order_by": [{"name": "period"}],
                "column": "zz",
                "output": "p",
            },
        ),
        "zz",
    ),
    "regex-on-number": (
        one(
            "regex",
            {"column": "price", "operation": "replace", "pattern": "1", "output": "p"},
        ),
        "needs text",
    ),
    "read-date-on-number": (
        one("date_parse", {"column": "price", "format": "DD/MM/YYYY"}),
        "needs text",
    ),
    "binning-on-text": (
        one(
            "bin",
            {"column": "city", "edges": [0, 1], "labels": ["a"], "output": "b"},
        ),
        "needs numbers",
    ),
}


@pytest.mark.parametrize("name", list(INCOHERENT))
def test_incoherent_dag_is_refused(client, name):
    dag, message = INCOHERENT[name]
    response = post(client, "verify", dag, "pandas")
    assert response.status_code == 400, response.text[:300]
    assert message in response.json()["detail"], response.json()


INVALID = {
    "limit-negative": one("limit", {"n": -1}),
    "echantillon-nul": one("sample", {"fraction": 0}),
    "sample-too": one("sample", {"fraction": 1.5}),
    "separateur-empty": one("explode", {"column": "tags", "separator": ""}),
    "selection-empty": one("select", {"columns": []}),
    "selection-duplicate": one("select", {"columns": ["region", "region"]}),
    "sort-direction": one(
        "window",
        {
            "function": "rank",
            "order_by": [{"name": "period", "direction": "x"}],
            "output": "r",
        },
    ),
    "total-without-column": one(
        "window",
        {"function": "cumulative_sum", "order_by": [{"name": "period"}], "output": "c"},
    ),
    "rank-with-column": one(
        "window",
        {
            "function": "rank",
            "order_by": [{"name": "period"}],
            "column": "price",
            "output": "r",
        },
    ),
    "pivot-value-index": one(
        "pivot",
        {
            "index": ["region"],
            "pivot_column": "product",
            "value_column": "qty",
            "pivot_values": ["region"],
        },
    ),
    "depivot-names": one(
        "unpivot",
        {"value_columns": ["qty"], "variable_column": "v", "value_column": "v"},
    ),
    "type-unknown": one("cast", {"columns": [{"name": "price", "type": "decimal"}]}),
    "literal-text": one(
        "compute", {"column": "y", "expression": {"type": "literal", "value": "1"}}
    ),
    "literal-boolean": one(
        "compute", {"column": "y", "expression": {"type": "literal", "value": True}}
    ),
    # Lot "functions" (2026-10-27)
    "deduplicate-without-key": one(
        "deduplicate", {"keys": [], "order_by": [{"name": "period"}]}
    ),
    "deduplicate-without-order": one("deduplicate", {"keys": ["city"], "order_by": []}),
    "deduplicate-key-in-order": one(
        "deduplicate", {"keys": ["city"], "order_by": [{"name": "city"}]}
    ),
    "rolling-without-size": one(
        "window",
        {
            "function": "rolling_sum",
            "order_by": [{"name": "period"}],
            "column": "price",
            "output": "s",
        },
    ),
    "rolling-too-large": one(
        "window",
        {
            "function": "rolling_sum",
            "order_by": [{"name": "period"}],
            "column": "price",
            "size": 1001,
            "output": "s",
        },
    ),
    "shift-without-column": one(
        "window", {"function": "lead", "order_by": [{"name": "period"}], "output": "s"}
    ),
    "rank-with-size": one(
        "window",
        {"function": "rank", "order_by": [{"name": "period"}], "size": 2, "output": "r"},
    ),
    "regex-lookahead": one(
        "regex", {"column": "ref", "operation": "extract", "pattern": "a(?=b)"}
    ),
    "regex-mot-unicode": one(
        "regex", {"column": "ref", "operation": "extract", "pattern": "(\\w+)"}
    ),
    "regex-reference-arriere": one(
        "regex", {"column": "ref", "operation": "extract", "pattern": "(a)\\1"}
    ),
    "regex-possessif": one(
        "regex", {"column": "ref", "operation": "extract", "pattern": "(a++)"}
    ),
    "regex-class-imbriquee": one(
        "regex", {"column": "ref", "operation": "extract", "pattern": "([a[b]])"}
    ),
    "regex-group-absent": one(
        "regex",
        {"column": "ref", "operation": "extract", "pattern": "(a)", "group": 2},
    ),
    "regex-replacement-group": one(
        "regex",
        {
            "column": "ref",
            "operation": "replace",
            "pattern": "(a)",
            "replacement": "$1",
        },
    ),
    "regex-invalid": one(
        "regex", {"column": "ref", "operation": "extract", "pattern": "(a"}
    ),
    "date-format-unknown": one(
        "date_parse", {"column": "date_fr", "format": "%d/%m/%Y"}
    ),
    "discretisation-non-croissante": one(
        "bin", {"column": "price", "edges": [2, 1], "labels": ["a"], "output": "b"}
    ),
    "discretisation-labels": one(
        "bin",
        {"column": "price", "edges": [0, 1, 2], "labels": ["a"], "output": "b"},
    ),
    "binning-bound-text": one(
        "bin", {"column": "price", "edges": [0, "1"], "labels": ["a"], "output": "b"}
    ),
    "union-one-input": {
        "id": "u",
        "tasks": [
            prep_cases.read("a", "/a"),
            prep_cases.step("t", "union", ["a"], {}),
        ],
    },
    "two-inputs": {
        "id": "u",
        "tasks": [
            prep_cases.read("a", "/a"),
            prep_cases.read("b", "/b"),
            prep_cases.step("t", "select", ["a", "b"], {"columns": ["region"]}),
        ],
    },
}


def deep_expression(depth: int) -> dict:
    expression = {"type": "column", "name": "price"}
    for _ in range(depth):
        expression = {
            "type": "add",
            "left": expression,
            "right": {"type": "literal", "value": 1},
        }
    return expression


INVALID["expression-too-large"] = one(
    "compute", {"column": "y", "expression": deep_expression(40)}
)


@pytest.mark.parametrize("name", list(INVALID))
def test_invalid_params_are_rejected(client, name):
    response = post(client, "code", INVALID[name], "pandas")
    assert response.status_code == 422, response.text[:300]


def test_expression_of_32_operations_is_accepted(client):
    response = post(
        client,
        "code",
        one("compute", {"column": "y", "expression": deep_expression(31)}),
        "pandas",
    )
    assert response.status_code == 200, response.text[:300]


def test_rank_refused_for_dask_but_row_number_accepted(client):
    base = dag_for("window-rank")
    assert (
        "UnsupportedTaskError" in post(client, "verify", base, "dask").json()["detail"]
    )
    other = copy.deepcopy(base)
    other["tasks"][1]["params"]["function"] = "row_number"
    assert post(client, "verify", other, "dask").status_code == 200


# ── Doors added to codegen.py ─────────────────────────────────────────────────


@pytest.mark.parametrize(
    "value, expected",
    [(0, "0"), (-7, "-7"), (2**31, "2147483648L"), (1.5, "1.5"), (1e20, "1e+20")],
)
def test_java_number(value, expected):
    assert java_number(value) == expected


@pytest.mark.parametrize("value", [True, "1", float("inf"), float("nan"), 2**64, None])
def test_java_number_refuses(value):
    with pytest.raises(UnsafeValueError):
        java_number(value)


def test_java_literal():
    assert java_literal(True) == "true"
    assert java_literal(3) == "3"
    assert java_literal('a"b') == '"a\\"b"'


def test_sql_str_doubles_apostrophes():
    assert sql_str("Côte d'Azur") == "'Côte d''Azur'"
    assert sql_str("\\") == "'\\'"


@pytest.mark.parametrize(
    "separator",
    ["|", ".", ",", "\\", "\\E", "[a-z]", "$^", "(?i)", " ", "é", "a|b", "\t"],
)
def test_literal_regex_matches_only_itself(separator):
    pattern = literal_regex(separator)
    assert re.fullmatch(pattern, separator)
    assert re.split(pattern, f"x{separator}y") == ["x", "y"]


@pytest.mark.parametrize("language", prep_cases.LANGUAGES)
def test_distinct_without_columns(client, language):
    """`distinct` without columns (all): checked and generated in the six languages."""
    body = one("distinct", {})
    body["tasks"][0]["params"]["object"]["header"] = language != "flink"
    body["tasks"][-1]["params"]["object"]["header"] = language != "flink"
    assert post(client, "verify", body, language).status_code == 200
    response = post(client, "code", body, language)
    assert response.status_code == 200, response.text[:300]
    assert "PARTITION BY  " not in code_file(unzip(response.content))
