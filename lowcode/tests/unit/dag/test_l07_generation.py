# SPDX-License-Identifier: Apache-2.0
"""Generation of the lot L07 nodes (2026-10-10): SQL with five DBMSs, SFTP, HDFS, sas7bdat, JSON,
REST API, Iceberg, PostgreSQL CDC, quality checks, preview; debt 12 (no more
`spark.jars.packages`) and debt 7 (S3 session token under PySpark).

Each node: Pandas and PySpark code that parses (`ast.parse`), with no forbidden call, runtime
module bundled and identical; EXPLICIT refusal in the four other languages; `verify`
returns the propagated schema and the compatible frameworks.
"""

import ast
import json

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from etl.dag.router import router
from etl.dag.runtime import runtime_source
from tests.unit.dag.codegen_checks import (
    RUNTIME_FILE,
    code_file,
    py_forbidden_calls,
    py_shape,
    unzip,
)
from tests.unit.dag.test_injection import (
    FINGERPRINT,
    PAYLOADS,
    cdc_read,
    dag,
    hdfs_connector,
    http_read,
    iceberg_write,
    one,
    read,
    sftp_connector,
    sql_read,
    write,
)

OTHERS = ("dask", "beam", "java", "flink")


@pytest.fixture(scope="module")
def client() -> TestClient:
    app = FastAPI()
    app.include_router(router)
    return TestClient(app)


def post(client, body, language, action="code"):
    return client.post(
        "/tasks/actions", json={"type": action, "language": language, "dag": body}
    )


def generated(client, body, language):
    response = post(client, body, language)
    assert response.status_code == 200, response.text[:500]
    files = unzip(response.content)
    code = code_file(files)
    ast.parse(code)
    assert py_forbidden_calls(code) == []
    assert files[RUNTIME_FILE] == runtime_source()
    assert "import graal_runtime as gr" in code
    return files, code


NODES = {
    "sftp-csv": dag(read(connector=sftp_connector()), write("src")),
    "sftp-write-parquet": dag(
        read(), write("src", obj={"type": "parquet", "path": "/out/x"}, connector=sftp_connector())
    ),
    "sftp-key-privee": dag(
        read(
            connector={
                "type": "sftp",
                "options": {
                    "host": "10.0.0.5",
                    "port": 2222,
                    "username": "graal",
                    "private_key": "${secret:sftp-key}",
                    "host_key": FINGERPRINT,
                },
            }
        ),
        write("src"),
    ),
    "hdfs": dag(
        read(connector=hdfs_connector(user="graal")),
        write("src", connector=hdfs_connector()),
    ),
    "sas7bdat": dag(read(obj={"type": "sas7bdat", "path": "/data/x", "encoding": "latin-1"}), write("src")),
    "sas7bdat-sftp": dag(read(obj={"type": "sas7bdat", "path": "/x"}, connector=sftp_connector()), write("src")),
    "json": dag(
        read(obj={"type": "json", "path": "/in", "lines": False}),
        write("src", obj={"type": "json", "path": "/out"}),
    ),
    "http": dag(
        http_read(
            {"auth": {"type": "bearer", "token": "${secret:api-token}"}},
            params={"lang": "fr"},
            records_path="data.items",
            pagination={"type": "page", "param": "page", "size_param": "per_page", "size": 50},
            max_pages=20,
        ),
        write("src"),
    ),
    "iceberg": dag(
        {
            "id": "src",
            "type": "read",
            "params": {
                "type": "iceberg",
                "connector": {"type": "iceberg", "options": {"table": "clients", "namespace": "t_acme"}},
                "structure": [{"name": "k", "type": "str"}],
            },
        },
        iceberg_write("src"),
    ),
    "cdc": dag(cdc_read(), iceberg_write("src")),
    "expect": one(
        "expect",
        {
            "checks": [
                {"check": "not_null", "column": "k"},
                {"check": "unique", "columns": ["k", "v"], "severity": "warning"},
                {"check": "between", "column": "v", "min": 0},
                {"check": "regex", "column": "k", "pattern": "[a-z]+"},
                {"check": "row_count", "min": 1},
                {"check": "freshness", "column": "v", "max_age_seconds": 3600},
                {"check": "in_set", "column": "k", "values": ["a", 1, True]},
            ]
        },
    ),
    "preview": one("preview", {"limit": 10}),
}  # fmt: skip


@pytest.mark.parametrize("language", ["pandas", "pyspark"])
@pytest.mark.parametrize("name", list(NODES))
def test_new_node_generates_valid_code(client, name, language):
    generated(client, NODES[name], language)


