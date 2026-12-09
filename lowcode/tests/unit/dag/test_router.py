# SPDX-License-Identifier: Apache-2.0
from unittest.mock import patch

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from etl.dag.router import router


@pytest.fixture
def empty_dag():
    return {"id": "dag1", "tasks": []}


@pytest.fixture
def mock_get_metadata():
    return [{"name": "column_name", "type": "column_type"}]


@pytest.fixture
def mock_full_dag_check():
    schema = [{"name": "column_name", "type": "column_type"}]
    frameworks = ["pandas", "dask"]
    return schema, frameworks


@pytest.fixture
def low_code_client():
    # TestClient exige une APPLICATION, pas un APIRouter : un routeur seul n'a
    # pas la pile de middlewares que FastAPI installe (« fastapi_middleware_astack
    # not found in request scope »). Le legacy passait le routeur directement —
    # ça ne marchait que par accident sur FastAPI 0.95.
    app = FastAPI()
    app.include_router(router)
    return TestClient(app)


def test_get_task_metadata_valid_response(
    low_code_client: TestClient, mock_get_metadata, empty_dag
):
    with patch("etl.dag.router.get_metadata") as mock_metadata:
        # Set the return value for the mock function
        mock_metadata.return_value = mock_get_metadata

        # Send a POST request to the route with test data
        response = low_code_client.post("/tasks/task1/metadata", json=empty_dag)

        # Assert the response status code and content
        assert response.status_code == 200
        assert response.json() == mock_get_metadata


def test_get_task_metadata_invalid_response(low_code_client: TestClient, empty_dag):
    # Le DAG ne contient pas `task1` : le routeur transforme l'erreur en
    # HTTPException 400. Derrière une vraie application, ce 400 est RENDU au
    # client, il ne remonte pas dans le test — l'ancienne version guettait une
    # exception parce qu'elle testait un APIRouter nu.
    response = low_code_client.post("/tasks/task1/metadata", json=empty_dag)
    assert response.status_code == 400
    assert "task1" in response.json()["detail"]


def test_verify_dag_validity_valid_response(
    low_code_client: TestClient, mock_full_dag_check, empty_dag
):
    with patch("etl.dag.router.full_dag_check") as mock_dag_check:
        # Set the return value for the mock function
        mock_dag_check.return_value = mock_full_dag_check

        # Send a POST request to the route with test data
        response = low_code_client.post(
            "/tasks/actions",
            json={"language": "pandas", "type": "verify", "dag": empty_dag},
        )

        # Assert the response status code and content
        assert response.status_code == 200
        assert response.json()[0] == mock_full_dag_check[0]


def test_verify_dag_validity_invalid_response(low_code_client: TestClient, empty_dag):
    # `tasks` contient des chaînes : pydantic refuse le corps et FastAPI répond
    # 422 (RequestValidationError est interceptée par le gestionnaire par
    # défaut de l'application).
    response = low_code_client.post(
        "/tasks/actions",
        json={
            "language": "pandas",
            "type": "verify",
            "dag": {"id": "dag1", "tasks": ["Hello", "World"]},
        },
    )
    assert response.status_code == 422
