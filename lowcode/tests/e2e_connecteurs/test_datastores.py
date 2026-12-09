# SPDX-License-Identifier: Apache-2.0
"""Magasins gérés non SQL (ADR 0120 §4, 2026-11-14) contre de vrais serveurs (Testcontainers) :
Qdrant, OpenSearch, Neo4j Community 5, Milvus standalone.

Pour chaque moteur et chaque langage (Pandas, PySpark par Pandas sur le driver), le code généré par
la vraie route est extrait et exécuté (`python src/code.py`) avec les SEULES variables d'une liaison
de connexion (`LOWCODE_CONN_<ID>_*`, ce que graal-api posera) : écriture depuis un CSV local (vecteur
converti par `cast`), puis relecture vers un Parquet local, comparée à la source. Les secrets sont
tirés à chaque session (aucun littéral).

    uv run --group e2e --group spark pytest tests/e2e_connecteurs -m connecteurs -k datastores -v
"""

import base64
import json
import secrets
import time
import urllib.error
import urllib.request
import uuid
from pathlib import Path

import pandas as pd
import pytest
from testcontainers.core.container import DockerContainer

from etl.dag.codegen import connection_env_prefix
from tests.e2e_connecteurs.conftest import (
    LANGUAGES,
    docker_available,
    execute,
    wait_for,
)

pytestmark = pytest.mark.skipif(not docker_available(), reason="Docker absent")

IMAGES = {
    "qdrant": "qdrant/qdrant:v1.13.6",
    "opensearch": "opensearchproject/opensearch:2.19.1",
    "neo4j": "neo4j:5.26-community",
    "milvus": "milvusdb/milvus:v2.5.10",
}
ROWS = [
    (1, "Nice", [0.1, 0.2, 0.3]),
    (2, "L'Isle-sur-la-Sorgue", [0.4, 0.5, 0.6]),
    (3, "Toulon", [0.7, 0.8, 0.9]),
    (4, "Rennes", [1.0, 0.0, 0.5]),
    (5, "Brest", [0.25, 0.75, 0.125]),
]


def host_of(container):
    host = container.get_container_host_ip()
    return "localhost" if host in ("localhost", "127.0.0.1", "0.0.0.0") else host


def binding(base_url, host, port, user, password):
    """Les variables d'une liaison de connexion, comme graal-api les posera dans le pod."""
    connection = str(uuid.uuid4())
    prefix = connection_env_prefix(connection)
    return connection, {
        f"{prefix}_BASE_URL": base_url,
        f"{prefix}_HOST": host,
        f"{prefix}_PORT": str(port),
        f"{prefix}_USER": user,
        f"{prefix}_PASSWORD": password,
        f"{prefix}_SSLROOTCERT": "",
    }


def http(method, url, body=None, headers=None, expect=(200,)):
    data = None if body is None else json.dumps(body).encode()
    request = urllib.request.Request(url, data=data, method=method)
    request.add_header("Content-Type", "application/json")
    for key, value in (headers or {}).items():
        request.add_header(key, value)
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            status, text = response.status, response.read().decode()
    except urllib.error.HTTPError as error:
        status, text = error.code, error.read().decode()
    if status not in expect:
        raise RuntimeError(f"{method} {url} : HTTP {status} {text[:300]}")
    return json.loads(text) if text else None


def start(container, port):
    container.start()
    return host_of(container), int(container.get_exposed_port(port))


# ── Conteneurs ────────────────────────────────────────────────────────────────


@pytest.fixture(scope="module")
def qdrant():
    key = secrets.token_hex(16)
    container = (
        DockerContainer(IMAGES["qdrant"])
        .with_exposed_ports(6333)
        .with_env("QDRANT__SERVICE__API_KEY", key)
    )
    host, port = start(container, 6333)
    base = f"http://{host}:{port}"
    wait_for(lambda: http("GET", base + "/collections", headers={"api-key": key}),
             timeout=120, what="qdrant")  # fmt: skip
    yield binding(base, host, port, "", key)
    container.stop()


