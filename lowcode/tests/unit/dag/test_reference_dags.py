# SPDX-License-Identifier: Apache-2.0
"""Every reference DAG of the repository produces code that parses, in the six languages.

Workstream C2 (b), 2026-09-27 review: "`ast.parse` of each reference DAG, "Côte d'Azur"
case included". The references are:

- the 24 DAGs of `tests/e2e/resources/dags/` (the e2e tests are not run here, see
  `tests/e2e/conftest.py`; their DAGs, though, are replayed);
- the unit fixtures of `test_valid_dags.py`;
- the example of `query.bash`;
- the seeded DAG of the demo (`dev/seed/graal_seed/steps.py`, `flow_demo`), converted
  as the console does it, then completed with the nodes that act 3 adds and with a
  "Provence-Alpes-Côte d'Azur" filter.

For each (DAG, language) pair: either code, which must parse (`ast.parse` in
Python, lexical analyzer and javac in Java) with no forbidden call; or a refusal
**known and explicit** below; never broken code.
"""

import ast
import importlib.util
import json
import re
import sys
from pathlib import Path
from typing import Dict, List

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from etl.dag.router import router
from etl.dag.schemas.enums import LanguageType
from tests.unit.dag import test_valid_dags
from tests.unit.dag.codegen_checks import (
    code_file,
    generate,
    java_available,
    java_tokens,
    javac_parse,
    py_forbidden_calls,
    py_strings,
    sql_strings,
    sql_tokens,
    unzip,
)

LOWCODE = Path(__file__).resolve().parents[3]
REPO = LOWCODE.parent
E2E_DAGS = LOWCODE / "tests" / "e2e" / "resources" / "dags"
SEED = REPO / "dev" / "seed" / "graal_seed" / "steps.py"
PACA = "Provence-Alpes-Côte d'Azur"

# Known refusals, before as after this workstream: the visitor does not implement the task.
NOT_IMPLEMENTED = {
    (dag, language)
    for dag in ("model_save_load", "predict_model", "train_model")
    for language in ("java", "dask", "beam", "flink")
} | {("sql_con", "beam"), ("sql_connector_no_write", "beam")}

# Refused since debt 34 (2026-10-02): the Flink configuration does not read the environment,
# the SAS token would be written there in clear text.
REFUSED = {
    ("azure_con", "flink"): "not available in Flink",
    # 2026-10-02 review (11): the password would stay in the URI of the Dask graph.
    ("sql_con", "dask"): "not available in Dask",
    ("sql_connector_no_write", "dask"): "not available in Dask",
}


# ── The reference DAGs ────────────────────────────────────────────────────────


def e2e_dags() -> Dict[str, dict]:
    return {
        path.stem: json.loads(path.read_text())
        for path in sorted(E2E_DAGS.glob("*.json"))
    }


def unit_fixtures() -> Dict[str, dict]:
    return {
        name: getattr(test_valid_dags, name)().model_dump(mode="json")
        for name in sorted(dir(test_valid_dags))
        if name.endswith("_dag")
    }


def query_bash_request() -> dict:
    text = (LOWCODE / "query.bash").read_text()
    return json.loads(text.split("<<'JSON'\n", 1)[1].split("\nJSON\n", 1)[0])


def seed_flow() -> dict:
    """`flow_demo` read from the seed itself: the test follows the seed if it changes."""
    if not SEED.exists():
        pytest.skip(f"seed missing: {SEED}")
    module = ast.parse(SEED.read_text())
    # `flow_demo` relies on `engine_structure` (and its `_ENGINE_TYPE` table) and on the schemas
    # of the `data` module (`d`) since e581446c: these three definitions are taken, not the whole
    # module (its relative imports pull in the API, Keycloak and storage).
    wanted = {"flow_demo", "engine_structure", "_ENGINE_TYPE"}
    body = [
        node
        for node in module.body
        if (isinstance(node, ast.FunctionDef) and node.name in wanted)
        or (
            isinstance(node, ast.Assign)
            and any(isinstance(t, ast.Name) and t.id in wanted for t in node.targets)
        )
    ]
    data_path = SEED.parent / "data.py"
    spec = importlib.util.spec_from_file_location("graal_seed_data", data_path)
    dataset = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = dataset  # @dataclass rereads its module in sys.modules
    spec.loader.exec_module(dataset)
    namespace: dict = {"d": dataset}
    exec(
        compile(ast.Module(body=body, type_ignores=[]), str(SEED), "exec"),
        namespace,
    )
    return namespace["flow_demo"]("energie-demo")


