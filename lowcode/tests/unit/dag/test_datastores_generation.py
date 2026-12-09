# SPDX-License-Identifier: Apache-2.0
"""Génération des nœuds des magasins gérés non SQL (ADR 0120 §4, 2026-11-14) : Neo4j, Qdrant,
Milvus, OpenSearch, et le type de colonne `vector`.

Chaque nœud : code Pandas et PySpark qui s'analyse (`ast.parse`), sans appel interdit, module
d'exécution embarqué et identique, AUCUN hôte ni secret (l'id de la connexion seulement) ; refus
NOMMÉ dans les six autres langages ; `verify` rend Pandas et PySpark ; formes fermées refusées en
422 ; `POST /tasks/{id}/metadata` refusé en le nommant (le moteur n'a pas la connexion).
"""

import ast
import json

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from etl.dag import codegen
from etl.dag.router import router
from tests.unit.dag.codegen_checks import code_file, unzip
from tests.unit.dag.test_injection import (
    CONNECTION,
    dag,
    datastore_read,
    datastore_write,
    read,
    vector_read,
    write,
)
from tests.unit.dag.test_l07_generation import generated, post

OTHERS = ("dask", "beam", "java", "flink", "polars", "duckdb")
PREFIX = "LOWCODE_CONN_0E1D3C4B5A6947889A0B1C2D3E4F5061"


@pytest.fixture(scope="module")
def client() -> TestClient:
    app = FastAPI()
    app.include_router(router)
    return TestClient(app)


def cast_to_vector(dependency="src", column="emb"):
    return {
        "id": "vec",
        "type": "cast",
        "dependency": [dependency],
        "params": {"columns": [{"name": column, "type": "vector"}]},
    }


EQUAL_FR = {"type": "equal", "left": "lang", "right": "fr"}
TREE = {
    "type": "and",
    "conditions": [
        EQUAL_FR,
        {"type": "or", "conditions": [
            {"type": "greater_or_equal", "left": "n", "right": "3"},
            {"type": "not", "condition": {"type": "in", "left": "tag", "right": ["a", "b"]}},
        ]},
        {"type": "not_null", "left": "titre"},
    ],
}  # fmt: skip

NODES = {
    "neo4j-lecture-noeuds": dag(
        datastore_read("neo4j", {"label": "Personne", "properties": ["id", "nom"], "limit": 50}),
        write("src"),
    ),
    "neo4j-lecture-relations": dag(
        datastore_read(
            "neo4j",
            {"mode": "relationships", "relationship": "CONNAIT", "from_label": "Personne",
             "from_key": "id", "to_label": "Personne", "to_key": "id", "properties": ["depuis"]},
            structure=(("source", "int64"), ("target", "int64"), ("depuis", "int64")),
        ),
        write("src"),
    ),
    "neo4j-ecriture-noeuds": dag(
        read(columns=("id", "nom")),
        datastore_write(
            "neo4j",
            {"label": "Personne", "key": "id", "batch_size": 200, "create_constraint": True,
             "database": "graphe"},
        ),
    ),
    "neo4j-ecriture-relations": dag(
        read(columns=("source", "target", "depuis")),
        datastore_write(
            "neo4j",
            {"mode": "relationships", "relationship": "CONNAIT", "from_label": "Personne",
             "from_key": "id", "to_label": "Personne", "to_key": "id"},
        ),
    ),
    "qdrant-lecture": dag(
        datastore_read(
            "qdrant",
            {"collection": "docs", "with_vectors": True, "fields": ["titre", "lang"],
             "filter": TREE, "limit": 1000},
            structure=(("id", "str"), ("titre", "str"), ("lang", "str"), ("vector", "vector")),
        ),
        write("src"),
    ),
    "qdrant-ecriture": dag(
        read(columns=("id", "titre", "emb")),
        cast_to_vector(),
        datastore_write(
            "qdrant",
            {"collection": "docs", "id_column": "id", "vector_column": "emb", "dimension": 384,
             "distance": "Dot", "replication_factor": 2, "mode": "overwrite"},
            dependency="vec",
        ),
    ),
    "milvus-lecture": dag(
        datastore_read(
            "milvus",
            {"collection": "docs", "output_fields": ["id", "titre"], "filter": TREE,
             "limit": 16384},
        ),
        write("src"),
    ),
    "milvus-ecriture": dag(
        vector_read(columns=("id", "titre")),
        datastore_write(
            "milvus",
            {"collection": "docs", "id_column": "id", "vector_column": "emb", "dimension": 3,
             "metric": "L2", "index": "HNSW", "mode": "insert"},
        ),
    ),
    "opensearch-lecture": dag(
        datastore_read(
            "opensearch",
            {"index": "docs", "fields": ["titre", "meta.lang"], "filter": TREE,
             "id_column": "doc_id"},
        ),
        write("src"),
    ),
    "opensearch-ecriture": dag(
        vector_read(columns=("id", "titre")),
        datastore_write(
            "opensearch",
            {"index": "docs", "id_column": "id", "mode": "upsert", "vector_column": "emb",
             "dimension": 3},
        ),
    ),
}  # fmt: skip