@pytest.fixture(scope="module")
def opensearch():
    container = (
        DockerContainer(IMAGES["opensearch"])
        .with_exposed_ports(9200)
        .with_env("discovery.type", "single-node")
        .with_env("DISABLE_SECURITY_PLUGIN", "true")
        .with_env("DISABLE_INSTALL_DEMO_CONFIG", "true")
        .with_env("OPENSEARCH_JAVA_OPTS", "-Xms512m -Xmx512m")
    )
    host, port = start(container, 9200)
    base = f"http://{host}:{port}"
    wait_for(lambda: http("GET", base + "/_cluster/health?wait_for_status=yellow&timeout=5s"),
             timeout=240, what="opensearch")  # fmt: skip
    # Plugin de sécurité désactivé dans le conteneur de test : l'en-tête Basic est envoyé (le
    # module ne sait pas que le serveur l'ignore) — l'authentification n'est PAS éprouvée ici.
    yield binding(base, host, port, "graal_rw", secrets.token_hex(12))
    container.stop()


@pytest.fixture(scope="module")
def neo4j():
    password = secrets.token_hex(12)
    container = (
        DockerContainer(IMAGES["neo4j"])
        .with_exposed_ports(7474)
        .with_env("NEO4J_AUTH", f"neo4j/{password}")
        .with_env("NEO4J_server_memory_heap_max__size", "512m")
        .with_env("NEO4J_server_memory_pagecache_size", "128m")
    )
    host, port = start(container, 7474)
    base = f"http://{host}:{port}"
    token = base64.b64encode(f"neo4j:{password}".encode()).decode()
    wait_for(
        lambda: http("POST", base + "/db/neo4j/query/v2", {"statement": "RETURN 1"},
                     {"Authorization": f"Basic {token}"}, expect=(200, 202)),
        timeout=240, what="neo4j",
    )  # fmt: skip
    yield binding(base, host, port, "neo4j", password)
    container.stop()


EMBED_ETCD = """listen-client-urls: http://0.0.0.0:2379
advertise-client-urls: http://0.0.0.0:2379
quota-backend-bytes: 4294967296
auto-compaction-mode: revision
auto-compaction-retention: '1000'
"""
MILVUS_USER = "common:\n  security:\n    authorizationEnabled: true\n"


@pytest.fixture(scope="module")
def milvus(tmp_path_factory):
    configs = tmp_path_factory.mktemp("milvus")
    (configs / "embedEtcd.yaml").write_text(EMBED_ETCD)
    (configs / "user.yaml").write_text(MILVUS_USER)
    for path in (configs, configs / "embedEtcd.yaml", configs / "user.yaml"):
        path.chmod(0o755 if path.is_dir() else 0o644)
    container = (
        DockerContainer(IMAGES["milvus"])
        .with_exposed_ports(19530, 9091)
        .with_env("ETCD_USE_EMBED", "true")
        .with_env("ETCD_DATA_DIR", "/var/lib/milvus/etcd")
        .with_env("ETCD_CONFIG_PATH", "/milvus/configs/embedEtcd.yaml")
        .with_env("COMMON_STORAGETYPE", "local")
        .with_volume_mapping(
            str(configs / "embedEtcd.yaml"), "/milvus/configs/embedEtcd.yaml"
        )
        .with_volume_mapping(str(configs / "user.yaml"), "/milvus/configs/user.yaml")
        .with_kwargs(security_opt=["seccomp:unconfined"])
        .with_command("milvus run standalone")
    )
    host, port = start(container, 19530)
    health = int(container.get_exposed_port(9091))
    base = f"http://{host}:{port}"

    def ready():
        with urllib.request.urlopen(
            f"http://{host}:{health}/healthz", timeout=10
        ) as answer:
            assert answer.status == 200

    wait_for(ready, timeout=420, every=5, what="milvus")
    # Mot de passe de `root` (« Milvus » par défaut, documenté) remplacé par une valeur tirée.
    password = secrets.token_hex(12)
    default = "Milvus"
    answer = http(
        "POST", base + "/v2/vectordb/users/update_password",
        {"userName": "root", "password": default, "newPassword": password},
        {"Authorization": f"Bearer root:{default}"},
    )  # fmt: skip
    assert answer.get("code") == 0, answer
    yield binding(base, host, port, "root", password)
    container.stop()


# ── DAG ───────────────────────────────────────────────────────────────────────


def source_csv(directory: Path) -> Path:
    frame = pd.DataFrame(
        {
            "id": [r[0] for r in ROWS],
            "titre": [r[1] for r in ROWS],
            "emb": [json.dumps(r[2]) for r in ROWS],
        }
    )
    path = directory / "entree.csv"
    frame.to_csv(path, index=False)
    return path


def csv_read(path: Path, columns):
    return {
        "id": "csv",
        "type": "read",
        "params": {
            "type": "file",
            "connector": {"type": "local"},
            "structure": [{"name": n, "type": t} for n, t in columns],
            "object": {
                "type": "csv",
                "header": True,
                "path": str(path)[: -len(".csv")],
            },
        },
    }


