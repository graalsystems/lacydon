# SPDX-License-Identifier: Apache-2.0
"""PostgreSQL CDC → Iceberg `merge` (lot L07 §14, §15, proof F1.7), in Pandas.

`postgres:16-alpine` with `wal_level=logical`; the generated code reads the logical replication stream
(pgoutput) up to the current LSN taken at the start, merges into an Iceberg table (local
pyiceberg SQL catalog: `GRAAL_ICEBERG_CONFIG`, tests only), and only acknowledges the slot at the end
of a successful run. Proofs: the Iceberg state equals the state of the source table; a second run
replays nothing; a failed run does not acknowledge (the next one replays).
"""

import json
import secrets

import psycopg2
import pytest
from testcontainers.core.container import DockerContainer

from tests.e2e_connectors.conftest import LANGUAGES, execute, wait_for

PASSWORD = secrets.token_hex(12)  # drawn at each session: no literal


@pytest.fixture(scope="module")
def postgres():
    container = (
        DockerContainer("postgres:16-alpine")
        .with_env("POSTGRES_PASSWORD", PASSWORD)
        .with_env("POSTGRES_DB", "base")
        .with_exposed_ports(5432)
        .with_command("postgres -c wal_level=logical -c max_replication_slots=4")
    )
    container.start()
    host = container.get_container_host_ip()
    host = "localhost" if host in ("localhost", "127.0.0.1", "0.0.0.0") else host
    port = int(container.get_exposed_port(5432))

    def connect():
        conn = psycopg2.connect(
            host=host, port=port, dbname="base", user="postgres", password=PASSWORD
        )
        conn.autocommit = True
        return conn

    conn = wait_for(connect, timeout=120, what="postgres")
    with conn.cursor() as cur:
        cur.execute(
            "CREATE TABLE products (id INTEGER PRIMARY KEY, nom TEXT, price DOUBLE PRECISION)"
        )
    yield {"host": host, "port": port, "conn": conn}
    conn.close()
    container.stop()


@pytest.fixture(scope="module")
def iceberg(tmp_path_factory):
    folder = tmp_path_factory.mktemp("iceberg")
    config = {
        "type": "sql",
        "uri": f"sqlite:///{folder}/catalogue.db",
        "warehouse": f"file://{folder}/warehouse",
        "namespace": "t_acme",
    }
    (folder / "iceberg.json").write_text(json.dumps(config))
    return folder / "iceberg.json"


def cdc_dag(postgres, failing=False):
    tasks = [
        {
            "id": "flux",
            "type": "read",
            "params": {
                "type": "cdc",
                "connector": {
                    "type": "postgresql_cdc",
                    "options": {
                        "url": f"postgresql://{postgres['host']}",
                        "port": postgres["port"],
                        "db": "base",
                        "user": "postgres",
                        "password": "${secret:db-pass}",
                        "slot": "graal_e2e",
                        "publication": "graal_e2e_pub",
                        "table": "public.products",
                    },
                },
                "structure": [
                    {"name": "id", "type": "int64"},
                    {"name": "nom", "type": "str"},
                    {"name": "price", "type": "double"},
                ],
            },
        },
        {
            "id": "preview",
            "type": "preview",
            "dependency": ["flux"],
            "params": {"limit": 500},
        },
        {
            "id": "without_meta",
            "type": "drop",
            "dependency": ["preview"],
            "params": {"columns": ["_lsn", "_commit_ts", "_table"]},
        },
    ]
    last = "without_meta"
    if failing:
        tasks.append(
            {
                "id": "barriere",
                "type": "expect",
                "dependency": ["without_meta"],
                "params": {"checks": [{"check": "row_count", "max": 0}]},
            }
        )
        last = "barriere"
    tasks.append(
        {
            "id": "fusion",
            "type": "write",
            "dependency": [last],
            "params": {
                "type": "iceberg",
                "connector": {"type": "iceberg", "options": {"table": "products"}},
                "object": {"type": "iceberg", "mode": "merge", "keys": ["id"]},
            },
        }
    )
    return {"id": "e2e-cdc", "tasks": tasks}


def run(client, postgres, iceberg, tmp_path, failing=False):
    env = {"LOWCODE_SECRET_DB_PASS": PASSWORD, "GRAAL_ICEBERG_CONFIG": str(iceberg)}
    return execute(client, cdc_dag(postgres, failing), "pandas", tmp_path, env)


def sql(postgres, *statements):
    with postgres["conn"].cursor() as cur:
        for statement in statements:
            cur.execute(statement)


def source_state(postgres):
    with postgres["conn"].cursor() as cur:
        cur.execute("SELECT id, nom, price FROM products ORDER BY id")
        return [tuple(row) for row in cur.fetchall()]