# ── Canvas → DAG conversion, port of the console ──────────────────────────────
# Minimal port of `toDag` (`web/apps/console/src/features/editor/dag.ts`), for the
# nodes of the demo path. One INTENDED difference: the aggregation carries the engine's tag
# (`aggregation`) and not `agg`, which the console sends by mistake (CW-02, outside this lot).

S3_CREDENTIALS = {
    "access_key": "${AWS_ACCESS_KEY_ID}",
    "secret_key": "${AWS_SECRET_ACCESS_KEY}",
    "endpoint": "${AWS_ENDPOINT_URL}",
}
RELATIONAL = [
    (r"^(.+?)\s+is\s+not\s+null$", "not_null"),
    (r"^(.+?)\s+in\s*\((.+)\)$", "in"),
    (r"^(.+?)\s+like\s+(.+)$", "like"),
    (r"^(.+?)\s*>=\s*(.+)$", "greater_or_equal"),
    (r"^(.+?)\s*<=\s*(.+)$", "less_or_equal"),
    (r"^(.+?)\s*!=\s*(.+)$", "not_equal"),
    (r"^(.+?)\s*==?\s*(.+)$", "equal"),
    (r"^(.+?)\s*>\s*(.+)$", "greater"),
    (r"^(.+?)\s*<\s*(.+)$", "less"),
]


def split_list(value: str) -> List[str]:
    return [item.strip() for item in (value or "").split(",") if item.strip()]


def unquote(value: str) -> str:
    return re.sub(r"^(['\"])(.*)\1$", r"\2", value.strip())


def parse_condition(condition: str) -> dict:
    conditions = []
    for clause in re.split(r"\s+and\s+", condition, flags=re.IGNORECASE):
        for pattern, kind in RELATIONAL:
            match = re.match(pattern, clause.strip(), flags=re.IGNORECASE)
            if match:
                left = unquote(match.group(1))
                if kind == "not_null":
                    conditions.append({"type": kind, "left": left})
                elif kind == "in":
                    conditions.append(
                        {
                            "type": kind,
                            "left": left,
                            "right": [unquote(v) for v in split_list(match.group(2))],
                        }
                    )
                else:
                    conditions.append(
                        {"type": kind, "left": left, "right": unquote(match.group(2))}
                    )
                break
        else:
            raise AssertionError(f"condition non reconnue : {clause}")
    return (
        conditions[0]
        if len(conditions) == 1
        else {"type": "and", "conditions": conditions}
    )


def file_params(path: str, obj: dict) -> dict:
    match = re.match(r"^s3a?://([^/]+)/(.+)$", path.strip())
    assert match, path
    return {
        "type": "file",
        "connector": {
            "type": "s3",
            "options": {"bucket": match.group(1), **S3_CREDENTIALS},
        },
        "object": {**obj, "path": match.group(2)},
    }


