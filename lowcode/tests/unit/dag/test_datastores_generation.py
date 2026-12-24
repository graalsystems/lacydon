# SPDX-License-Identifier: Apache-2.0
"""Generation of the nodes of the non-SQL managed data stores (ADR 0120 §4, 2026-11-14): Neo4j, Qdrant,
Milvus, OpenSearch, and the `vector` column type.

Each node: Pandas and PySpark code that parses (`ast.parse`), with no forbidden call, runtime
module bundled and identical, NO host or secret (the connection id only); EXPLICIT refusal
in the six other languages; `verify` returns Pandas and PySpark; closed forms refused with
422; `POST /tasks/{id}/metadata` refused, naming it (the engine does not have the connection).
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
    "neo4j-read-noeuds": dag(
        datastore_read("neo4j", {"label": "Person", "properties": ["id", "nom"], "limit": 50}),
        write("src"),
    ),
    "neo4j-read-relations": dag(
        datastore_read(
            "neo4j",
            {"mode": "relationships", "relationship": "CONNAIT", "from_label": "Person",
             "from_key": "id", "to_label": "Person", "to_key": "id", "properties": ["since"]},
            structure=(("source", "int64"), ("target", "int64"), ("since", "int64")),
        ),
        write("src"),
    ),
    "neo4j-write-noeuds": dag(
        read(columns=("id", "nom")),
        datastore_write(
            "neo4j",
            {"label": "Person", "key": "id", "batch_size": 200, "create_constraint": True,
             "database": "graph"},
        ),
    ),
    "neo4j-write-relations": dag(
        read(columns=("source", "target", "since")),
        datastore_write(
            "neo4j",
            {"mode": "relationships", "relationship": "CONNAIT", "from_label": "Person",
             "from_key": "id", "to_label": "Person", "to_key": "id"},
        ),
    ),
    "qdrant-read": dag(
        datastore_read(
            "qdrant",
            {"collection": "docs", "with_vectors": True, "fields": ["titre", "lang"],
             "filter": TREE, "limit": 1000},
            structure=(("id", "str"), ("titre", "str"), ("lang", "str"), ("vector", "vector")),
        ),
        write("src"),
    ),
    "qdrant-write": dag(
        read(columns=("id", "titre", "emb")),
        cast_to_vector(),
        datastore_write(
            "qdrant",
            {"collection": "docs", "id_column": "id", "vector_column": "emb", "dimension": 384,
             "distance": "Dot", "replication_factor": 2, "mode": "overwrite"},
            dependency="vec",
        ),
    ),
    "milvus-read": dag(
        datastore_read(
            "milvus",
            {"collection": "docs", "output_fields": ["id", "titre"], "filter": TREE,
             "limit": 16384},
        ),
        write("src"),
    ),
    "milvus-write": dag(
        vector_read(columns=("id", "titre")),
        datastore_write(
            "milvus",
            {"collection": "docs", "id_column": "id", "vector_column": "emb", "dimension": 3,
             "metric": "L2", "index": "HNSW", "mode": "insert"},
        ),
    ),
    "opensearch-read": dag(
        datastore_read(
            "opensearch",
            {"index": "docs", "fields": ["titre", "meta.lang"], "filter": TREE,
             "id_column": "doc_id"},
        ),
        write("src"),
    ),
    "opensearch-write": dag(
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
    # Neither host, nor port, nor secret: the connection id only.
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


# ── Emitted forms ─────────────────────────────────────────────────────────────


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
    _, code = generated(client, NODES["qdrant-read"], "pandas")
    (call,) = calls(code, "qdrant_read")
    arguments = keywords(call)
    assert arguments["filter"]["type"] == "and"
    assert arguments["filter"]["conditions"][0] == EQUAL_FR
    assert arguments["with_vectors"] is True and arguments["limit"] == 1000
    assert "df_src = gr.conform(df_src, " in code


def test_pyspark_reads_and_writes_through_pandas_on_the_driver(client):
    _, code = generated(client, NODES["milvus-read"], "pyspark")
    assert "pdf_src = gr.milvus_read(gr.connection(" in code
    assert "df_src = gr.spark_from_pandas(spark, pdf_src, [{'name': 'k'" in code
    _, code = generated(client, NODES["milvus-write"], "pyspark")
    assert "pdf_src = gr.spark_to_pandas(df_src)" in code
    assert "gr.milvus_write(gr.connection(" in code and ", pdf_src, " in code


def test_writer_arguments(client):
    _, code = generated(client, NODES["qdrant-write"], "pandas")
    (call,) = calls(code, "qdrant_write")
    assert keywords(call) == {
        "collection": "docs", "id_column": "id", "vector_column": "emb", "dimension": 384,
        "distance": "Dot", "replication_factor": 2, "mode": "overwrite", "payload": None,
        "batch_size": 256,
    }  # fmt: skip
    _, code = generated(client, NODES["neo4j-write-relations"], "pandas")
    (call,) = calls(code, "neo4j_write")
    arguments = keywords(call)
    assert (
        arguments["source_column"] == "source"
        and arguments["target_column"] == "target"
    )
    assert arguments["mode"] == "relationships" and arguments["database"] == "neo4j"


def test_every_datastore_call_has_one_shape(client):
    """Optional arguments are ALWAYS emitted (None included): the AST shape of a call does not
    depend on the values (`test_injection.py` compares the shapes)."""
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
    _, code = generated(client, NODES["qdrant-read"], "pandas")
    (start,) = calls(code, "start")
    plan = ast.literal_eval(start.args[1])
    assert plan[0]["dataset"] == {
        "datastore": {"engine": "qdrant", "connection": CONNECTION, "prefix": PREFIX,
                      "name": "docs"}
    }  # fmt: skip
    _, code = generated(client, NODES["neo4j-write-relations"], "pandas")
    (start,) = calls(code, "start")
    plan = ast.literal_eval(start.args[1])
    assert plan[1]["dataset"]["datastore"]["name"] == "neo4j.Person-CONNAIT->Person"
    assert json.dumps(plan)


# ── Connection ─────────────────────────────────────────────────────────────────


def test_connection_env_prefix_parity_example():
    """Frozen example for the Java parity test (graal-api, `ConnectionBindings`)."""
    assert (
        codegen.connection_env_prefix("00000000-0000-4000-8000-00000000abcd")
        == "LOWCODE_CONN_0000000000004000800000000000ABCD"
    )
    prefix = codegen.connection_env_prefix(CONNECTION.upper())
    assert prefix == PREFIX and len(prefix) == 45
    assert codegen._CONNECTION_ENV.fullmatch(prefix)


@pytest.mark.parametrize(
    "value",
    ["", "value", "0e1d3c4b5a6947889a0b1c2d3e4f5061", CONNECTION + "0",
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
    body = NODES["qdrant-read"]
    response = client.post("/tasks/src/metadata", json=body)
    assert response.status_code == 400
    assert "structure" in response.text and "qdrant" in response.text


# ── Closed forms ──────────────────────────────────────────────────────────────

REFUSED = {
    "neo4j-nodes-without-label": dag(datastore_read("neo4j", {}), write("src")),
    "neo4j-label-in-relationships": dag(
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
    "neo4j-write-without-key": dag(read(), datastore_write("neo4j", {"label": "A"})),
    "neo4j-cypher": dag(datastore_read("neo4j", {"label": "A", "cypher": "MATCH (n) RETURN n"}),
                        write("src")),
    "neo4j-batch-too-large": dag(
        read(), datastore_write("neo4j", {"label": "A", "key": "k", "batch_size": 10_001})
    ),
    "qdrant-field-unknown": dag(datastore_read("qdrant", {"collection": "c", "dsl": {}}),
                                write("src")),
    "qdrant-id-egal-vector": dag(
        vector_read(), datastore_write("qdrant", {"collection": "c", "id_column": "emb",
                                                  "vector_column": "emb", "dimension": 3}),
    ),
    "qdrant-distance-unknown": dag(
        vector_read(), datastore_write("qdrant", {"collection": "c", "id_column": "k",
                                                  "vector_column": "emb", "dimension": 3,
                                                  "distance": "Manhattan"}),
    ),
    "qdrant-dimension-null": dag(
        vector_read(), datastore_write("qdrant", {"collection": "c", "id_column": "k",
                                                  "vector_column": "emb", "dimension": 0}),
    ),
    "qdrant-charge-utile-vector": dag(
        vector_read(), datastore_write("qdrant", {"collection": "c", "id_column": "k",
                                                  "vector_column": "emb", "dimension": 3,
                                                  "payload": ["emb"]}),
    ),
    # 16,385 is accepted since 2026-11-19 (pagination on the key); the bound is that of the other reads.
    "milvus-limit": dag(datastore_read("milvus", {"collection": "c", "limit": 100_000_001}),
                         write("src")),
    "milvus-like-joker": dag(
        datastore_read("milvus", {"collection": "c",
                                  "filter": {"type": "like", "left": "k", "right": "a%"}}),
        write("src"),
    ),
    "milvus-index-unknown": dag(
        vector_read(), datastore_write("milvus", {"collection": "c", "id_column": "k",
                                                  "vector_column": "emb", "dimension": 3,
                                                  "index": "IVF_FLAT"}),
    ),
    "opensearch-majuscules": dag(datastore_read("opensearch", {"index": "Docs"}), write("src")),
    "opensearch-joker": dag(datastore_read("opensearch", {"index": "docs*"}), write("src")),
    "opensearch-upsert-without-id": dag(
        read(), datastore_write("opensearch", {"index": "i", "mode": "upsert"})
    ),
    "opensearch-vector-without-dimension": dag(
        vector_read(), datastore_write("opensearch", {"index": "i", "vector_column": "emb"})
    ),
    "opensearch-field-filter": dag(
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
    """Known structure and vector column as text: EXPLICIT 422 (task, column, type)."""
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
                "id_column": "absent",
                "vector_column": "emb",
                "dimension": 3,
            },
        ),
    )
    response = post(client, body, "pandas")
    assert response.status_code == 400 and "absent" in response.text


def test_vector_writer_with_unknown_schema_is_generated(client):
    """Without an upstream `structure`, the type check is left to the run (`gr._vector`)."""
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
    body = NODES["qdrant-write"]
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
    assert "vector" in response.text and "refused" in response.text


def test_vector_survives_a_parquet_write_in_pandas(client):
    """A vector read from a data store is written to a Parquet file (list of float)."""
    body = dag(vector_read(), write("src", obj={"type": "parquet", "path": "/o"}))
    files = unzip(post(client, body, "pandas").content)
    assert "gr.conform(df_src, " in code_file(files)
