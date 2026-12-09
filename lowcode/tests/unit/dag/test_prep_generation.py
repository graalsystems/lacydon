# SPDX-License-Identifier: Apache-2.0
"""Tâches de préparation (2026-09-28) : génération dans les six langages, schéma inféré,
refus nommés, et refus des DAG incohérents.

- `test_code_is_generated_or_refused_by_name` : pour chaque cas × langage, soit un code
  qui s'analyse (`ast.parse` en Python, analyseur lexical puis javac en Java), soit un
  `UnsupportedTaskError` qui nomme la tâche et le langage — à la vérification ET à la
  génération. Jamais de code approximatif.
- `test_schema_is_inferred` : le schéma de sortie de chaque tâche, qui permet à la
  suivante de se vérifier.
- `test_frameworks_exclude_exactly_the_refusals` : sans langage demandé, la vérification
  rend la liste des frameworks qui savent porter le DAG.
- `test_incoherent_dag_is_refused` / `test_invalid_params_are_rejected` : une colonne
  absente, un type incompatible, un paramètre hors bornes → 400 ou 422 qui dit pourquoi.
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
    # Flink n'écrit pas d'en-tête CSV (refus existant de FrameworkVisitor).
    return prep_cases.CASES[name].dag(
        "/data/entree", "/data/sortie", language != "flink"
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
        # Chaque nom de colonne cité par la tâche est un littéral, pas du code.
        literals = " ".join(py_strings(source))
        cited = re.findall(r'"(?:name|column|output)": "([^"]+)"', json.dumps(steps))
        for column in cited:
            assert column in literals, column
    elif language == "duckdb":
        # Script SQL : il se découpe en jetons, chaque colonne citée est un identifiant
        # ou un littéral, jamais du SQL.
        sql_tokens(source)
        quoted = sql_strings(source)
        cited = re.findall(r'"(?:name|column|output)": "([^"]+)"', json.dumps(steps))
        for column in cited:
            assert column in quoted, column
    else:
        java_tokens(source)
        JAVA_SOURCES[f"{name}-{language}"] = source


def test_prep_java_sources_parse_with_javac(tmp_path):
    """javac analyse les sources Java et Flink du test précédent (si un JDK est là)."""
    if not JAVA_SOURCES:
        pytest.skip("aucune source Java collectée (test lancé seul)")
    if not java_available():
        pytest.skip("pas de JDK : analyse lexicale seulement")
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
    # L'écriture hérite du schéma : la chaîne suivante se vérifie.
    assert schemas["out"] == schemas[last]


@pytest.mark.parametrize("name", list(prep_cases.CASES))
def test_frameworks_exclude_exactly_the_refusals(client, name):
    response = post(client, "verify", dag_for(name, "flink"))
    assert response.status_code == 200, response.text[:300]
    _, frameworks = response.json()
    refused = {language for case, language in prep_cases.REFUSED if case == name}
    assert set(frameworks) == set(prep_cases.LANGUAGES) - refused


# ── DAG incohérents ───────────────────────────────────────────────────────────


def one(task_type: str, params: dict, structure=None) -> dict:
    tasks = [
        prep_cases.read("src", "/data/entree", structure),
        prep_cases.step("t", task_type, "src", params),
    ]
    return {"id": "incoherent", "tasks": tasks + [prep_cases.write("out", "t", "/o")]}


INCOHERENT = {
    "select-absente": (one("select", {"columns": ["region", "absente"]}), "absente"),
    "union-colonnes": (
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
    "calcul-sur-texte": (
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
    "calcul-colonne-absente": (
        one("compute", {"column": "y", "expression": {"type": "column", "name": "zz"}}),
        "zz",
    ),
    "conversion-absente": (
        one("cast", {"columns": [{"name": "zz", "type": "str"}]}),
        "zz",
    ),
    "remplacement-type": (
        one("fill_null", {"values": {"prix": "zéro"}}),
        "does not fit",
    ),
    "suppression-absente": (one("drop_null", {"columns": ["zz"]}), "zz"),
    "pivot-sur-nombre": (
        one(
            "pivot",
            {
                "index": ["region"],
                "pivot_column": "prix",
                "value_column": "qte",
                "pivot_values": ["1"],
            },
        ),
        "must be text",
    ),
    "pivot-somme-de-texte": (
        one(
            "pivot",
            {
                "index": ["region"],
                "pivot_column": "produit",
                "value_column": "ville",
                "pivot_values": ["pomme"],
            },
        ),
        "needs numbers",
    ),
    "depivot-types": (
        one("unpivot", {"id_columns": ["region"], "value_columns": ["ville", "prix"]}),
        "share one type",
    ),
    "fenetre-cumul-texte": (
        one(
            "window",
            {
                "function": "cumulative_sum",
                "order_by": [{"name": "mois"}],
                "column": "ville",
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
    "explosion-nombre": (
        one("explode", {"column": "prix", "separator": ","}),
        "needs text",
    ),
    "texte-sur-nombre": (
        one("string", {"column": "prix", "operation": "upper"}),
        "needs text",
    ),
    "date-sur-nombre": (
        one("date_part", {"column": "prix", "part": "year", "output": "a"}),
        "ISO date",
    ),
    # Lot « fonctions » (2026-10-27)
    "dedoublonnage-cle-absente": (
        one("deduplicate", {"keys": ["zz"], "order_by": [{"name": "mois"}]}),
        "zz",
    ),
    "dedoublonnage-ordre-absent": (
        one("deduplicate", {"keys": ["ville"], "order_by": [{"name": "zz"}]}),
        "zz",
    ),
    "glissant-sur-texte": (
        one(
            "window",
            {
                "function": "rolling_mean",
                "order_by": [{"name": "mois"}],
                "column": "ville",
                "size": 3,
                "output": "m",
            },
        ),
        "needs numbers",
    ),
    "decalage-colonne-absente": (
        one(
            "window",
            {
                "function": "lag",
                "order_by": [{"name": "mois"}],
                "column": "zz",
                "output": "p",
            },
        ),
        "zz",
    ),
    "regex-sur-nombre": (
        one(
            "regex",
            {"column": "prix", "operation": "replace", "pattern": "1", "output": "p"},
        ),
        "needs text",
    ),
    "lecture-date-sur-nombre": (
        one("date_parse", {"column": "prix", "format": "DD/MM/YYYY"}),
        "needs text",
    ),
    "discretisation-sur-texte": (
        one(
            "bin",
            {"column": "ville", "edges": [0, 1], "labels": ["a"], "output": "b"},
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
    "limite-negative": one("limit", {"n": -1}),
    "echantillon-nul": one("sample", {"fraction": 0}),
    "echantillon-trop": one("sample", {"fraction": 1.5}),
    "separateur-vide": one("explode", {"column": "tags", "separator": ""}),
    "selection-vide": one("select", {"columns": []}),
    "selection-doublon": one("select", {"columns": ["region", "region"]}),
    "sens-de-tri": one(
        "window",
        {
            "function": "rank",
            "order_by": [{"name": "mois", "direction": "x"}],
            "output": "r",
        },
    ),
    "cumul-sans-colonne": one(
        "window",
        {"function": "cumulative_sum", "order_by": [{"name": "mois"}], "output": "c"},
    ),
    "rang-avec-colonne": one(
        "window",
        {
            "function": "rank",
            "order_by": [{"name": "mois"}],
            "column": "prix",
            "output": "r",
        },
    ),
    "pivot-valeur-index": one(
        "pivot",
        {
            "index": ["region"],
            "pivot_column": "produit",
            "value_column": "qte",
            "pivot_values": ["region"],
        },
    ),
    "depivot-noms": one(
        "unpivot",
        {"value_columns": ["qte"], "variable_column": "v", "value_column": "v"},
    ),
    "type-inconnu": one("cast", {"columns": [{"name": "prix", "type": "decimal"}]}),
    "littéral-texte": one(
        "compute", {"column": "y", "expression": {"type": "literal", "value": "1"}}
    ),
    "littéral-booléen": one(
        "compute", {"column": "y", "expression": {"type": "literal", "value": True}}
    ),
    # Lot « fonctions » (2026-10-27)
    "dedoublonnage-sans-cle": one(
        "deduplicate", {"keys": [], "order_by": [{"name": "mois"}]}
    ),
    "dedoublonnage-sans-ordre": one("deduplicate", {"keys": ["ville"], "order_by": []}),
    "dedoublonnage-cle-dans-ordre": one(
        "deduplicate", {"keys": ["ville"], "order_by": [{"name": "ville"}]}
    ),
    "glissant-sans-taille": one(
        "window",
        {
            "function": "rolling_sum",
            "order_by": [{"name": "mois"}],
            "column": "prix",
            "output": "s",
        },
    ),
    "glissant-trop-grand": one(
        "window",
        {
            "function": "rolling_sum",
            "order_by": [{"name": "mois"}],
            "column": "prix",
            "size": 1001,
            "output": "s",
        },
    ),
    "decalage-sans-colonne": one(
        "window", {"function": "lead", "order_by": [{"name": "mois"}], "output": "s"}
    ),
    "rang-avec-taille": one(
        "window",
        {"function": "rank", "order_by": [{"name": "mois"}], "size": 2, "output": "r"},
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
    "regex-classe-imbriquee": one(
        "regex", {"column": "ref", "operation": "extract", "pattern": "([a[b]])"}
    ),
    "regex-groupe-absent": one(
        "regex",
        {"column": "ref", "operation": "extract", "pattern": "(a)", "group": 2},
    ),
    "regex-remplacement-groupe": one(
        "regex",
        {
            "column": "ref",
            "operation": "replace",
            "pattern": "(a)",
            "replacement": "$1",
        },
    ),
    "regex-invalide": one(
        "regex", {"column": "ref", "operation": "extract", "pattern": "(a"}
    ),
    "date-format-inconnu": one(
        "date_parse", {"column": "date_fr", "format": "%d/%m/%Y"}
    ),
    "discretisation-non-croissante": one(
        "bin", {"column": "prix", "edges": [2, 1], "labels": ["a"], "output": "b"}
    ),
    "discretisation-etiquettes": one(
        "bin",
        {"column": "prix", "edges": [0, 1, 2], "labels": ["a"], "output": "b"},
    ),
    "discretisation-borne-texte": one(
        "bin", {"column": "prix", "edges": [0, "1"], "labels": ["a"], "output": "b"}
    ),
    "union-une-entree": {
        "id": "u",
        "tasks": [
            prep_cases.read("a", "/a"),
            prep_cases.step("t", "union", ["a"], {}),
        ],
    },
    "deux-entrees": {
        "id": "u",
        "tasks": [
            prep_cases.read("a", "/a"),
            prep_cases.read("b", "/b"),
            prep_cases.step("t", "select", ["a", "b"], {"columns": ["region"]}),
        ],
    },
}


def deep_expression(depth: int) -> dict:
    expression = {"type": "column", "name": "prix"}
    for _ in range(depth):
        expression = {
            "type": "add",
            "left": expression,
            "right": {"type": "literal", "value": 1},
        }
    return expression


INVALID["expression-trop-grande"] = one(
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


# ── Portes ajoutées à codegen.py ──────────────────────────────────────────────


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
    """`distinct` sans colonnes (toutes) : vérifié et généré dans les six langages."""
    body = one("distinct", {})
    body["tasks"][0]["params"]["object"]["header"] = language != "flink"
    body["tasks"][-1]["params"]["object"]["header"] = language != "flink"
    assert post(client, "verify", body, language).status_code == 200
    response = post(client, "code", body, language)
    assert response.status_code == 200, response.text[:300]
    assert "PARTITION BY  " not in code_file(unzip(response.content))
