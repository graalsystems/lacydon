# SPDX-License-Identifier: Apache-2.0
"""CDC PostgreSQL → Iceberg `merge` (lot L07 §14, §15, preuve F1.7), en Pandas.

`postgres:16-alpine` avec `wal_level=logical` ; le code généré lit le flux de réplication logique
(pgoutput) jusqu'au LSN courant pris au départ, fusionne dans une table Iceberg (catalogue SQL
local de pyiceberg : `GRAAL_ICEBERG_CONFIG`, tests seulement), et n'acquitte le slot qu'à la fin
d'un run réussi. Preuves : l'état Iceberg égale l'état de la table source ; un second run ne
rejoue rien ; un run en échec n'acquitte pas (le suivant rejoue).
"""

import json
import secrets

import psycopg2
import pytest
from testcontainers.core.container import DockerContainer

from tests.e2e_connecteurs.conftest import LANGUAGES, execute, wait_for

PASSWORD = secrets.token_hex(12)  # tiré à chaque session : aucun littéral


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
            "CREATE TABLE produits (id INTEGER PRIMARY KEY, nom TEXT, prix DOUBLE PRECISION)"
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
        "warehouse": f"file://{folder}/entrepot",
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
                        "table": "public.produits",
                    },
                },
                "structure": [
                    {"name": "id", "type": "int64"},
                    {"name": "nom", "type": "str"},
                    {"name": "prix", "type": "double"},
                ],
            },
        },
        {
            "id": "apercu",
            "type": "preview",
            "dependency": ["flux"],
            "params": {"limit": 500},
        },
        {
            "id": "sans_meta",
            "type": "drop",
            "dependency": ["apercu"],
            "params": {"columns": ["_lsn", "_commit_ts", "_table"]},
        },
    ]
    last = "sans_meta"
    if failing:
        tasks.append(
            {
                "id": "barriere",
                "type": "expect",
                "dependency": ["sans_meta"],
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
                "connector": {"type": "iceberg", "options": {"table": "produits"}},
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
        cur.execute("SELECT id, nom, prix FROM produits ORDER BY id")
        return [tuple(row) for row in cur.fetchall()]


def iceberg_state(iceberg, monkeypatch_env):
    import importlib.util
    from pathlib import Path

    path = Path(__file__).resolve().parents[2] / "src/etl/dag/runtime/graal_runtime.py"
    spec = importlib.util.spec_from_file_location("graal_runtime_cdc", path)
    gr = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(gr)
    monkeypatch_env.setenv("GRAAL_ICEBERG_CONFIG", str(iceberg))
    frame = gr.iceberg_read(None, "produits").sort_values("id")
    return [(int(r.id), r.nom, float(r.prix)) for r in frame.itertuples()]


def captured(result):
    return result.lines["GRAAL_PREVIEW"]["row_count_sampled"]


def test_cdc_to_iceberg_merge(client, postgres, iceberg, tmp_path, monkeypatch):
    first = run(client, postgres, iceberg, tmp_path).ok()  # crée publication et slot
    assert captured(first) == 0

    sql(
        postgres,
        "INSERT INTO produits VALUES (1, 'Nice', 10), (2, 'Toulon', 20), (3, 'Côte d''Azur', 30)",
        "UPDATE produits SET prix = 21 WHERE id = 2",
        "DELETE FROM produits WHERE id = 3",
        "INSERT INTO produits VALUES (4, 'Rennes', 4)",
        "UPDATE produits SET nom = 'Rennes-Centre' WHERE id = 4",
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
    assert lineage["inputs"][0]["name"] == "base.public.produits"
    assert (
        lineage["outputs"][0]["namespace"] == "iceberg://inconnu"
    )  # catalogue SQL : pas d'URI HTTP
    assert lineage["outputs"][0]["name"] == "t_acme.produits"

    third = run(client, postgres, iceberg, tmp_path).ok()
    assert captured(third) == 0, "le second run ne rejoue rien"

    # Un run en échec (contrôle `error`) n'acquitte pas : le suivant rejoue le changement.
    sql(postgres, "INSERT INTO produits VALUES (5, 'Lille', 5)")
    failed = run(client, postgres, iceberg, tmp_path, failing=True)
    assert failed.returncode != 0 and "QualityCheckError" in failed.stderr
    assert captured(failed) == 1
    replay = run(client, postgres, iceberg, tmp_path).ok()
    assert captured(replay) == 1
    assert iceberg_state(iceberg, monkeypatch) == source_state(postgres)


@pytest.mark.parametrize("language", LANGUAGES)
def test_iceberg_write_then_read(client, iceberg, language, tmp_path):
    """Iceberg en lecture et en écriture, Pandas et PySpark (PySpark : pyiceberg sur le driver)."""
    (tmp_path / "entree.csv").write_text(
        "id,ville\n1,Nice\n2,Toulon\n", encoding="utf-8"
    )
    table = f"villes_{language}"
    connector = {"type": "iceberg", "options": {"table": table}}
    env = {"GRAAL_ICEBERG_CONFIG": str(iceberg)}
    write = {
        "id": f"e2e-iceberg-ecriture-{language}",
        "tasks": [
            {
                "id": "lecture",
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
                        "path": str(tmp_path / "entree"),
                    },
                },
            },
            {
                "id": "table",
                "type": "write",
                "dependency": ["lecture"],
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
    ).ok()  # append : deux fois les lignes
    read = {
        "id": f"e2e-iceberg-lecture-{language}",
        "tasks": [
            {
                "id": "table",
                "type": "read",
                "params": {"type": "iceberg", "connector": connector},
            },
            {
                "id": "sortie",
                "type": "write",
                "dependency": ["table"],
                "params": {
                    "type": "file",
                    "connector": {"type": "local"},
                    "object": {"type": "json", "path": str(tmp_path / "sortie")},
                },
            },
        ],
    }
    run = execute(client, read, language, tmp_path, env).ok()
    import pandas as pd

    out = tmp_path / "sortie.json"
    files = sorted(out.glob("part-*.json")) if out.is_dir() else [out]
    frame = pd.concat([pd.read_json(f, lines=True) for f in files])
    assert sorted(frame["ville"].tolist()) == ["Nice", "Nice", "Toulon", "Toulon"]
    assert run.lines["GRAAL_OPENLINEAGE"]["inputs"][0]["name"] == f"t_acme.{table}"
