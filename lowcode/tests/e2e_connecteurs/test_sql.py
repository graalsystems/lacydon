# SPDX-License-Identifier: Apache-2.0
"""SQL, cinq SGBD × Pandas et PySpark (lot L07 §1, preuve F1.1) : une table source est créée, le
code généré d'un DAG `read sql → filter → write sql (autre table)` lit le mot de passe dans
`LOWCODE_SECRET_DB_PASS` (référence `${secret:db-pass}`), s'exécute, et la table cible est relue.
"""

import secrets

import pytest
import sqlalchemy as sa
from testcontainers.core.container import DockerContainer

from tests.e2e_connecteurs.conftest import LANGUAGES, execute, jar, wait_for

# Tiré à chaque session (aucun littéral) ; « Aa1_ » satisfait la complexité de SQL Server.
PASSWORD = "Aa1_" + secrets.token_hex(8)
ROWS = [
    (1, "Nice", 12.5),
    (2, "Provence-Alpes-Côte d'Azur", 40.0),
    (3, "Rennes", 3.0),
    (4, "Lille", 10.0),
]
KEPT = {(1, "Nice", 12.5), (2, "Provence-Alpes-Côte d'Azur", 40.0)}

DBMS = {
    "postgresql": {
        "image": "postgres:16-alpine",
        "port": 5432,
        "env": {"POSTGRES_PASSWORD": PASSWORD, "POSTGRES_DB": "base"},
        "user": "postgres",
        "db": "base",
        "driver": "postgresql+psycopg2",
        "text": "VARCHAR(64)",
        "float": "DOUBLE PRECISION",
    },
    "mysql": {
        "image": "mysql:8.4",
        "port": 3306,
        "env": {"MYSQL_ROOT_PASSWORD": PASSWORD, "MYSQL_DATABASE": "base"},
        "user": "root",
        "db": "base",
        "driver": "mysql+pymysql",
        "text": "VARCHAR(64) CHARACTER SET utf8mb4",
        "float": "DOUBLE",
    },
    "mariadb": {
        "image": "mariadb:11",
        "port": 3306,
        "env": {"MARIADB_ROOT_PASSWORD": PASSWORD, "MARIADB_DATABASE": "base"},
        "user": "root",
        "db": "base",
        "driver": "mariadb+pymysql",
        "text": "VARCHAR(64) CHARACTER SET utf8mb4",
        "float": "DOUBLE",
    },
    "sqlserver": {
        "image": "mcr.microsoft.com/mssql/server:2022-latest",
        "port": 1433,
        "env": {"ACCEPT_EULA": "Y", "MSSQL_SA_PASSWORD": PASSWORD},
        "user": "sa",
        "db": "base",
        "driver": "mssql+pytds",
        "text": "NVARCHAR(64)",
        "float": "FLOAT",
    },
    "oracle": {
        "image": "gvenzl/oracle-free:23-slim-faststart",
        "port": 1521,
        "env": {
            "ORACLE_PASSWORD": PASSWORD,
            "APP_USER": "graal",
            "APP_USER_PASSWORD": PASSWORD,
        },
        "user": "graal",
        "db": "FREEPDB1",
        "driver": "oracle+oracledb",
        "text": "VARCHAR2(64 CHAR)",
        "float": "BINARY_DOUBLE",
    },
}


def make_url(spec, host, port, database=None):
    if spec["driver"].startswith("oracle"):
        return sa.engine.URL.create(
            spec["driver"], spec["user"], PASSWORD, host, port,
            query={"service_name": spec["db"]},
        )  # fmt: skip
    return sa.engine.URL.create(
        spec["driver"], spec["user"], PASSWORD, host, port, database or spec["db"]
    )