def cast_vector():
    return {
        "id": "vec",
        "type": "cast",
        "dependency": ["csv"],
        "params": {"columns": [{"name": "emb", "type": "vector"}]},
    }


def store_write(kind, connection, obj, dependency="vec"):
    return {
        "id": "ecriture",
        "type": "write",
        "dependency": [dependency],
        "params": {
            "type": kind,
            "connector": {"type": kind, "options": {"connection": connection}},
            "object": obj,
        },
    }


def store_read(kind, connection, obj, structure):
    return {
        "id": "lecture",
        "type": "read",
        "params": {
            "type": kind,
            "connector": {"type": kind, "options": {"connection": connection}},
            "object": obj,
            "structure": [{"name": n, "type": t} for n, t in structure],
        },
    }


def parquet_write(path: Path, dependency="lecture"):
    return {
        "id": "sortie",
        "type": "write",
        "dependency": [dependency],
        "params": {
            "type": "file",
            "connector": {"type": "local"},
            "object": {"type": "parquet", "path": str(path)},
        },
    }


def read_back(path: Path) -> pd.DataFrame:
    target = Path(str(path) + ".parquet")
    return pd.read_parquet(target).sort_values("id").reset_index(drop=True)


def vectors_equal(found, expected):
    assert len(found) == len(expected)
    for got, want in zip(found, expected):
        assert list(got) == pytest.approx(want, rel=1e-6)


def run_pair(client, tmp_path, language, env, write_dag, read_dag):
    started = time.monotonic()
    first = execute(client, write_dag, language, tmp_path, env).ok()
    second = execute(client, read_dag, language, tmp_path, env).ok()
    lineage = second.lines.get("GRAAL_OPENLINEAGE")
    return first, second, lineage, time.monotonic() - started


VECTOR_STRUCTURE = (("id", "int64"), ("titre", "str"), ("emb", "vector"))


# ── Tests ─────────────────────────────────────────────────────────────────────


@pytest.mark.parametrize("language", LANGUAGES)
def test_datastores_qdrant_round_trip(client, qdrant, tmp_path, language):
    connection, env = qdrant
    collection = f"docs_{language}"
    write_dag = {
        "id": f"e2e-qdrant-ecriture-{language}",
        "tasks": [
            csv_read(source_csv(tmp_path), (("id", "int64"), ("titre", "str"), ("emb", "str"))),
            cast_vector(),
            store_write("qdrant", connection, {
                "collection": collection, "id_column": "id", "vector_column": "emb",
                "dimension": 3, "distance": "Cosine", "batch_size": 2}),
        ],
    }  # fmt: skip
    out = tmp_path / "sortie"
    read_dag = {
        "id": f"e2e-qdrant-lecture-{language}",
        "tasks": [
            store_read("qdrant", connection, {
                "collection": collection, "with_vectors": True, "vector_column": "emb",
                "filter": {"type": "not", "condition": {"type": "equal", "left": "titre",
                                                        "right": "Rennes"}}},
                VECTOR_STRUCTURE),
            parquet_write(out),
        ],
    }  # fmt: skip
    _, _, lineage, _ = run_pair(client, tmp_path, language, env, write_dag, read_dag)
    frame = read_back(out)
    expected = [r for r in ROWS if r[1] != "Rennes"]
    assert frame["id"].tolist() == [r[0] for r in expected]
    assert frame["titre"].tolist() == [r[1] for r in expected]
    # Cosine : Qdrant NORMALISE les vecteurs à l'écriture ; on compare les directions.
    for got, want in zip(frame["emb"], [r[2] for r in expected]):
        norm = sum(x * x for x in want) ** 0.5
        assert list(got) == pytest.approx([x / norm for x in want], rel=1e-5)
    host, port = (
        env[next(k for k in env if k.endswith("_HOST"))],
        env[next(k for k in env if k.endswith("_PORT"))],
    )
    assert lineage["inputs"][0]["namespace"] == f"qdrant://{host}:{port}"
    assert lineage["inputs"][0]["name"] == collection


