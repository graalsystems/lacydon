# SPDX-License-Identifier: Apache-2.0
"""Code export through `POST /tasks/actions`: the path guarded by the v1 scope.

This file fills the hole that explains why `/code?language=` (DEPRECATED
since 2023-10-31) could never be removed: NO Python test covered
`/tasks/actions`, while the e2e helper was hitting the deprecated route.
See `lowcode/IMPORT.md`, "calling conventions".
"""

import json
import zipfile
from io import BytesIO
from pathlib import Path

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from etl.dag.router import router

DAG_FILE = Path("tests/e2e/resources/dags/local_con.json")


@pytest.fixture(scope="module")
def client() -> TestClient:
    app = FastAPI()
    app.include_router(router)
    return TestClient(app)


@pytest.fixture(scope="module")
def sample_dag() -> dict:
    """Example DAG read(local parquet) -> write(local parquet)."""
    return json.loads(DAG_FILE.read_text())


def test_get_tasks_actions(client: TestClient):
    response = client.get("/tasks/actions")
    assert response.status_code == 200
    assert sorted(response.json()) == ["code", "verify"]


def test_validity_check(client: TestClient, sample_dag: dict):
    response = client.post(
        "/tasks/actions",
        json={"type": "verify", "language": "pandas", "dag": sample_dag},
    )
    assert response.status_code == 200
    schema, frameworks = response.json()
    assert "task1" in schema
    assert "pandas" in frameworks


@pytest.mark.parametrize(
    "language",
    ["pandas", "pyspark", "dask", "beam", "flink", "java"],
)
def test_code_export_returns_a_zip(client: TestClient, sample_dag: dict, language: str):
    """The six DAG -> code visitors return a non-empty archive."""
    response = client.post(
        "/tasks/actions",
        json={"type": "code", "language": language, "dag": sample_dag},
    )

    assert response.status_code == 200
    assert response.headers["content-type"] == "application/zip"

    archive = zipfile.ZipFile(BytesIO(response.content))
    assert archive.testzip() is None
    names = archive.namelist()
    assert names, f"empty archive for {language}"

    # The code file must contain something. `requirements.txt` may be
    # empty for pyspark: the Spark image already brings the runtime, the
    # `requirements` buffer of this visitor deliberately has no prefix.
    code_files = [n for n in names if n.endswith((".py", ".java"))]
    assert code_files, f"no code file for {language} ({names})"
    for name in code_files:
        assert archive.read(name).strip(), f"{name} is empty for {language}"


def test_code_export_pandas_content(client: TestClient, sample_dag: dict):
    """The generated Pandas code does read and write parquet at the DAG's paths."""
    response = client.post(
        "/tasks/actions",
        json={"type": "code", "language": "pandas", "dag": sample_dag},
    )
    archive = zipfile.ZipFile(BytesIO(response.content))
    code = archive.read("src/code.py").decode()

    assert "import pandas as pd" in code
    assert "read_parquet" in code
    assert "/mnt/data/postes-publics-bibliotheques.parquet" in code
    assert "/mnt/result/data.parquet" in code

    # The generated `pyproject.toml` must no longer carry an invalid escape
    # sequence (`'\\.pyi?$'` in a non-raw f-string): Python 3.12+ reports it,
    # Python 3.15 will make it an error.
    pyproject = archive.read("pyproject.toml").decode()
    assert r"include = '\.pyi?$'" in pyproject


def test_code_export_rejects_unknown_language(client: TestClient, sample_dag: dict):
    response = client.post(
        "/tasks/actions",
        json={"type": "code", "language": "cobol", "dag": sample_dag},
    )
    assert response.status_code == 422


def test_task_metadata_on_a_missing_task(client: TestClient, sample_dag: dict):
    response = client.post("/tasks/nope/metadata", json=sample_dag)
    assert response.status_code == 400