@pytest.mark.parametrize("language", ["pandas", "pyspark"])
@pytest.mark.parametrize("name", list(NODES))
def test_datastore_node_generates_valid_code(client, name, language):
    files, code = generated(client, NODES[name], language)
    assert f"gr.connection('{PREFIX}', '{CONNECTION}')" in code
    # Ni hôte, ni port, ni secret : l'id de la connexion seulement.
    for absent in (
        "://",
        "password=",
        "os.environ",
        "api-key",
        "Authorization",
        "LOWCODE_SECRET_",
    ):
        assert absent not in code, absent
    assert "requests" in files["requirements.txt"].split()


@pytest.mark.parametrize("language", OTHERS)
@pytest.mark.parametrize("name", list(NODES))
def test_datastore_node_is_refused_by_name_elsewhere(client, name, language):
    response = post(client, NODES[name], language)
    assert response.status_code == 400, response.text[:300]
    assert "UnsupportedTaskError" in response.text
    assert "Pandas and PySpark" in response.text


@pytest.mark.parametrize("name", list(NODES))
def test_verify_lists_pandas_and_pyspark_only(client, name):
    response = client.post(
        "/tasks/actions", json={"type": "verify", "dag": NODES[name]}
    )
    assert response.status_code == 200, response.text[:300]
    _, frameworks = response.json()
    assert sorted(frameworks) == ["pandas", "pyspark"]


# ── Formes émises ─────────────────────────────────────────────────────────────


def calls(code, name):
    return [
        node
        for node in ast.walk(ast.parse(code))
        if isinstance(node, ast.Call)
        and isinstance(node.func, ast.Attribute)
        and node.func.attr == name
    ]


def keywords(call):
    return {k.arg: ast.literal_eval(k.value) for k in call.keywords}


def test_pandas_read_passes_the_filter_tree_as_a_literal(client):
    _, code = generated(client, NODES["qdrant-lecture"], "pandas")
    (call,) = calls(code, "qdrant_read")
    arguments = keywords(call)
    assert arguments["filter"]["type"] == "and"
    assert arguments["filter"]["conditions"][0] == EQUAL_FR
    assert arguments["with_vectors"] is True and arguments["limit"] == 1000
    assert "df_src = gr.conform(df_src, " in code


def test_pyspark_reads_and_writes_through_pandas_on_the_driver(client):
    _, code = generated(client, NODES["milvus-lecture"], "pyspark")
    assert "pdf_src = gr.milvus_read(gr.connection(" in code
    assert "df_src = gr.spark_from_pandas(spark, pdf_src, [{'name': 'k'" in code
    _, code = generated(client, NODES["milvus-ecriture"], "pyspark")
    assert "pdf_src = gr.spark_to_pandas(df_src)" in code
    assert "gr.milvus_write(gr.connection(" in code and ", pdf_src, " in code


