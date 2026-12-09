# SPDX-License-Identifier: Apache-2.0
"""Ni mot de passe SQL ni jeton SAS Azure littéral dans un DAG (dette 34, 2026-10-02).

Avant : `password` (connecteur SQL) et `sas_token` (Azure) étaient des littéraux, recopiés dans
le code généré (URL SQLAlchemy, `.option("password", …)`, `.config` Spark, `flink-conf.yaml`,
chaîne de connexion adlfs/Beam), donc dans l'archive, le pod et la définition en base.

Désormais seule une référence `${secret:<id>}` à un secret de la plateforme est acceptée ; le code
généré lit `LOWCODE_SECRET_<ID>` dans son environnement (graal-api l'y pose par le Secret du run).
Un littéral : 422, sans que la réponse le recopie. Les valeurs ci-dessous sont des marqueurs inertes.
"""

import pytest
from fastapi.testclient import TestClient

from etl.dag.codegen import secret_env
from etl.main import app
from tests.unit.dag.codegen_checks import code_file, unzip
from tests.unit.dag.test_injection import dag, read, sql_read, write

LITERAL = "PLACEHOLDER-NOT-A-PASSWORD-0123456789"
REF = "${secret:4f2a9c1e-0b7d-4e55-9a3f-7c2d1e8b6a40}"
ENV = "LOWCODE_SECRET_4F2A9C1E_0B7D_4E55_9A3F_7C2D1E8B6A40"


@pytest.fixture(scope="module")
def client() -> TestClient:
    return TestClient(app)


def post_code(client, body, language):
    return client.post(
        "/tasks/actions", json={"type": "code", "language": language, "dag": body}
    )


def sql_dag(password):
    return dag(sql_read(password=password), write("src"))


def azure_dag(sas_token):
    return dag(
        read(
            connector={
                "type": "azure",
                "options": {
                    "storage_name": "acct",
                    "container": "conteneur",
                    "sas_token": sas_token,
                },
            }
        ),
        write("src"),
    )


def test_env_name_matches_graal_api():
    # Même règle que LowCodeCredentials.secretEnv côté graal-api.
    assert secret_env(REF) == ENV


@pytest.mark.parametrize("language", ["pandas", "pyspark", "dask", "java", "flink"])
@pytest.mark.parametrize(
    "value", [LITERAL, "${LOWCODE_SECRET_X}", "${secret:UPPER}", "${secret:a b}", ""]
)
def test_literal_sql_password_is_refused_without_echo(client, language, value):
    response = post_code(client, sql_dag(value), language)
    assert response.status_code == 422, response.text[:300]
    if value:
        assert value not in response.text


@pytest.mark.parametrize("language", ["pandas", "pyspark", "dask", "java", "beam"])
def test_literal_sas_token_is_refused_without_echo(client, language):
    response = post_code(client, azure_dag(LITERAL), language)
    assert response.status_code == 422, response.text[:300]
    assert LITERAL not in response.text


@pytest.mark.parametrize("language", ["pandas", "pyspark", "java", "flink"])
def test_sql_password_is_read_from_the_environment(client, language):
    response = post_code(client, sql_dag(REF), language)
    assert response.status_code == 200, response.text[:300]
    code = code_file(unzip(response.content))
    assert ENV in code
    assert "${secret:" not in code


@pytest.mark.parametrize("language", ["pandas", "pyspark", "dask", "java", "beam"])
def test_sas_token_is_read_from_the_environment(client, language):
    response = post_code(client, azure_dag(REF), language)
    assert response.status_code == 200, response.text[:300]
    code = code_file(unzip(response.content))
    assert ENV in code
    assert "${secret:" not in code


def test_flink_azure_is_refused(client):
    """Refusé par la route (400, d'avant), et par le visiteur s'il y arrivait (le jeton
    serait en clair dans `flink-conf.yaml`, qui ne lit pas l'environnement)."""
    response = post_code(client, azure_dag(REF), "flink")
    assert response.status_code == 400, response.text[:300]


# ── Revue de sécurité du 2026-10-02 : la destination ne se détourne pas (point 2) ────────────


@pytest.mark.parametrize(
    "url",
    [
        "postgresql://evil.example/x?",
        "postgresql://u:p@db",
        "postgresql://db:5432",
        "postgresql://db/base",
        "http://db",
        "db",
    ],
)
def test_sql_url_is_only_scheme_and_host(client, url):
    body = dag(sql_read(url=url, password=REF), write("src"))
    assert post_code(client, body, "pandas").status_code == 422


@pytest.mark.parametrize("db", ["base?sslmode=disable", "base/x", "a b", ""])
def test_sql_db_is_a_name(client, db):
    body = dag(sql_read(db=db, password=REF), write("src"))
    assert post_code(client, body, "pyspark").status_code == 422


@pytest.mark.parametrize("storage", ["evil.example/x?", "AB", "a" * 25, "acct.blob"])
def test_azure_storage_name_cannot_redirect_the_token(client, storage):
    body = dag(
        read(
            connector={
                "type": "azure",
                "options": {
                    "storage_name": storage,
                    "container": "conteneur",
                    "sas_token": REF,
                },
            }
        ),
        write("src"),
    )
    assert post_code(client, body, "pandas").status_code == 422


# ── Point 6 : le mot de passe n'est dans aucune chaîne d'URL ───────────────────────────────