def flow_to_dag(name: str, flow: dict) -> dict:
    inputs = {
        node["id"]: [
            edge["source"] for edge in flow["edges"] if edge["target"] == node["id"]
        ]
        for node in flow["nodes"]
    }
    order, done = [], set()
    while len(order) < len(flow["nodes"]):
        for node in flow["nodes"]:
            if node["id"] not in done and all(i in done for i in inputs[node["id"]]):
                order.append(node)
                done.add(node["id"])
    tasks = []
    for node in order:
        params, kind = node["params"], node["type"]
        if kind == "readS3":
            fmt = (
                "parquet" if params.get("format", "csv").lower() == "parquet" else "csv"
            )
            obj = (
                {"type": "csv", "header": True} if fmt == "csv" else {"type": "parquet"}
            )
            task = {
                "type": "read",
                "dependency": [],
                "params": file_params(params["path"], obj),
            }
        elif kind == "filter":
            task = {"type": "filter", "params": parse_condition(params["condition"])}
        elif kind == "join":
            columns = []
            for pair in split_list(params["on"]):
                left, _, right = (part.strip() for part in pair.partition("="))
                columns.append({"left": left, "right": right or left})
            task = {
                "type": "join",
                "params": {"join_type": params.get("how", "inner"), "columns": columns},
            }
        elif kind == "aggregate":
            aggregations = []
            for item in re.split(r",(?![^(]*\))", params["aggregations"]):
                match = re.match(r"^(\w+)\s*\(\s*([^)]+?)\s*\)$", item.strip())
                aggregations.append(
                    {"type": match.group(1), "columns": split_list(match.group(2))}
                )
            task = {
                "type": "aggregation",
                "params": {
                    "group_columns": split_list(params["groupBy"]),
                    "aggregations": aggregations,
                },
            }
        elif kind == "writeParquet":
            obj = {"type": "parquet", "mode": params.get("mode", "overwrite")}
            if params.get("partitionBy"):
                obj["partition_by"] = split_list(params["partitionBy"])
            task = {"type": "write", "params": file_params(params["path"], obj)}
        else:
            raise AssertionError(f"node not ported: {kind}")
        if kind != "readS3":
            task["dependency"] = inputs[node["id"]]
        tasks.append({"id": node["id"], **task})
    return {"id": name, "tasks": tasks}


ECO2MIX = [
    {"name": "code_insee_region", "type": "str"},
    {"name": "libelle_region", "type": "str"},
    {"name": "date", "type": "str"},
    {"name": "consommation", "type": "double"},
    {"name": "nb_mesures", "type": "int64"},
]
TEMPERATURE = [
    {"name": "code_insee_region", "type": "str"},
    {"name": "date", "type": "str"},
    {"name": "tmoy", "type": "double"},
]


def act3_flow() -> dict:
    """The seeded DAG + what act 3 adds live + a filter on the PACA region."""
    flow = seed_flow()
    nodes = list(flow["nodes"]) + [
        {
            "id": "filter-2",
            "type": "filter",
            "params": {"condition": f"libelle_region == '{PACA}'"},
        },
        {
            "id": "aggregate",
            "type": "aggregate",
            "params": {
                "groupBy": "libelle_region, date",
                "aggregations": "mean(consommation), mean(tmoy)",
            },
        },
        {
            "id": "writeParquet",
            "type": "writeParquet",
            "params": {
                "path": "s3://energie-demo/curated/conso_temperature/",
                "partitionBy": "libelle_region",
                "mode": "overwrite",
            },
        },
    ]
    edges = list(flow["edges"]) + [
        {"source": "filter", "target": "filter-2"},
        {"source": "filter-2", "target": "aggregate"},
        {"source": "aggregate", "target": "writeParquet"},
    ]
    return {"nodes": nodes, "edges": edges}


def act3_dag() -> dict:
    """With the `structure` of the reads, which the console does not set yet (CW-02)."""
    body = flow_to_dag("previsions-conso-temperature", act3_flow())
    structures = {"readS3": ECO2MIX, "readS3-2": TEMPERATURE}
    for task in body["tasks"]:
        if task["id"] in structures:
            task["params"]["structure"] = structures[task["id"]]
    return body


# ── Checks ────────────────────────────────────────────────────────────────────


JAVA_SOURCES: Dict[str, str] = {}


def check_code(name: str, language: str, files: Dict[str, str]) -> str:
    code = code_file(files)
    if language == "duckdb":
        sql_tokens(code)  # raises SqlLexError if a literal is not properly closed
        runner = files["src/code.py"]
        ast.parse(runner)
        assert py_forbidden_calls(runner) == []
    elif language in ("java", "flink"):
        java_tokens(code)  # raises JavaLexError if a literal is not properly closed
        JAVA_SOURCES[f"{name}-{language}"] = code
    else:
        ast.parse(code)
        assert py_forbidden_calls(code, allow_getattr=(language == "beam")) == []
    return code


LANGUAGES = [language.value for language in LanguageType]
# Exports of 2026-10-27: CSV and Parquet files, local or S3, without model or SQL.
EXPORTS = ("polars", "duckdb")