def test_writer_arguments(client):
    _, code = generated(client, NODES["qdrant-ecriture"], "pandas")
    (call,) = calls(code, "qdrant_write")
    assert keywords(call) == {
        "collection": "docs", "id_column": "id", "vector_column": "emb", "dimension": 384,
        "distance": "Dot", "replication_factor": 2, "mode": "overwrite", "payload": None,
        "batch_size": 256,
    }  # fmt: skip
    _, code = generated(client, NODES["neo4j-ecriture-relations"], "pandas")
    (call,) = calls(code, "neo4j_write")
    arguments = keywords(call)
    assert (
        arguments["source_column"] == "source"
        and arguments["target_column"] == "target"
    )
    assert arguments["mode"] == "relationships" and arguments["database"] == "neo4j"


def test_every_datastore_call_has_one_shape(client):
    """Les arguments optionnels sont TOUJOURS émis (None compris) : la forme d'AST d'un appel ne
    dépend pas des valeurs (`test_injection.py` compare les formes)."""
    from tests.unit.dag.codegen_checks import py_shape

    first = dag(
        datastore_read("neo4j", {"label": "A", "properties": ["x"], "limit": 2}),
        write("src"),
    )
    second = dag(
        datastore_read("neo4j", {"label": "B", "properties": ["y"], "limit": 3}),
        write("src"),
    )
    assert py_shape(generated(client, first, "pandas")[1]) == py_shape(
        generated(client, second, "pandas")[1]
    )


def test_lineage_plan_names_the_connection_not_a_host(client):
    _, code = generated(client, NODES["qdrant-lecture"], "pandas")
    (start,) = calls(code, "start")
    plan = ast.literal_eval(start.args[1])
    assert plan[0]["dataset"] == {
        "datastore": {"engine": "qdrant", "connection": CONNECTION, "prefix": PREFIX,
                      "name": "docs"}
    }  # fmt: skip
    _, code = generated(client, NODES["neo4j-ecriture-relations"], "pandas")
    (start,) = calls(code, "start")
    plan = ast.literal_eval(start.args[1])
    assert plan[1]["dataset"]["datastore"]["name"] == "neo4j.Personne-CONNAIT->Personne"
    assert json.dumps(plan)


# ── Connexion ─────────────────────────────────────────────────────────────────


def test_connection_env_prefix_parity_example():
    """Exemple figé pour le test de parité Java (graal-api, `ConnectionBindings`)."""
    assert (
        codegen.connection_env_prefix("00000000-0000-4000-8000-00000000abcd")
        == "LOWCODE_CONN_0000000000004000800000000000ABCD"
    )
    prefix = codegen.connection_env_prefix(CONNECTION.upper())
    assert prefix == PREFIX and len(prefix) == 45
    assert codegen._CONNECTION_ENV.fullmatch(prefix)


@pytest.mark.parametrize(
    "value",
    ["", "valeur", "0e1d3c4b5a6947889a0b1c2d3e4f5061", CONNECTION + "0",
     "0e1d3c4b-5a69-4788-9a0b-1c2d3e4f506g", "{" + CONNECTION + "}",
     "0e1d3c4b-5a69-4788-9a0b-1c2d3e4f5061\n", 42],
)  # fmt: skip
def test_connection_must_be_a_canonical_uuid(client, value):
    body = dag(
        datastore_read("qdrant", {"collection": "c"}, connection=value), write("src")
    )
    response = post(client, body, "pandas")
    assert response.status_code == 422, response.text[:300]


@pytest.mark.parametrize(
    "extra",
    [{"host": "qdrant.example"}, {"port": 6333}, {"password": "${secret:x}"},
     {"api_key": "x"}, {"base_url": "https://qdrant.example"}, {"user": "graal"}],
)  # fmt: skip
def test_connector_carries_nothing_but_the_connection(client, extra):
    task = datastore_read("qdrant", {"collection": "c"})
    task["params"]["connector"]["options"].update(extra)
    response = post(client, dag(task, write("src")), "pandas")
    assert response.status_code == 422, response.text[:300]


