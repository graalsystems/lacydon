# SPDX-License-Identifier: Apache-2.0
"""No literal S3 credential in the generated code (fix of 2026-09-29).

Before: `access_key` and `secret_key` of the S3 connector were copied into the code
(storage_options, s3fs, Spark `.config`, `flink-conf.yaml`, Beam options), hence into
the archive, the pod that downloads it and the definition stored in the database.

Now the connector only carries REFERENCES with fixed names
(`${AWS_ACCESS_KEY_ID}`, `${AWS_SECRET_ACCESS_KEY}`, `${AWS_SESSION_TOKEN}`), and the generated
code reads the environment; a literal key is refused (422), without the response copying
it. The values below are inert markers, not secrets.
"""

import ast
import re

import pytest
from fastapi.testclient import TestClient

from etl.dag.schemas.enums import LanguageType
from etl.main import app
from tests.unit.dag.codegen_checks import code_file, java_tokens, unzip

# A recognizable marker: if it reappears anywhere, it is a leak.
LITERAL = "PLACEHOLDER-NOT-A-KEY-0123456789"
REFERENCES = {
    "access_key": "${AWS_ACCESS_KEY_ID}",
    "secret_key": "${AWS_SECRET_ACCESS_KEY}",
    "session_token": "${AWS_SESSION_TOKEN}",
}
LANGUAGES = [language.value for language in LanguageType]  # all six handle S3


def s3_connector(**options) -> dict:
    return {
        "type": "s3",
        "options": {
            "bucket": "energie-demo",
            "access_key": REFERENCES["access_key"],
            "secret_key": REFERENCES["secret_key"],
            "endpoint": "${AWS_ENDPOINT_URL}",
            **options,
        },
    }


def s3_dag(**options) -> dict:
    """S3 read AND write: the two paths of the generated code."""
    return {
        "id": "s3",
        "tasks": [
            {
                "id": "read",
                "type": "read",
                "params": {
                    "type": "file",
                    "object": {"type": "parquet", "path": "raw/eco2mix/part"},
                    "connector": s3_connector(**options),
                    "structure": [
                        {"name": "code_insee_region", "type": "str"},
                        {"name": "conso", "type": "double"},
                    ],
                },
            },
            {
                "id": "ecrire",
                "type": "write",
                "dependency": ["read"],
                "params": {
                    "type": "file",
                    "object": {"type": "parquet", "path": "curated/output"},
                    "connector": s3_connector(**options),
                },
            },
        ],
    }


@pytest.fixture(scope="module")
def client() -> TestClient:
    return TestClient(app)


def post_code(client: TestClient, dag: dict, language: str):
    return client.post(
        "/tasks/actions", json={"type": "code", "language": language, "dag": dag}
    )


def env_reads_py(code: str) -> set:
    """The names read by `os.environ[...]` in Python code."""
    names = set()
    for node in ast.walk(ast.parse(code)):
        if (
            isinstance(node, ast.Subscript)
            and isinstance(node.value, ast.Attribute)
            and node.value.attr == "environ"
            and isinstance(node.slice, ast.Constant)
        ):
            names.add(node.slice.value)
    return names


@pytest.mark.parametrize("language", LANGUAGES)
def test_generated_archive_has_no_literal_credentials(client, language):
    response = post_code(
        client, s3_dag(session_token=REFERENCES["session_token"]), language
    )
    assert response.status_code == 200, response.text[:300]
    files = unzip(response.content)
    everything = "\n".join(files.values())
    # Neither the reference copied as is, nor a key configuration key.
    assert "${AWS_" not in everything
    assert not re.search(r"s3\.(access|secret)-key", everything)
    code = code_file(files)
    if language == "duckdb":
        # The SQL carries no key; the launcher (frozen) reads them from the environment.
        assert "AWS_" not in code
        runner = files["src/code.py"]
        assert "USES_S3 = True" in runner
        assert {"AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY"} <= env_reads_py(runner)
    elif language in ("pandas", "pyspark", "dask", "beam", "polars"):
        assert "import os" in code
        assert {"AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY"} <= env_reads_py(code)
        # No constant of the code is a credential: the keys are READ.
        constants = [
            node.value
            for node in ast.walk(ast.parse(code))
            if isinstance(node, ast.Constant) and isinstance(node.value, str)
        ]
        assert not [c for c in constants if c.startswith("${")]
    elif language == "java":
        tokens = java_tokens(code)
        strings = [text for kind, text in tokens if kind == "STR"]
        assert "AWS_ACCESS_KEY_ID" in strings and "AWS_SECRET_ACCESS_KEY" in strings
        assert 'System.getenv("AWS_ACCESS_KEY_ID")' in code
        assert 'System.getenv("AWS_SECRET_ACCESS_KEY")' in code
    else:  # flink: the configuration no longer writes any key, the AWS chain reads the env.
        conf = files["conf/flink-conf.yaml"]
        assert "access-key" not in conf and "secret-key" not in conf