@pytest.mark.parametrize("language", LANGUAGES)
def test_datastores_opensearch_round_trip(client, opensearch, tmp_path, language):
    connection, env = opensearch
    index = f"docs-{language}"
    write_dag = {
        "id": f"e2e-opensearch-ecriture-{language}",
        "tasks": [
            csv_read(source_csv(tmp_path), (("id", "int64"), ("titre", "str"), ("emb", "str"))),
            cast_vector(),
            store_write("opensearch", connection, {
                "index": index, "id_column": "id", "mode": "upsert", "vector_column": "emb",
                "dimension": 3, "batch_size": 2}),
        ],
    }  # fmt: skip
    out = tmp_path / "sortie"
    read_dag = {
        "id": f"e2e-opensearch-lecture-{language}",
        "tasks": [
            store_read("opensearch", connection, {
                "index": index,
                "filter": {"type": "or", "conditions": [
                    {"type": "equal", "left": "titre", "right": "L'Isle-sur-la-Sorgue"},
                    {"type": "greater_or_equal", "left": "id", "right": "4"},
                    {"type": "like", "left": "titre", "right": "oulo"}]}},
                VECTOR_STRUCTURE),
            parquet_write(out),
        ],
    }  # fmt: skip
    run_pair(client, tmp_path, language, env, write_dag, read_dag)
    frame = read_back(out)
    expected = [r for r in ROWS if r[0] in (2, 3, 4, 5)]
    assert frame["id"].tolist() == [r[0] for r in expected]
    assert frame["titre"].tolist() == [r[1] for r in expected]
    vectors_equal(frame["emb"], [r[2] for r in expected])


@pytest.mark.parametrize("language", LANGUAGES)
def test_datastores_milvus_round_trip(client, milvus, tmp_path, language):
    connection, env = milvus
    collection = f"docs_{language}"
    write_dag = {
        "id": f"e2e-milvus-ecriture-{language}",
        "tasks": [
            csv_read(source_csv(tmp_path), (("id", "int64"), ("titre", "str"), ("emb", "str"))),
            cast_vector(),
            store_write("milvus", connection, {
                "collection": collection, "id_column": "id", "vector_column": "emb",
                "dimension": 3, "metric": "L2", "index": "HNSW", "mode": "overwrite",
                "batch_size": 2}),
        ],
    }  # fmt: skip
    out = tmp_path / "sortie"
    read_dag = {
        "id": f"e2e-milvus-lecture-{language}",
        "tasks": [
            store_read("milvus", connection, {
                "collection": collection, "output_fields": ["id", "titre", "emb"],
                "filter": {"type": "and", "conditions": [
                    {"type": "greater", "left": "id", "right": "1"},
                    {"type": "not", "condition": {"type": "in", "left": "titre",
                                                  "right": ["Brest", "x\"y"]}}]}},
                VECTOR_STRUCTURE),
            parquet_write(out),
        ],
    }  # fmt: skip
    run_pair(client, tmp_path, language, env, write_dag, read_dag)
    frame = read_back(out)
    expected = [r for r in ROWS if r[0] > 1 and r[1] != "Brest"]
    assert frame["id"].tolist() == [r[0] for r in expected]
    assert frame["titre"].tolist() == [r[1] for r in expected]
    vectors_equal(frame["emb"], [r[2] for r in expected])


def test_datastores_milvus_read_beyond_the_query_window(client, milvus, tmp_path):
    """20 000 lignes relues en entier : au-delà de la fenêtre `offset + limit` ≤ 16 384 de Milvus,
    que la lecture par offset ne savait pas franchir (pagination sur la clé, 2026-11-19). Ids
    écrits dans le désordre : l'ordre des pages vient de Milvus, pas de l'insertion."""
    connection, env = milvus
    total = 20_000
    ids = [(i * 7_919) % total + 1 for i in range(total)]
    source = tmp_path / "beaucoup.csv"
    pd.DataFrame(
        {
            "id": ids,
            "titre": [f"t{i}" for i in ids],
            "emb": [json.dumps([i / total, 0.5, 1.0]) for i in ids],
        }
    ).to_csv(source, index=False)
    write_dag = {
        "id": "e2e-milvus-fenetre-ecriture",
        "tasks": [
            csv_read(source, (("id", "int64"), ("titre", "str"), ("emb", "str"))),
            cast_vector(),
            store_write("milvus", connection, {
                "collection": "docs_fenetre", "id_column": "id", "vector_column": "emb",
                "dimension": 3, "metric": "L2", "index": "AUTOINDEX", "mode": "overwrite",
                "batch_size": 1000}),
        ],
    }  # fmt: skip
    out = tmp_path / "sortie_fenetre"
    read_dag = {
        "id": "e2e-milvus-fenetre-lecture",
        "tasks": [
            store_read("milvus", connection, {
                "collection": "docs_fenetre", "output_fields": ["titre"], "limit": 25_000},
                (("titre", "str"),)),
            parquet_write(out),
        ],
    }  # fmt: skip
    run_pair(client, tmp_path, "pandas", env, write_dag, read_dag)
    frame = pd.read_parquet(Path(str(out) + ".parquet"))
    assert list(frame.columns) == ["titre"]
    assert len(frame) == total and frame["titre"].nunique() == total