def iceberg_state(iceberg, monkeypatch_env):
    import importlib.util
    from pathlib import Path

    path = Path(__file__).resolve().parents[2] / "src/etl/dag/runtime/graal_runtime.py"
    spec = importlib.util.spec_from_file_location("graal_runtime_cdc", path)
    gr = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(gr)
    monkeypatch_env.setenv("GRAAL_ICEBERG_CONFIG", str(iceberg))
    frame = gr.iceberg_read(None, "products").sort_values("id")
    return [(int(r.id), r.item_name, float(r.price_value)) for r in frame.itertuples()]


def captured(result):
    return result.lines["GRAAL_PREVIEW"]["row_count_sampled"]


def test_cdc_to_iceberg_merge(client, postgres, iceberg, tmp_path, monkeypatch):
    first = run(client, postgres, iceberg, tmp_path).ok()  # creates publication and slot
    assert captured(first) == 0

    sql(
        postgres,
        "INSERT INTO products VALUES (1, 'Nice', 10), (2, 'Toulon', 20), (3, 'Côte d''Azur', 30)",
        "UPDATE products SET price = 21 WHERE id = 2",
        "DELETE FROM products WHERE id = 3",
        "INSERT INTO products VALUES (4, 'Rennes', 4)",
        "UPDATE products SET nom = 'Rennes-Centre' WHERE id = 4",
    )
    second = run(client, postgres, iceberg, tmp_path).ok()
    preview = second.lines["GRAAL_PREVIEW"]
    names = [c["name"] for c in preview["columns"]]
    ops = [row[names.index("_op")] for row in preview["rows"]]
    assert ops == ["c", "c", "c", "u", "d", "c", "u"]
    assert iceberg_state(iceberg, monkeypatch) == source_state(postgres)
    lineage = second.lines["GRAAL_OPENLINEAGE"]
    assert (
        lineage["inputs"][0]["namespace"]
        == f"postgres://{postgres['host']}:{postgres['port']}"
    )
    assert lineage["inputs"][0]["name"] == "base.public.products"
    assert (
        lineage["outputs"][0]["namespace"] == "iceberg://unknown"
    )  # SQL catalog: no HTTP URI
    assert lineage["outputs"][0]["name"] == "t_acme.products"

    third = run(client, postgres, iceberg, tmp_path).ok()
    assert captured(third) == 0, "the second run replays nothing"

    # A failed run (`error` check) does not acknowledge: the next one replays the change.
    sql(postgres, "INSERT INTO products VALUES (5, 'Lille', 5)")
    failed = run(client, postgres, iceberg, tmp_path, failing=True)
    assert failed.returncode != 0 and "QualityCheckError" in failed.stderr
    assert captured(failed) == 1
    replay = run(client, postgres, iceberg, tmp_path).ok()
    assert captured(replay) == 1
    assert iceberg_state(iceberg, monkeypatch) == source_state(postgres)


@pytest.mark.parametrize("language", LANGUAGES)
def test_iceberg_write_then_read(client, iceberg, language, tmp_path):
    """Iceberg read and write, Pandas and PySpark (PySpark: pyiceberg on the driver)."""
    (tmp_path / "input.csv").write_text(
        "id,ville\n1,Nice\n2,Toulon\n", encoding="utf-8"
    )
    table = f"villes_{language}"
    connector = {"type": "iceberg", "options": {"table": table}}
    env = {"GRAAL_ICEBERG_CONFIG": str(iceberg)}
    write = {
        "id": f"e2e-iceberg-write-{language}",
        "tasks": [
            {
                "id": "read",
                "type": "read",
                "params": {
                    "type": "file",
                    "connector": {"type": "local"},
                    "structure": [
                        {"name": "id", "type": "int64"},
                        {"name": "ville", "type": "str"},
                    ],
                    "object": {
                        "type": "csv",
                        "header": True,
                        "path": str(tmp_path / "input"),
                    },
                },
            },
            {
                "id": "table",
                "type": "write",
                "dependency": ["read"],
                "params": {
                    "type": "iceberg",
                    "connector": connector,
                    "object": {"type": "iceberg"},
                },
            },
        ],
    }
    execute(client, write, language, tmp_path, env).ok()
    execute(
        client, write, language, tmp_path, env
    ).ok()  # append: the rows twice
    read = {
        "id": f"e2e-iceberg-read-{language}",
        "tasks": [
            {
                "id": "table",
                "type": "read",
                "params": {"type": "iceberg", "connector": connector},
            },
            {
                "id": "output",
                "type": "write",
                "dependency": ["table"],
                "params": {
                    "type": "file",
                    "connector": {"type": "local"},
                    "object": {"type": "json", "path": str(tmp_path / "output")},
                },
            },
        ],
    }
    run = execute(client, read, language, tmp_path, env).ok()
    import pandas as pd

    out = tmp_path / "output.json"
    files = sorted(out.glob("part-*.json")) if out.is_dir() else [out]
    frame = pd.concat([pd.read_json(f, lines=True) for f in files])
    assert sorted(frame["ville"].tolist()) == ["Nice", "Nice", "Toulon", "Toulon"]
    assert run.lines["GRAAL_OPENLINEAGE"]["inputs"][0]["name"] == f"t_acme.{table}"