@pytest.mark.parametrize("language", OTHERS)
@pytest.mark.parametrize("name", list(NODES))
def test_new_node_is_refused_by_name_elsewhere(client, name, language):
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


def test_verify_propagates_cdc_columns_and_checks_columns(client):
    response = client.post(
        "/tasks/actions", json={"type": "verify", "dag": NODES["cdc"]}
    )
    schema, _ = response.json()
    assert [c["name"] for c in schema["src"]] == [
        "k",
        "_op",
        "_lsn",
        "_commit_ts",
        "_table",
    ]
    bad = one("expect", {"checks": [{"check": "not_null", "column": "absent"}]})
    response = client.post("/tasks/actions", json={"type": "verify", "dag": bad})
    assert response.status_code == 400
    assert "absent" in response.text


def test_iceberg_merge_needs_keys_known_to_the_schema(client):
    body = dag(read(), iceberg_write("src", keys=["absent"]))
    assert post(client, body, "pandas").status_code == 400
    body["tasks"][1]["params"]["object"].pop("keys")
    assert post(client, body, "pandas").status_code == 422


# ── SQL: five databases ───────────────────────────────────────────────────────────

SQL = {
    "postgresql": ("postgresql+psycopg2", 5432, "jdbc:postgresql://db:5432/base", "org.postgresql.Driver"),
    "mysql": ("mysql+pymysql", 3306, "jdbc:mysql://db:3306/base?permitMysqlScheme", "org.mariadb.jdbc.Driver"),
    "mariadb": ("mariadb+pymysql", 3306, "jdbc:mysql://db:3306/base?permitMysqlScheme", "org.mariadb.jdbc.Driver"),
    "sqlserver": ("mssql+pytds", 1433, "jdbc:sqlserver://db:1433;databaseName=base",
                  "com.microsoft.sqlserver.jdbc.SQLServerDriver"),
    "oracle": ("oracle+oracledb", 1521, "jdbc:oracle:thin:@//db:1521/base", "oracle.jdbc.OracleDriver"),
}  # fmt: skip


def sql_dag(scheme, *, port=None, schema=None, ssl_mode=None, mode=None):
    source = sql_read(url=f"{scheme}://db")
    obj = source["params"]["object"]
    obj.pop("port")
    obj.pop("schema_db")
    if port:
        obj["port"] = port
    if schema:
        obj["schema_db"] = schema
    if ssl_mode:
        obj["ssl_mode"] = ssl_mode
    target = {
        "id": "out",
        "type": "write",
        "dependency": ["src"],
        "params": {
            "type": "sql",
            "connector": {"type": "sql"},
            "object": {**obj, "table": "target", **({"mode": mode} if mode else {})},
        },
    }
    return dag(source, target)


@pytest.mark.parametrize("scheme", list(SQL))
def test_sql_pandas_driver_default_port_and_no_index(client, scheme):
    driver, port, _, _ = SQL[scheme]
    files, code = generated(client, sql_dag(scheme), "pandas")
    assert f"drivername='{driver}'" in code
    assert f"port={port}" in code
    assert "pd.read_sql_table('t', conn, schema=None)" in code
    assert "if_exists='replace', index=False" in code
    assert "index_col" not in code and "index_label" not in code
    if scheme == "oracle":
        assert "database=None, query={'service_name': 'base'}" in code
    requirements = files["requirements.txt"].split()
    assert "sqlalchemy" in requirements


@pytest.mark.parametrize("scheme", list(SQL))
def test_sql_pyspark_jdbc_url_and_driver(client, scheme):
    _, _, url, driver = SQL[scheme]
    _, code = generated(client, sql_dag(scheme, mode="append"), "pyspark")
    assert f"option('url', '{url}')" in code
    assert f"option('driver', '{driver}')" in code
    assert ".mode('append').save()" in code
    assert '.drop("id")' not in code and ".show()" not in code
    assert "spark.jars.packages" not in code


def test_sql_explicit_port_and_schema_are_kept(client):
    _, code = generated(
        client, sql_dag("postgresql", port="6543", schema="ventes"), "pandas"
    )
    assert "port=6543" in code and "schema='ventes'" in code
    _, code = generated(
        client, sql_dag("postgresql", port="6543", schema="ventes"), "pyspark"
    )
    assert "jdbc:postgresql://db:6543/base" in code and "'ventes.t'" in code