@pytest.mark.parametrize("language", LANGUAGES)
def test_datastores_neo4j_nodes_and_relationships(client, neo4j, tmp_path, language):
    connection, env = neo4j
    label = f"Ville_{language}"
    people = tmp_path / "villes.csv"
    pd.DataFrame({"id": [r[0] for r in ROWS], "nom": [r[1] for r in ROWS]}).to_csv(
        people, index=False
    )
    edges = tmp_path / "routes.csv"
    pd.DataFrame(
        {"source": [1, 2, 3, 4], "target": [2, 3, 4, 99], "km": [10, 20, 30, 40]}
    ).to_csv(edges, index=False)
    nodes_dag = {
        "id": f"e2e-neo4j-noeuds-{language}",
        "tasks": [
            csv_read(people, (("id", "int64"), ("nom", "str"))),
            store_write("neo4j", connection, {
                "label": label, "key": "id", "create_constraint": True, "batch_size": 2},
                dependency="csv"),
        ],
    }  # fmt: skip
    edges_dag = {
        "id": f"e2e-neo4j-relations-{language}",
        "tasks": [
            csv_read(edges, (("source", "int64"), ("target", "int64"), ("km", "int64"))),
            store_write("neo4j", connection, {
                "mode": "relationships", "relationship": "ROUTE", "from_label": label,
                "from_key": "id", "to_label": label, "to_key": "id"}, dependency="csv"),
        ],
    }  # fmt: skip
    execute(client, nodes_dag, language, tmp_path, env).ok()
    run = execute(client, edges_dag, language, tmp_path, env).ok()
    assert "1 relation(s) sans extrémité" in run.stderr
    out_nodes, out_edges = tmp_path / "noeuds", tmp_path / "aretes"
    read_nodes = {
        "id": f"e2e-neo4j-lecture-noeuds-{language}",
        "tasks": [
            store_read("neo4j", connection, {"label": label}, (("id", "int64"), ("nom", "str"))),
            parquet_write(out_nodes),
        ],
    }  # fmt: skip
    read_edges = {
        "id": f"e2e-neo4j-lecture-relations-{language}",
        "tasks": [
            store_read("neo4j", connection, {
                "mode": "relationships", "relationship": "ROUTE", "from_label": label,
                "from_key": "id", "to_label": label, "to_key": "id", "properties": ["km"]},
                (("source", "int64"), ("target", "int64"), ("km", "int64"))),
            parquet_write(out_edges),
        ],
    }  # fmt: skip
    execute(client, read_nodes, language, tmp_path, env).ok()
    execute(client, read_edges, language, tmp_path, env).ok()
    nodes = read_back(out_nodes)
    assert nodes["id"].tolist() == [r[0] for r in ROWS]
    assert nodes["nom"].tolist() == [r[1] for r in ROWS]
    found = pd.read_parquet(Path(str(out_edges) + ".parquet")).sort_values("source")
    assert found[["source", "target", "km"]].values.tolist() == [
        [1, 2, 10], [2, 3, 20], [3, 4, 30],
    ]  # fmt: skip
    # Second run des nœuds : MERGE, pas de doublon.
    execute(client, nodes_dag, language, tmp_path, env).ok()
    execute(client, read_nodes, language, tmp_path, env).ok()
    assert len(read_back(out_nodes)) == len(ROWS)


def test_datastores_missing_binding_names_the_connection(client, qdrant, tmp_path):
    connection, env = qdrant
    dag = {
        "id": "e2e-qdrant-sans-liaison",
        "tasks": [
            store_read(
                "qdrant", connection, {"collection": "docs_pandas"}, (("id", "int64"),)
            ),
            parquet_write(tmp_path / "x"),
        ],
    }
    partial = {k: v for k, v in env.items() if not k.endswith("_PASSWORD")}
    run = execute(client, dag, "pandas", tmp_path, partial)
    assert run.returncode != 0
    assert f"connexion {connection}" in run.stderr and "_PASSWORD" in run.stderr
    assert run.lines["GRAAL_OPENLINEAGE"]["eventType"] == "FAIL"