@pytest.fixture(scope="module", params=list(DBMS))
def database(request):
    name = request.param
    spec = DBMS[name]
    container = DockerContainer(spec["image"]).with_exposed_ports(spec["port"])
    for key, value in spec["env"].items():
        container = container.with_env(key, value)
    container.start()
    request.addfinalizer(container.stop)
    host = container.get_container_host_ip()
    host = "localhost" if host in ("localhost", "127.0.0.1", "0.0.0.0") else host
    port = int(container.get_exposed_port(spec["port"]))

    if name == "sqlserver":
        master = sa.create_engine(
            make_url(spec, host, port, "master"), connect_args={"autocommit": True}
        )
        wait_for(lambda: master.connect().close(), timeout=240, what=name)
        with master.connect() as conn:
            conn.execute(sa.text("CREATE DATABASE base"))
    engine = sa.create_engine(make_url(spec, host, port))
    wait_for(lambda: engine.connect().close(), timeout=600, what=name)
    with engine.begin() as conn:
        conn.execute(
            sa.text(
                f"CREATE TABLE src (id INTEGER, nom {spec['text']}, montant {spec['float']})"
            )
        )
        for row in ROWS:
            conn.execute(
                sa.text("INSERT INTO src (id, nom, montant) VALUES (:i, :n, :m)"),
                {"i": row[0], "n": row[1], "m": row[2]},
            )
    return {"name": name, "host": host, "port": port, "spec": spec, "engine": engine}


def sql_object(database, table, **extra):
    spec = database["spec"]
    return {
        "type": "jdbc",
        "url": f"{database['name']}://{database['host']}",
        "port": str(database["port"]),
        "db": spec["db"],
        "table": table,
        "user": spec["user"],
        "password": "${secret:db-pass}",
        **extra,
    }


def sql_dag(database, language, mode=None):
    extra = {}
    if database["name"] == "sqlserver" and language == "pyspark":
        # mssql-jdbc 12 chiffre par défaut ; le certificat du conteneur est auto-signé.
        extra["ssl_mode"] = "require"
    if database["name"] == "postgresql":
        extra["ssl_mode"] = "disable"  # exerce la traduction de `ssl_mode`
    target = sql_object(database, "dst", **extra)
    if mode:
        target["mode"] = mode
    return {
        "id": f"e2e-sql-{database['name']}",
        "tasks": [
            {
                "id": "lecture",
                "type": "read",
                "params": {
                    "type": "sql",
                    "connector": {"type": "sql"},
                    "object": sql_object(database, "src", **extra),
                },
            },
            {
                "id": "filtre",
                "type": "filter",
                "dependency": ["lecture"],
                "params": {"type": "greater", "left": "montant", "right": "10"},
            },
            {
                "id": "ecriture",
                "type": "write",
                "dependency": ["filtre"],
                "params": {
                    "type": "sql",
                    "connector": {"type": "sql"},
                    "object": target,
                },
            },
        ],
    }


def read_target(database):
    with database["engine"].connect() as conn:
        rows = conn.execute(sa.text("SELECT id, nom, montant FROM dst")).fetchall()
    return [(int(r[0]), r[1], float(r[2])) for r in rows]


@pytest.mark.parametrize("language", LANGUAGES)
def test_read_filter_write(client, database, language, tmp_path):
    env = {"LOWCODE_SECRET_DB_PASS": PASSWORD}
    name = database["name"]
    jars = [jar(name)] if language == "pyspark" else []
    run = execute(client, sql_dag(database, language), language, tmp_path, env, jars)
    run.ok()
    assert set(read_target(database)) == KEPT
    event = run.lines["GRAAL_OPENLINEAGE"]
    assert event["eventType"] == "COMPLETE"
    (output,) = event["outputs"]
    lineage = output["facets"]["columnLineage"]["fields"]
    assert {f["field"].lower() for v in lineage.values() for f in v["inputFields"]} == {
        "id",
        "nom",
        "montant",
    }
    if language == "pandas":
        # Ajout (`mode: append`) : la table cible double.
        again = execute(
            client, sql_dag(database, language, "append"), language, tmp_path, env
        )
        again.ok()
        assert sorted(read_target(database)) == sorted(list(KEPT) * 2)


def test_password_is_never_in_the_archive(client, database, tmp_path):
    from tests.e2e_connecteurs.conftest import generate
    from tests.unit.dag.codegen_checks import unzip

    for language in ("pandas", "pyspark"):
        files = unzip(generate(client, sql_dag(database, language), language))
        assert not any(PASSWORD in content for content in files.values())