def test_uppercase_connection_is_normalised(client):
    body = dag(
        datastore_read("qdrant", {"collection": "c"}, connection=CONNECTION.upper()),
        write("src"),
    )
    _, code = generated(client, body, "pandas")
    assert f"'{CONNECTION}'" in code


def test_metadata_is_refused_by_name(client):
    body = NODES["qdrant-lecture"]
    response = client.post("/tasks/src/metadata", json=body)
    assert response.status_code == 400
    assert "structure" in response.text and "qdrant" in response.text


# ── Formes fermées ────────────────────────────────────────────────────────────

REFUSED = {
    "neo4j-noeuds-sans-label": dag(datastore_read("neo4j", {}), write("src")),
    "neo4j-label-en-relations": dag(
        datastore_read("neo4j", {"mode": "relationships", "label": "A", "relationship": "R",
                                 "from_label": "A", "from_key": "id", "to_label": "B",
                                 "to_key": "id"}),
        write("src"),
    ),
    "neo4j-relations-incompletes": dag(
        datastore_read("neo4j", {"mode": "relationships", "relationship": "R",
                                 "from_label": "A", "from_key": "id", "to_label": "B"}),
        write("src"),
    ),
    "neo4j-propriete-source": dag(
        datastore_read("neo4j", {"mode": "relationships", "relationship": "R",
                                 "from_label": "A", "from_key": "id", "to_label": "B",
                                 "to_key": "id", "properties": ["source"]}),
        write("src"),
    ),
    "neo4j-ecriture-sans-cle": dag(read(), datastore_write("neo4j", {"label": "A"})),
    "neo4j-cypher": dag(datastore_read("neo4j", {"label": "A", "cypher": "MATCH (n) RETURN n"}),
                        write("src")),
    "neo4j-lot-trop-grand": dag(
        read(), datastore_write("neo4j", {"label": "A", "key": "k", "batch_size": 10_001})
    ),
    "qdrant-champ-inconnu": dag(datastore_read("qdrant", {"collection": "c", "dsl": {}}),
                                write("src")),
    "qdrant-id-egal-vecteur": dag(
        vector_read(), datastore_write("qdrant", {"collection": "c", "id_column": "emb",
                                                  "vector_column": "emb", "dimension": 3}),
    ),
    "qdrant-distance-inconnue": dag(
        vector_read(), datastore_write("qdrant", {"collection": "c", "id_column": "k",
                                                  "vector_column": "emb", "dimension": 3,
                                                  "distance": "Manhattan"}),
    ),
    "qdrant-dimension-nulle": dag(
        vector_read(), datastore_write("qdrant", {"collection": "c", "id_column": "k",
                                                  "vector_column": "emb", "dimension": 0}),
    ),
    "qdrant-charge-utile-vecteur": dag(
        vector_read(), datastore_write("qdrant", {"collection": "c", "id_column": "k",
                                                  "vector_column": "emb", "dimension": 3,
                                                  "payload": ["emb"]}),
    ),
    # 16 385 est admis depuis le 2026-11-19 (pagination sur la clé) ; la borne est celle des autres lectures.
    "milvus-limite": dag(datastore_read("milvus", {"collection": "c", "limit": 100_000_001}),
                         write("src")),
    "milvus-like-joker": dag(
        datastore_read("milvus", {"collection": "c",
                                  "filter": {"type": "like", "left": "k", "right": "a%"}}),
        write("src"),
    ),
    "milvus-index-inconnu": dag(
        vector_read(), datastore_write("milvus", {"collection": "c", "id_column": "k",
                                                  "vector_column": "emb", "dimension": 3,
                                                  "index": "IVF_FLAT"}),
    ),
    "opensearch-majuscules": dag(datastore_read("opensearch", {"index": "Docs"}), write("src")),
    "opensearch-joker": dag(datastore_read("opensearch", {"index": "docs*"}), write("src")),
    "opensearch-upsert-sans-id": dag(
        read(), datastore_write("opensearch", {"index": "i", "mode": "upsert"})
    ),
    "opensearch-vecteur-sans-dimension": dag(
        vector_read(), datastore_write("opensearch", {"index": "i", "vector_column": "emb"})
    ),
    "opensearch-champ-filtre": dag(
        datastore_read("opensearch", {"index": "i", "filter": {"type": "equal",
                                                               "left": "a..b", "right": "x"}}),
        write("src"),
    ),
}  # fmt: skip