@pytest.mark.parametrize(
    "scheme, mode, expected",
    [
        ("postgresql", "require", {"sslmode": "require"}),
        ("postgresql", "verify", {"sslmode": "verify-full"}),
        ("mysql", "require", {"sslMode": "trust"}),
        ("mariadb", "disable", {"sslMode": "disable"}),
        ("sqlserver", "require", {"encrypt": "true", "trustServerCertificate": "true"}),
        ("sqlserver", "verify", {"encrypt": "true", "trustServerCertificate": "false"}),
        ("oracle", "verify", {"oracle.net.ssl_server_dn_match": "true"}),
    ],
)
def test_ssl_mode_becomes_fixed_jdbc_options(client, scheme, mode, expected):
    _, code = generated(client, sql_dag(scheme, ssl_mode=mode), "pyspark")
    for key, value in expected.items():
        assert f".option('{key}', '{value}')" in code
    if scheme == "oracle":
        assert "jdbc:oracle:thin:@tcps://db:1521/base" in code


@pytest.mark.parametrize("scheme", ["postgresql", "mysql", "mariadb", "oracle"])
@pytest.mark.parametrize("mode", ["disable", "require", "verify"])
def test_ssl_mode_pandas_connect_args(client, scheme, mode):
    _, code = generated(client, sql_dag(scheme, ssl_mode=mode), "pandas")
    address = ", 'db', 1521, 'base'" if scheme == "oracle" and mode != "disable" else ""
    assert f"connect_args=gr.sql_connect_args('{scheme}', '{mode}'{address})" in code


def test_sqlserver_pandas_tls_is_refused_by_name(client):
    response = post(client, sql_dag("sqlserver", ssl_mode="require"), "pandas")
    assert response.status_code == 422
    assert "pyOpenSSL" in response.text


@pytest.mark.parametrize("payload", list(PAYLOADS.values()) + ["REQUIRE", "allow"])
def test_ssl_mode_and_write_mode_are_closed_enumerations(client, payload):
    assert (
        post(client, sql_dag("postgresql", ssl_mode=payload), "pandas").status_code
        == 422
    )
    assert (
        post(client, sql_dag("postgresql", mode=payload), "pyspark").status_code == 422
    )


def test_ssl_modes_and_write_modes_share_one_code_shape(client):
    # Pandas: `ssl_mode` is only a literal passed to the runtime module. PySpark emits a
    # number of FIXED options that depends on the mode (closed table of `sql_dialects`).
    shapes = {
        py_shape(generated(client, sql_dag("mysql", ssl_mode=m), "pandas")[1])
        for m in ("disable", "require", "verify")
    }
    assert len(shapes) == 1
    for language in ("pandas", "pyspark"):
        shapes = {
            py_shape(generated(client, sql_dag("mysql", mode=m), language)[1])
            for m in ("overwrite", "append")
        }
        assert len(shapes) == 1


@pytest.mark.parametrize("language", ["java", "flink"])
@pytest.mark.parametrize("scheme", ["mysql", "mariadb", "sqlserver", "oracle"])
def test_jvm_languages_refuse_other_databases(client, language, scheme):
    response = post(client, sql_dag(scheme), language)
    assert response.status_code == 400, response.text[:300]
    assert "UnsupportedTaskError" in response.text


@pytest.mark.parametrize("language", ["java", "flink"])
def test_jvm_postgresql_keeps_its_emission(client, language):
    response = post(client, sql_dag("postgresql", ssl_mode="require"), language)
    assert response.status_code == 200, response.text[:300]
    code = code_file(unzip(response.content))
    assert "jdbc:postgresql://db:5432/base?sslmode=require" in code


# ── Debts 12 and 7: PySpark session ──────────────────────────────────────────


def s3(**options):
    return {
        "type": "s3",
        "options": {
            "bucket": "b",
            "access_key": "${AWS_ACCESS_KEY_ID}",
            "secret_key": "${AWS_SECRET_ACCESS_KEY}",
            "endpoint": "${AWS_ENDPOINT_URL}",
            **options,
        },
    }


def test_pyspark_session_downloads_nothing(client):
    _, code = generated(
        client, dag(read(connector=s3()), write("src", connector=s3())), "pyspark"
    )
    assert "spark.jars.packages" not in code
    assert "jackson" not in code and "hadoop-aws" not in code
    assert "'spark.hadoop.fs.s3a.path.style.access', 'true'" in code
    assert "SimpleAWSCredentialsProvider" in code


def test_pyspark_s3_session_token(client):
    body = dag(read(connector=s3(session_token="${AWS_SESSION_TOKEN}")), write("src"))
    _, code = generated(client, body, "pyspark")
    assert "TemporaryAWSCredentialsProvider" in code
    assert (
        "'spark.hadoop.fs.s3a.session.token', os.environ['AWS_SESSION_TOKEN']" in code
    )
    assert "Implementer" not in code


