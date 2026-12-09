# SPDX-License-Identifier: Apache-2.0
"""Chaque DAG de référence du dépôt produit un code qui s'analyse, dans les six langages.

Chantier C2 (b), revue du 2026-09-27 : « `ast.parse` de chaque DAG de référence, cas
« Côte d'Azur » compris ». Les références sont :

- les 24 DAG de `tests/e2e/resources/dags/` (les e2e ne sont pas joués ici, voir
  `tests/e2e/conftest.py` ; leurs DAG, eux, sont rejoués) ;
- les fixtures unitaires de `test_valid_dags.py` ;
- l'exemple de `query.bash` ;
- le DAG seedé de la démo (`dev/seed/graal_seed/etapes.py`, `flow_demo`), converti
  comme le fait la console, puis complété des nœuds que pose l'acte 3 et d'un filtre
  « Provence-Alpes-Côte d'Azur ».

Pour chaque couple (DAG, langage) : soit du code, qui doit s'analyser (`ast.parse` en
Python, analyseur lexical et javac en Java) sans appel interdit ; soit un refus
**connu et nommé** ci-dessous — jamais un code cassé.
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
SEED = REPO / "dev" / "seed" / "graal_seed" / "etapes.py"
PACA = "Provence-Alpes-Côte d'Azur"

# Refus connus, avant comme après ce chantier : le visiteur n'implémente pas la tâche.
NOT_IMPLEMENTED = {
    (dag, language)
    for dag in ("model_save_load", "predict_model", "train_model")
    for language in ("java", "dask", "beam", "flink")
} | {("sql_con", "beam"), ("sql_connector_no_write", "beam")}

# Refusés depuis la dette 34 (2026-10-02) : la configuration Flink ne lit pas l'environnement,
# le jeton SAS y serait écrit en clair.
REFUSED = {
    ("azure_con", "flink"): "non disponible en Flink",
    # Revue du 2026-10-02 (11) : le mot de passe resterait dans l'URI du graphe Dask.
    ("sql_con", "dask"): "non disponible en Dask",
    ("sql_connector_no_write", "dask"): "non disponible en Dask",
}


# ── Les DAG de référence ──────────────────────────────────────────────────────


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
    """`flow_demo` lu dans le seed lui-même : le test suit le seed s'il change."""
    if not SEED.exists():
        pytest.skip(f"seed absent : {SEED}")
    module = ast.parse(SEED.read_text())
    # `flow_demo` s'appuie sur `structure_moteur` (et sa table `_TYPE_MOTEUR`) et sur les schémas
    # du module `donnees` (`d`) depuis e581446c : on reprend ces trois définitions, pas le module
    # entier (ses imports relatifs tirent l'API, Keycloak et le stockage).
    wanted = {"flow_demo", "structure_moteur", "_TYPE_MOTEUR"}
    body = [
        node
        for node in module.body
        if (isinstance(node, ast.FunctionDef) and node.name in wanted)
        or (
            isinstance(node, ast.Assign)
            and any(isinstance(t, ast.Name) and t.id in wanted for t in node.targets)
        )
    ]
    donnees_path = SEED.parent / "donnees.py"
    spec = importlib.util.spec_from_file_location("graal_seed_donnees", donnees_path)
    donnees = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = donnees  # @dataclass relit son module dans sys.modules
    spec.loader.exec_module(donnees)
    namespace: dict = {"d": donnees}
    exec(
        compile(ast.Module(body=body, type_ignores=[]), str(SEED), "exec"),
        namespace,
    )
    return namespace["flow_demo"]("energie-demo")


# ── Conversion canevas → DAG, portage de la console ───────────────────────────
# Portage minimal de `toDag` (`web/apps/console/src/features/editor/dag.ts`), pour les
# nœuds du chemin de démo. Une différence VOULUE : l'agrégation porte le tag du moteur
# (`aggregation`) et non `agg`, que la console envoie à tort (CW-02, hors de ce lot).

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
            raise AssertionError(f"nœud non porté : {kind}")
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
    """Le DAG seedé + ce que l'acte 3 pose en direct + un filtre sur la région PACA."""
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
    """Avec la `structure` des lectures, que la console ne pose pas encore (CW-02)."""
    body = flow_to_dag("previsions-conso-temperature", act3_flow())
    structures = {"readS3": ECO2MIX, "readS3-2": TEMPERATURE}
    for task in body["tasks"]:
        if task["id"] in structures:
            task["params"]["structure"] = structures[task["id"]]
    return body


# ── Vérifications ─────────────────────────────────────────────────────────────


JAVA_SOURCES: Dict[str, str] = {}


def check_code(name: str, language: str, files: Dict[str, str]) -> str:
    code = code_file(files)
    if language == "duckdb":
        sql_tokens(code)  # lève SqlLexError si un littéral est mal fermé
        runner = files["src/code.py"]
        ast.parse(runner)
        assert py_forbidden_calls(runner) == []
    elif language in ("java", "flink"):
        java_tokens(code)  # lève JavaLexError si un littéral est mal fermé
        JAVA_SOURCES[f"{name}-{language}"] = code
    else:
        ast.parse(code)
        assert py_forbidden_calls(code, allow_getattr=(language == "beam")) == []
    return code


LANGUAGES = [language.value for language in LanguageType]
# Exports du 2026-10-27 : fichiers CSV et Parquet, local ou S3, sans modèle ni SQL.
EXPORTS = ("polars", "duckdb")


def export_refusal(body: dict, language: str):
    """Pour Polars et DuckDB : le refus NOMMÉ de la vérification, ou None."""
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
        # Refusé par son nom à la vérification ; le visiteur refuse aussi.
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
    """Les fixtures de schéma typent leurs colonnes « int » : les langages qui émettent
    la structure le refusent (ValueError nommant le type), Beam, qui l'ignore, émet."""
    body = unit_fixtures()[name]
    try:
        files = generate(body, LanguageType(language))
    except NotImplementedError:
        assert (language == "beam" and "model" in name) or language in EXPORTS
        if language in EXPORTS:  # jamais sans un refus nommé à la vérification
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
    """Le DAG seedé tel quel (ids `readS3-2`, sans `structure`) : Flink exige une
    structure pour lire du Parquet et le dit ; les autres émettent un code valide."""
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
    """L'acte 3 complet, par la vraie route, cas « Côte d'Azur » compris."""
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
        pytest.skip("aucune source Java collectée (test lancé seul)")
    if not java_available():
        pytest.skip("pas de JDK : analyse lexicale seulement")
    results = javac_parse(JAVA_SOURCES, tmp_path)
    assert {name: r["errors"] for name, r in results.items() if r["errors"]} == {}