@pytest.mark.parametrize("name", list(REFUSED))
def test_closed_forms_are_refused(client, name):
    response = post(client, REFUSED[name], "pandas")
    assert response.status_code == 422, response.text[:300]


# ── Type `vector` ─────────────────────────────────────────────────────────────


def test_vector_writer_needs_a_vector_column(client):
    """Structure connue et colonne de vecteur en texte : 422 NOMMÉ (tâche, colonne, type)."""
    body = dag(
        read(columns=("id", "emb")),
        datastore_write(
            "qdrant",
            {
                "collection": "c",
                "id_column": "id",
                "vector_column": "emb",
                "dimension": 3,
            },
        ),
    )
    for language in ("pandas", "pyspark"):
        response = post(client, body, language)
        assert response.status_code == 422, response.text[:300]
        assert "'emb'" in response.text and "'vector'" in response.text
    response = client.post("/tasks/actions", json={"type": "verify", "dag": body})
    assert response.status_code == 422


def test_vector_writer_needs_its_columns(client):
    body = dag(
        vector_read(),
        datastore_write(
            "milvus",
            {
                "collection": "c",
                "id_column": "absente",
                "vector_column": "emb",
                "dimension": 3,
            },
        ),
    )
    response = post(client, body, "pandas")
    assert response.status_code == 400 and "absente" in response.text


def test_vector_writer_with_unknown_schema_is_generated(client):
    """Sans `structure` amont, le contrôle de type est laissé au run (`gr._vector`)."""
    source = datastore_read(
        "qdrant", {"collection": "s", "with_vectors": True}, structure=None
    )
    body = dag(
        source,
        datastore_write(
            "qdrant",
            {
                "collection": "c",
                "id_column": "id",
                "vector_column": "vector",
                "dimension": 3,
            },
        ),
    )
    generated(client, body, "pandas")


def test_cast_to_vector(client):
    body = NODES["qdrant-ecriture"]
    _, code = generated(client, body, "pandas")
    assert "'emb': df_src['emb'].map(gr.to_vector)" in code
    _, code = generated(client, body, "pyspark")
    assert (
        "withColumn('emb', F.from_json(F.col('emb').cast('string'), 'array<float>'))"
        in code
    )
    response = client.post("/tasks/actions", json={"type": "verify", "dag": body})
    schema, frameworks = response.json()
    assert {"name": "emb", "type": "vector"} in schema["vec"]
    assert sorted(frameworks) == ["pandas", "pyspark"]


@pytest.mark.parametrize("language", OTHERS)
def test_cast_to_vector_is_refused_by_name_elsewhere(client, language):
    body = dag(read(columns=("k", "emb")), cast_to_vector(), write("vec"))
    response = post(client, body, language)
    assert response.status_code == 400, response.text[:300]
    assert "cast to 'vector'" in response.text


@pytest.mark.parametrize("language", ["pandas", "pyspark", "dask", "java", "flink", "polars",
                                      "duckdb"])  # fmt: skip
def test_vector_in_a_file_structure_is_refused_by_name(client, language):
    source = read(columns=("k",))
    source["params"]["structure"].append({"name": "emb", "type": "vector"})
    response = post(client, dag(source, write("src")), language)
    assert response.status_code == 422, response.text[:300]
    assert "vector" in response.text and "refus" in response.text


def test_vector_survives_a_parquet_write_in_pandas(client):
    """Un vecteur lu d'un magasin s'écrit dans un fichier Parquet (liste de float)."""
    body = dag(vector_read(), write("src", obj={"type": "parquet", "path": "/o"}))
    files = unzip(post(client, body, "pandas").content)
    assert "gr.conform(df_src, " in code_file(files)