# ── Emitted forms ─────────────────────────────────────────────────────────────


def test_sftp_storage_options_pin_the_host_key(client):
    _, code = generated(client, NODES["sftp-csv"], "pandas")
    assert "pd.read_csv('graalsftp://sftp.example:22/data/in.csv'" in code
    assert f"host_key='{FINGERPRINT}'" in code
    assert "password=os.environ['LOWCODE_SECRET_SFTP_PASS']" in code
    assert "AutoAddPolicy" not in code


def test_pyspark_sftp_goes_through_pandas_on_the_driver(client):
    _, code = generated(client, NODES["sftp-csv"], "pyspark")
    assert "pdf_src = pd.read_csv('graalsftp://" in code
    assert "df_src = gr.spark_from_pandas(spark, pdf_src," in code
    _, code = generated(client, NODES["sftp-write-parquet"], "pyspark")
    assert "pdf_src = gr.spark_to_pandas(df_src)" in code
    assert "pdf_src.to_parquet('graalsftp://sftp.example:22/out/x.parquet'" in code


def test_hdfs_paths(client):
    _, code = generated(client, NODES["hdfs"], "pandas")
    assert "'webhdfs://nn.example:9870/data/in.csv'" in code
    assert "storage_options={'user': 'graal'}" in code
    _, code = generated(client, NODES["hdfs"], "pyspark")
    assert "'hdfs://nn.example:8020/data/in.csv'" in code


def test_hdfs_kerberos(client):
    """ADR 0105, H1: the run ticket, neither keytab nor client principal in the generated code."""
    body = dag(
        read(
            connector=hdfs_connector(
                kerberos=True, service_principal="nn/_HOST@EXAMPLE.COM"
            )
        ),
        write("src", connector=hdfs_connector(kerberos=True)),
    )
    files, code = generated(client, body, "pandas")
    assert "storage_options={'kerberos': True}" in code
    assert "requests-kerberos" in files["requirements.txt"]
    _, code = generated(client, body, "pyspark")
    assert ".config('spark.hadoop.hadoop.security.authentication', 'kerberos')" in code
    assert (
        ".config('spark.hadoop.dfs.namenode.kerberos.principal', 'nn/_HOST@EXAMPLE.COM')"
        in code
    )
    assert "keytab" not in code.lower()


def test_hdfs_kerberos_refusals(client):
    for options in (
        {"kerberos": True, "user": "graal"},
        {"service_principal": "nn/_HOST@EXAMPLE.COM"},
        {"kerberos": True, "service_principal": "nn/_HOST@EXAMPLE.COM'); import os; ("},
        {"kerberos": "oui"},
    ):
        body = dag(read(connector=hdfs_connector(**options)), write("src"))
        response = post(client, body, "pandas")
        assert response.status_code == 422, (options, response.text[:300])


def test_http_read_call(client):
    _, code = generated(client, NODES["http"], "pandas")
    assert (
        "pd.json_normalize(gr.http_read(base_url='https://api.example', path='/v1/items'"
        in code
    )
    assert "'token': os.environ['LOWCODE_SECRET_API_TOKEN']" in code
    assert "max_pages=20" in code


def test_lineage_plan_is_a_literal(client):
    _, code = generated(client, NODES["cdc"], "pandas")
    tree = ast.parse(code)
    calls = [
        node
        for node in ast.walk(tree)
        if isinstance(node, ast.Call)
        and isinstance(node.func, ast.Attribute)
        and node.func.attr == "start"
    ]
    assert len(calls) == 1
    plan = ast.literal_eval(calls[0].args[1])
    assert plan[0]["dataset"] == {
        "namespace": "postgres://db:5432",
        "name": "base.public.t",
    }
    assert plan[0]["map"]["_op"] == []
    assert plan[1]["exclude"] == ["_op"]
    assert json.dumps(plan)


def test_sql_read_with_every_column_type_generates_pyspark(client):
    """A PySpark SQL read that declares `int64` (DAG type) generated a `ValueError`: the
    JDBC `customSchema` did not know BIGINT."""
    task = sql_read()
    task["params"]["structure"] = [
        {"name": n, "type": t}
        for n, t in (
            ("a", "int32"),
            ("b", "int64"),
            ("c", "str"),
            ("d", "bool"),
            ("e", "double"),
        )
    ]
    _, source = generated(client, dag(task, write("src")), "pyspark")
    assert "`b` BIGINT" in source
    assert "`a` INT" in source
