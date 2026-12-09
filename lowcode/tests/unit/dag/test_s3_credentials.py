# SPDX-License-Identifier: Apache-2.0
"""Aucun identifiant S3 littéral dans le code généré (correctif du 2026-09-29).

Avant : `access_key` et `secret_key` du connecteur S3 étaient recopiés dans le code
(storage_options, s3fs, `.config` Spark, `flink-conf.yaml`, options Beam), donc dans
l'archive, le pod qui la télécharge et la définition stockée en base.

Désormais le connecteur ne porte que des RÉFÉRENCES aux noms fixes
(`${AWS_ACCESS_KEY_ID}`, `${AWS_SECRET_ACCESS_KEY}`, `${AWS_SESSION_TOKEN}`), et le code
généré lit l'environnement ; une clé littérale est refusée (422), sans que la réponse la
recopie. Les valeurs ci-dessous sont des marqueurs inertes, pas des secrets.
"""

import ast
import re

import pytest
from fastapi.testclient import TestClient

from etl.dag.schemas.enums import LanguageType
from etl.main import app
from tests.unit.dag.codegen_checks import code_file, java_tokens, unzip

# Un marqueur reconnaissable : s'il réapparaît quelque part, c'est une fuite.
LITERAL = "PLACEHOLDER-NOT-A-KEY-0123456789"
REFERENCES = {
    "access_key": "${AWS_ACCESS_KEY_ID}",
    "secret_key": "${AWS_SECRET_ACCESS_KEY}",
    "session_token": "${AWS_SESSION_TOKEN}",
}
LANGUAGES = [language.value for language in LanguageType]  # les six gèrent S3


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
    """Lecture ET écriture S3 : les deux chemins du code généré."""
    return {
        "id": "s3",
        "tasks": [
            {
                "id": "lire",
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
                "dependency": ["lire"],
                "params": {
                    "type": "file",
                    "object": {"type": "parquet", "path": "curated/sortie"},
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
    """Les noms lus par `os.environ[...]` dans un code Python."""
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
    # Ni la référence recopiée telle quelle, ni une clé de configuration de clé.
    assert "${AWS_" not in everything
    assert not re.search(r"s3\.(access|secret)-key", everything)
    code = code_file(files)
    if language == "duckdb":
        # Le SQL ne porte aucune clé ; le lanceur (figé) les lit dans l'environnement.
        assert "AWS_" not in code
        runner = files["src/code.py"]
        assert "USES_S3 = True" in runner
        assert {"AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY"} <= env_reads_py(runner)
    elif language in ("pandas", "pyspark", "dask", "beam", "polars"):
        assert "import os" in code
        assert {"AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY"} <= env_reads_py(code)
        # Aucune constante du code n'est un identifiant : les clés sont LUES.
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
    else:  # flink : la configuration n'écrit plus aucune clé, la chaîne AWS lit l'env.
        conf = files["conf/flink-conf.yaml"]
        assert "access-key" not in conf and "secret-key" not in conf


def test_flink_pom_has_no_hadoop_dependency(client):
    """Le pom Flink généré, même avec S3, ne tire ni hadoop-client ni hadoop-aws (2026-10-15).

    Le code n'emploie que l'API Table ; S3 passe par le greffon flink-s3-fs-hadoop de l'image.
    Ces dépendances imposaient à jvm-builder un dépôt hors ligne de ~700 Mo et des CVE CRITICAL.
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
    # La réponse ne recopie pas la valeur : elle finirait dans les journaux de graal-api.
    assert LITERAL not in response.text


@pytest.mark.parametrize("field", ["access_key", "secret_key"])
def test_another_environment_name_is_refused(client, field):
    """Les noms sont FIXES : `${GRAAL_IDENTITY_SECRET}` ne lit pas le secret de l'identité."""
    response = post_code(
        client, s3_dag(**{field: "${GRAAL_IDENTITY_SECRET}"}), "pandas"
    )
    assert response.status_code == 422


def test_references_are_the_default(client):
    """Un connecteur S3 sans identifiant lit les noms fixes."""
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
        "https://user:pass@attaquant.example",
        "${OTHER}",
    ],
)
def test_literal_endpoint_is_refused(client, language, endpoint):
    """L'endpoint vient du bucket : un endpoint choisi par le DAG (celui d'un
    attaquant, avec ou sans identifiants dans l'URL) est refusé, sans être recopié."""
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
    """Le moteur n'a que des références : inférer un schéma sur S3 est refusé, nommé."""
    dag = s3_dag()
    del dag["tasks"][0]["params"]["structure"]
    response = client.post("/tasks/lire/metadata", json=dag)
    assert response.status_code in (400, 422), response.text[:300]
    assert "identifiants" in response.text