def test_flink_pom_has_no_hadoop_dependency(client):
    """The generated Flink pom, even with S3, pulls neither hadoop-client nor hadoop-aws (2026-10-15).

    The code only uses the Table API; S3 goes through the flink-s3-fs-hadoop plugin of the image.
    These dependencies forced on jvm-builder an offline repository of ~700 MB and CRITICAL CVEs.
    """
    response = post_code(client, s3_dag(), "flink")
    assert response.status_code == 200, response.text[:300]
    files = unzip(response.content)
    assert "hadoop" not in files["pom.xml"]
    assert "org.apache.hadoop" not in code_file(files)


@pytest.mark.parametrize("language", LANGUAGES)
@pytest.mark.parametrize("field", ["access_key", "secret_key", "session_token"])
def test_literal_credential_is_refused_without_echo(client, language, field):
    response = post_code(client, s3_dag(**{field: LITERAL}), language)
    assert response.status_code == 422
    assert field in response.text
    # The response does not copy the value: it would end up in graal-api's logs.
    assert LITERAL not in response.text


@pytest.mark.parametrize("field", ["access_key", "secret_key"])
def test_another_environment_name_is_refused(client, field):
    """The names are FIXED: `${GRAAL_IDENTITY_SECRET}` does not read the identity's secret."""
    response = post_code(
        client, s3_dag(**{field: "${GRAAL_IDENTITY_SECRET}"}), "pandas"
    )
    assert response.status_code == 422


def test_references_are_the_default(client):
    """An S3 connector without credentials reads the fixed names."""
    dag = s3_dag()
    for task in dag["tasks"]:
        options = task["params"]["connector"]["options"]
        del options["access_key"], options["secret_key"]
    response = post_code(client, dag, "pandas")
    assert response.status_code == 200, response.text[:300]
    code = code_file(unzip(response.content))
    assert {"AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY", "AWS_ENDPOINT_URL"} <= (
        env_reads_py(code)
    )


@pytest.mark.parametrize("language", LANGUAGES)
@pytest.mark.parametrize(
    "endpoint",
    [
        "http://host.k3d.internal:8333",
        "https://user:pass@attacker.example",
        "${OTHER}",
    ],
)
def test_literal_endpoint_is_refused(client, language, endpoint):
    """The endpoint comes from the bucket: an endpoint chosen by the DAG (that of an
    attacker, with or without credentials in the URL) is refused, without being copied."""
    response = post_code(client, s3_dag(endpoint=endpoint), language)
    assert response.status_code == 422
    assert "endpoint" in response.text
    assert endpoint not in response.text


def test_unknown_connector_option_is_refused(client):
    response = post_code(client, s3_dag(path_style=True), "pandas")
    assert response.status_code == 422
    assert "path_style" in response.text


def test_absent_endpoint_reads_nothing_from_the_dag(client):
    dag = s3_dag()
    for task in dag["tasks"]:
        del task["params"]["connector"]["options"]["endpoint"]
    response = post_code(client, dag, "pandas")
    assert response.status_code == 200, response.text[:300]
    code = code_file(unzip(response.content))
    assert "endpoint_url" not in code


def test_engine_cannot_read_a_s3_bucket_for_schema_inference(client):
    """The engine only has references: inferring a schema on S3 is refused, explicitly."""
    dag = s3_dag()
    del dag["tasks"][0]["params"]["structure"]
    response = client.post("/tasks/read/metadata", json=dag)
    assert response.status_code in (400, 422), response.text[:300]
    assert "credentials" in response.text