def export_refusal(body: dict, language: str):
    """For Polars and DuckDB: the EXPLICIT refusal of verification, or None."""
    from etl.custom_exceptions import InternalError
    from etl.dag.schemas.dag import Dag
    from etl.dag.service import verify_framework

    try:
        verify_framework(Dag.model_validate(body), LanguageType(language))
    except InternalError as error:
        return error
    return None


@pytest.mark.parametrize("language", LANGUAGES)
@pytest.mark.parametrize("name", sorted(e2e_dags()))
def test_e2e_reference_dag(name, language):
    body = e2e_dags()[name]
    if language in EXPORTS and export_refusal(body, language) is not None:
        # Refused by name at verification; the visitor refuses too.
        with pytest.raises((NotImplementedError, ValueError)):
            generate(body, LanguageType(language))
        return
    if (name, language) in NOT_IMPLEMENTED:
        with pytest.raises(NotImplementedError):
            generate(body, LanguageType(language))
        return
    if (name, language) in REFUSED:
        with pytest.raises(ValueError, match=REFUSED[(name, language)]):
            generate(body, LanguageType(language))
        return
    check_code(name, language, generate(body, LanguageType(language)))


@pytest.mark.parametrize("language", LANGUAGES)
@pytest.mark.parametrize("name", sorted(unit_fixtures()))
def test_unit_fixture_dag(name, language):
    """The schema fixtures type their columns "int": the languages that emit
    the structure refuse it (ValueError naming the type), Beam, which ignores it, emits."""
    body = unit_fixtures()[name]
    try:
        files = generate(body, LanguageType(language))
    except NotImplementedError:
        assert (language == "beam" and "model" in name) or language in EXPORTS
        if language in EXPORTS:  # never without an explicit refusal at verification
            assert export_refusal(body, language) is not None
        return
    except ValueError as error:
        assert "is not a valid" in str(error) and "'int'" in str(error)
        assert language != "beam"
        return
    check_code(name, language, files)


@pytest.mark.parametrize("language", LANGUAGES)
def test_query_bash_example(language):
    request = query_bash_request()
    check_code("query.bash", language, generate(request["dag"], LanguageType(language)))


def test_query_bash_example_through_the_route():
    app = FastAPI()
    app.include_router(router)
    response = TestClient(app).post("/tasks/actions", json=query_bash_request())
    assert response.status_code == 200
    code = code_file(unzip(response.content))
    assert PACA in py_strings(code)


@pytest.mark.parametrize("language", LANGUAGES)
def test_seeded_demo_dag(language):
    """The seeded DAG as is (ids `readS3-2`, without `structure`): Flink requires a
    structure to read Parquet and says so; the others emit valid code."""
    body = flow_to_dag("previsions-conso-temperature", seed_flow())
    assert [task["id"] for task in body["tasks"]] == [
        "readS3",
        "readS3-2",
        "join",
        "filter",
    ]
    if language == "flink":
        with pytest.raises(Exception, match="No schema provided"):
            generate(body, LanguageType(language))
        return
    code = check_code("seed", language, generate(body, LanguageType(language)))
    assert "df_readS3_2" in code


@pytest.fixture(scope="module")
def client() -> TestClient:
    app = FastAPI()
    app.include_router(router)
    return TestClient(app)


@pytest.mark.parametrize("language", LANGUAGES)
def test_act3_dag_with_cote_d_azur(client, language):
    """The complete act 3, through the real route, "Côte d'Azur" case included."""
    response = client.post(
        "/tasks/actions", json={"type": "code", "language": language, "dag": act3_dag()}
    )
    assert response.status_code == 200, response.text[:300]
    code = check_code("acte3", language, unzip(response.content))
    if language in ("java", "flink"):
        assert PACA in [text for kind, text in java_tokens(code) if kind == "STR"]
    elif language == "duckdb":
        assert PACA in sql_strings(code)
    else:
        assert PACA in py_strings(code)


def test_java_reference_sources_parse_with_javac(tmp_path):
    if not JAVA_SOURCES:
        pytest.skip("no Java source collected (test run alone)")
    if not java_available():
        pytest.skip("no JDK: lexical analysis only")
    results = javac_parse(JAVA_SOURCES, tmp_path)
    assert {name: r["errors"] for name, r in results.items() if r["errors"]} == {}
