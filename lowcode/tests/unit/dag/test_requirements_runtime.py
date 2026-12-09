# SPDX-License-Identifier: Apache-2.0
"""Les dépendances qu'un DAG Pandas « S3 / local, Parquet / CSV » réclame sont TOUTES dans l'image
graal-runtime/python (runtime-images/python/requirements.lock).

Pourquoi (2026-10-01) : le gabarit du run fait `pip install -r requirements.txt` ; graal-run n'a pas de
sortie réseau, et un paquet absent de l'image (fastparquet, jamais importé par le code généré) faisait
attendre pip ~400 s à chaque run low-code sur dev. Ce test refuse qu'une boîte du cœur v1 réclame un
paquet que l'image ne porte pas."""

import io
import re
import zipfile
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from etl.main import app

LOCK = (
    Path(__file__).resolve().parents[4]
    / "runtime-images"
    / "python"
    / "requirements.lock"
)
REFS = {
    "bucket": "energie-demo",
    "access_key": "${AWS_ACCESS_KEY_ID}",
    "secret_key": "${AWS_SECRET_ACCESS_KEY}",
    "endpoint": "${AWS_ENDPOINT_URL}",
}


def image_packages() -> set[str]:
    if not LOCK.exists():
        pytest.skip(f"{LOCK} absent (moteur hors du monorepo)")
    names = re.findall(r"^([A-Za-z0-9_.-]+)==", LOCK.read_text(), re.M)
    return {n.lower().replace("_", "-") for n in names}


def connector(kind: str) -> dict:
    return {"type": "s3", "options": REFS} if kind == "s3" else {"type": "local"}


def dag(kind: str, file_type: str) -> dict:
    path_in = "raw/x" if kind == "s3" else "/workspace/x"
    path_out = "out/y" if kind == "s3" else "/workspace/y"
    return {
        "id": f"{kind}-{file_type}",
        "tasks": [
            {
                "id": "lire",
                "type": "read",
                "params": {
                    "type": "file",
                    "connector": connector(kind),
                    "structure": [{"name": "a", "type": "str"}],
                    "object": {
                        "type": file_type,
                        "path": path_in,
                        **({"header": True} if file_type == "csv" else {}),
                    },
                },
            },
            {
                "id": "ecrire",
                "type": "write",
                "dependency": ["lire"],
                "params": {
                    "type": "file",
                    "connector": connector(kind),
                    "object": {
                        "type": file_type,
                        "path": path_out,
                        **({"header": True} if file_type == "csv" else {}),
                    },
                },
            },
        ],
    }


@pytest.mark.parametrize("kind", ["s3", "local"])
@pytest.mark.parametrize("file_type", ["parquet", "csv"])
def test_pandas_core_requirements_are_in_the_python_runtime_image(
    kind: str, file_type: str
):
    shipped = image_packages()
    response = TestClient(app).post(
        "/tasks/actions",
        json={"type": "code", "language": "pandas", "dag": dag(kind, file_type)},
    )
    assert response.status_code == 200, response.text[:300]
    archive = zipfile.ZipFile(io.BytesIO(response.content))
    wanted = {
        line.strip().lower()
        for line in archive.read("requirements.txt").decode().splitlines()
        if line.strip()
    }
    assert "fastparquet" not in wanted
    assert wanted <= shipped, (
        f"absents de graal-runtime/python : {sorted(wanted - shipped)}"
    )


# ── Magasins gérés non SQL (ADR 0120, 2026-11-14) : REST seulement, AUCUN paquet nouveau ──


def lock_packages(image: str) -> set[str]:
    path = LOCK.parents[1] / image / "requirements.lock"
    if not path.exists():
        pytest.skip(f"{path} absent (moteur hors du monorepo)")
    names = re.findall(r"^([A-Za-z0-9_.-]+)==", path.read_text(), re.M)
    return {n.lower().replace("_", "-") for n in names}


def datastore_dag(kind: str, obj_read: dict, obj_write: dict) -> dict:
    connector = {
        "type": kind,
        "options": {"connection": "0e1d3c4b-5a69-4788-9a0b-1c2d3e4f5061"},
    }
    return {
        "id": f"magasin-{kind}",
        "tasks": [
            {
                "id": "lire",
                "type": "read",
                "params": {"type": kind, "connector": connector, "object": obj_read},
            },
            {
                "id": "ecrire",
                "type": "write",
                "dependency": ["lire"],
                "params": {"type": kind, "connector": connector, "object": obj_write},
            },
        ],
    }


DATASTORES = {
    "neo4j": ({"label": "A"}, {"label": "B", "key": "id"}),
    "qdrant": (
        {"collection": "a", "with_vectors": True},
        {
            "collection": "b",
            "id_column": "id",
            "vector_column": "vector",
            "dimension": 3,
        },
    ),
    "milvus": (
        {"collection": "a"},
        {"collection": "b", "id_column": "id", "vector_column": "v", "dimension": 3},
    ),
    "opensearch": ({"index": "a"}, {"index": "b"}),
}


@pytest.mark.parametrize(
    "image, language", [("python", "pandas"), ("spark-py", "pyspark")]
)
@pytest.mark.parametrize("kind", list(DATASTORES))
def test_datastore_requirements_are_in_the_runtime_images(kind, image, language):
    shipped = lock_packages(image)
    response = TestClient(app).post(
        "/tasks/actions",
        json={
            "type": "code",
            "language": language,
            "dag": datastore_dag(kind, *DATASTORES[kind]),
        },
    )
    assert response.status_code == 200, response.text[:300]
    archive = zipfile.ZipFile(io.BytesIO(response.content))
    wanted = {
        line.strip().lower()
        for line in archive.read("requirements.txt").decode().splitlines()
        if line.strip()
    }
    assert "requests" in wanted
    assert wanted <= shipped, (
        f"absents de graal-runtime/{image} : {sorted(wanted - shipped)}"
    )