@pytest.mark.parametrize("language", ["pandas"])
def test_sqlalchemy_url_is_built_without_the_password_in_a_string(client, language):
    from tests.unit.dag.codegen_checks import py_strings

    response = post_code(client, sql_dag(REF), language)
    assert response.status_code == 200, response.text[:300]
    code = code_file(unzip(response.content))
    assert "sa.engine.URL.create(drivername='postgresql+psycopg2'" in code
    assert f"password=os.environ['{ENV}']" in code
    assert not any("password" in value for value in py_strings(code)), (
        "plus d'URL `?password=`"
    )


def test_dask_sql_is_refused(client):
    """Revue du 2026-10-02 (11) : read_sql_table / to_sql de Dask veulent une chaîne d'URI, gardée
    dans le graphe de tâches avec le mot de passe."""
    response = post_code(client, sql_dag(REF), "dask")
    assert response.status_code == 422, response.text[:300]
    assert "Dask" in response.text


def test_pyspark_redacts_secrets_from_its_configuration(client):
    """Revue du 2026-10-02 (13) : le jeton SAS ne sort ni dans l'onglet Environment ni dans l'event log."""
    response = post_code(client, azure_dag(REF), "pyspark")
    assert response.status_code == 200, response.text[:300]
    assert "spark.redaction.regex" in code_file(unzip(response.content))


def test_beam_connection_string_names_the_sas_token(client):
    """Revue du 2026-10-02 (14) : `;SharedAccessSignature=` précède le jeton."""
    response = post_code(client, azure_dag(REF), "beam")
    assert response.status_code == 200, response.text[:300]
    assert ";SharedAccessSignature=' + os.environ['" + ENV + "']" in code_file(
        unzip(response.content)
    )


@pytest.mark.parametrize("language", ["pyspark", "java"])
def test_jdbc_custom_schema_uses_spark_ddl_types(client, language):
    """Mesuré sur k3d le 2026-10-02 : `double` devenait DECIMAL (decimal(10,0) : 12.5 relu 13)."""
    body = dag(sql_read(password=REF), write("src"))
    body["tasks"][0]["params"]["structure"] = [
        {"name": "id", "type": "int32"},
        {"name": "r", "type": "str"},
        {"name": "c", "type": "double"},
        {"name": "b", "type": "bool"},
    ]
    response = post_code(client, body, language)
    assert response.status_code == 200, response.text[:300]
    code = code_file(unzip(response.content))
    assert "`c` DOUBLE" in code and "`b` BOOLEAN" in code and "`id` INT" in code
    assert "DECIMAL" not in code


# ── Lot L07 (2026-10-10) : SFTP, API REST, CDC ─────────────────────────────────────────────


def sftp_dag(**credential):
    from tests.unit.dag.test_injection import sftp_connector

    connector = sftp_connector()
    connector["options"].pop("password")
    connector["options"].update(credential)
    return dag(read(connector=connector), write("src"))


def http_dag(auth):
    from tests.unit.dag.test_injection import http_read

    return dag(http_read({"auth": auth}), write("src"))


def cdc_dag(password):
    from tests.unit.dag.test_injection import cdc_read

    return dag(cdc_read(password=password), write("src"))


SECRET_CASES = {
    "sftp-password": lambda v: sftp_dag(password=v),
    "sftp-private-key": lambda v: sftp_dag(private_key=v),
    "http-bearer": lambda v: http_dag({"type": "bearer", "token": v}),
    "http-header": lambda v: http_dag(
        {"type": "header", "header": "X-Api-Key", "token": v}
    ),
    "http-basic": lambda v: http_dag({"type": "basic", "username": "u", "password": v}),
    "cdc-password": cdc_dag,
}


@pytest.mark.parametrize("language", ["pandas", "pyspark"])
@pytest.mark.parametrize("case", list(SECRET_CASES))
@pytest.mark.parametrize(
    "value", [LITERAL, "${LOWCODE_SECRET_X}", "${secret:UPPER}", ""]
)
def test_l07_literal_secret_is_refused_without_echo(client, language, case, value):
    response = post_code(client, SECRET_CASES[case](value), language)
    assert response.status_code == 422, response.text[:300]
    if value:
        assert value not in response.text


@pytest.mark.parametrize("language", ["pandas", "pyspark"])
@pytest.mark.parametrize("case", list(SECRET_CASES))
def test_l07_secret_is_read_from_the_environment(client, language, case):
    response = post_code(client, SECRET_CASES[case](REF), language)
    assert response.status_code == 200, response.text[:300]
    code = code_file(unzip(response.content))
    assert f"os.environ['{ENV}']" in code
    assert "${secret:" not in code


def test_sftp_needs_exactly_one_credential(client):
    both = sftp_dag(password=REF, private_key=REF)
    none = sftp_dag()
    for body in (both, none):
        response = post_code(client, body, "pandas")
        assert response.status_code == 422
        assert "exactement un" in response.text


def test_sftp_host_key_is_mandatory(client):
    body = sftp_dag(password=REF)
    body["tasks"][0]["params"]["connector"]["options"].pop("host_key")
    assert post_code(client, body, "pandas").status_code == 422


@pytest.mark.parametrize(
    "base_url",
    [
        "https://api.example/v1",
        "https://u:p@api.example",
        "https://api.example?x=1",
        "ftp://api.example",
        "https://api.example:99999",
    ],
)
def test_http_base_url_is_only_scheme_host_port(client, base_url):
    from tests.unit.dag.test_injection import http_read

    body = dag(http_read({"base_url": base_url}), write("src"))
    assert post_code(client, body, "pandas").status_code == 422
