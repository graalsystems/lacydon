# SPDX-License-Identifier: Apache-2.0
"""Export de code par `POST /tasks/actions` — le chemin gardé par le périmètre v1.

Ce fichier comble le trou qui explique pourquoi `/code?language=` (DEPRECATED
depuis 2023-10-31) n'a jamais pu être supprimée : AUCUN test Python ne couvrait
`/tasks/actions`, alors que le helper e2e, lui, tapait la route dépréciée.
Voir `lowcode/IMPORT.md`, « conventions d'appel ».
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
    """DAG d'exemple read(parquet local) -> write(parquet local)."""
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
    """Les six visiteurs DAG -> code rendent une archive non vide."""
    response = client.post(
        "/tasks/actions",
        json={"type": "code", "language": language, "dag": sample_dag},
    )

    assert response.status_code == 200
    assert response.headers["content-type"] == "application/zip"

    archive = zipfile.ZipFile(BytesIO(response.content))
    assert archive.testzip() is None
    names = archive.namelist()
    assert names, f"archive vide pour {language}"

    # Le fichier de code doit porter quelque chose. `requirements.txt` peut être
    # vide pour pyspark : l'image Spark apporte déjà le runtime, le buffer
    # `requirements` de ce visiteur n'a délibérément pas de préfixe.
    code_files = [n for n in names if n.endswith((".py", ".java"))]
    assert code_files, f"aucun fichier de code pour {language} ({names})"
    for name in code_files:
        assert archive.read(name).strip(), f"{name} est vide pour {language}"


def test_code_export_pandas_content(client: TestClient, sample_dag: dict):
    """Le code Pandas généré lit et écrit bien du parquet aux chemins du DAG."""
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

    # La `pyproject.toml` générée ne doit plus porter de séquence d'échappement
    # invalide (`'\\.pyi?$'` dans un f-string non brut) : Python 3.12+ la signale,
    # Python 3.15 en fera une erreur.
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
