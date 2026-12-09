# SPDX-License-Identifier: Apache-2.0
from typing import Dict, List

import pytest
from _pytest.monkeypatch import MonkeyPatch

from etl.custom_exceptions import InternalError
from etl.dag import service
from etl.dag.schemas.dag import Dag
from etl.dag.schemas.tasks import ReadTask
from tests.unit.dag import test_invalid_dags, test_valid_dags


@pytest.mark.parametrize(
    "dag, expected_structure",
    [
        # Write Task
        (test_valid_dags.read_write_dag(), test_valid_dags.unchanged_read_structure()),
        # Rename Task
        (test_valid_dags.read_rename_dag(), test_valid_dags.read_rename_structure()),
        # Join Task
        (test_valid_dags.read_join_dag(), test_valid_dags.read_join_structure()),
        # Drop Task
        (test_valid_dags.read_drop_dag(), test_valid_dags.read_drop_structure()),
        # Distinct Task
        (
            test_valid_dags.read_distinct_dag(),
            test_valid_dags.unchanged_read_structure(),
        ),
        # Order Task
        (test_valid_dags.read_order_dag(), test_valid_dags.unchanged_read_structure()),
        # Aggregation Task
        (
            test_valid_dags.read_aggregation_dag(),
            test_valid_dags.read_aggregation_structure(),
        ),
        # Print Task
        (test_valid_dags.read_print_dag(), test_valid_dags.unchanged_read_structure()),
        # Filter Task
        (test_valid_dags.read_filter_dag(), test_valid_dags.unchanged_read_structure()),
        # PredictionModel Task
        (
            test_valid_dags.read_predict_model_dag(),
            test_valid_dags.prediction_read_structure(),
        ),
        # TrainModel Task
        (
            test_valid_dags.read_train_model_dag(),
            test_valid_dags.unchanged_read_structure(),
        ),
    ],
    ids=[
        "Valid Write",
        "Valid Rename",
        "Valid Join",
        "Valid Drop",
        "Valid Distinct",
        "Valid Order",
        "Valid Aggregation",
        "Valid Print",
        "Valid Filter",
        "Valid Predict Model",
        "Valid Train Model",
    ],
)
def test_verify_schema_valid_dag(dag: Dag, expected_structure: Dict[str, Dict]):
    tasks_schema = service.verify_schema(dag)
    assert tasks_schema == expected_structure


@pytest.mark.parametrize(
    "dag, expected_exception",
    [
        # Rename Task
        (test_invalid_dags.read_rename_dag(), test_invalid_dags.rename_exception()),
        # Join Task
        (test_invalid_dags.read_join_dag(), test_invalid_dags.join_exception()),
        # Drop Task
        (test_invalid_dags.read_drop_dag(), test_invalid_dags.drop_exception()),
        # Distinct Task
        (test_invalid_dags.read_distinct_dag(), test_invalid_dags.distinct_exception()),
        # Order Task
        (test_invalid_dags.read_order_dag(), test_invalid_dags.order_exception()),
        # Aggregation Task
        (
            test_invalid_dags.read_aggregation_dag(),
            test_invalid_dags.aggregation_exception(),
        ),
    ],
    ids=[
        "Invalid Rename",
        "Invalid join",
        "Invalid Drop",
        "Invalid Distinct",
        "Invalid Order",
        "Invalid Aggregation",
    ],
)
def test_verify_schema_invalid_dag(dag: Dag, expected_exception: InternalError):
    try:
        service.verify_schema(dag)
    except Exception as exception:
        assert exception.message == expected_exception.message
        assert exception.status_code == expected_exception.status_code
        assert exception.task_id == expected_exception.task_id


@pytest.mark.parametrize(
    "dag, expected_languages",
    [
        # Write Task
        (
            test_valid_dags.read_write_dag(),
            ["java", "pyspark", "pandas", "dask", "beam", "polars", "duckdb"],
        ),
        # Rename Task
        (
            test_valid_dags.read_rename_dag(),
            ["flink", "java", "pyspark", "pandas", "dask", "beam", "polars", "duckdb"],
        ),
        # Join Task
        (
            test_valid_dags.read_join_dag(),
            ["flink", "java", "pyspark", "pandas", "dask", "beam", "polars", "duckdb"],
        ),
        # Drop Task
        (
            test_valid_dags.read_drop_dag(),
            ["flink", "java", "pyspark", "pandas", "dask", "beam", "polars", "duckdb"],
        ),
        # Distinct Task
        (
            test_valid_dags.read_distinct_dag(),
            ["flink", "java", "pyspark", "pandas", "dask", "beam", "polars", "duckdb"],
        ),
        # Order Task
        (
            test_valid_dags.read_order_dag(),
            ["flink", "java", "pyspark", "pandas", "dask", "polars", "duckdb"],
        ),
        # Aggregation Task
        (
            test_valid_dags.read_aggregation_dag(),
            ["flink", "java", "pyspark", "pandas", "dask", "beam", "polars", "duckdb"],
        ),
        # Print Task
        (
            test_valid_dags.read_print_dag(),
            ["flink", "java", "pyspark", "pandas", "dask", "beam", "polars", "duckdb"],
        ),
        # Filter Task
        (
            test_valid_dags.read_filter_dag(),
            ["flink", "java", "pyspark", "pandas", "dask", "beam", "polars", "duckdb"],
        ),
        # PredictionModel Task
        (test_valid_dags.read_predict_model_dag(), ["pyspark", "pandas"]),
        # TrainModel Task
        (test_valid_dags.read_train_model_dag(), ["pyspark", "pandas"]),
    ],
    ids=[
        "Valid Write",
        "Valid Rename",
        "Valid Join",
        "Valid Drop",
        "Valid Distinct",
        "Valid Order",
        "Valid Aggregation",
        "Valid Print",
        "Valid Filter",
        "Valid Predict Model",
        "Valid Train Model",
    ],
)
def test_verify_framework_valid_language(dag: Dag, expected_languages: List[str]):
    list_languages = service.verify_framework(dag)
    assert list_languages == expected_languages


@pytest.mark.parametrize(
    "dag, language, expected_exception",
    [
        # Read Task
        (
            Dag(
                id="dag1",
                tasks=[
                    {
                        "id": "task1",
                        "type": "read",
                        "params": {
                            "type": "file",
                            "object": {
                                "header": True,
                                "delimiter": ";",
                                "type": "csv",
                                "path": "path",
                            },
                            "connector": {
                                "type": "azure",
                                "options": {
                                    "storage_name": "acct1",
                                    "sas_token": "${secret:sas-test}",
                                    "container": "test",
                                },
                            },
                        },
                    }
                ],
            ),
            "flink",
            InternalError(
                422,
                "It is not possible for Flink to read a file from Azure Blob Storage.",
                "task1",
            ),
        ),
        # Write Task
        (
            Dag(
                id="dag1",
                tasks=[
                    {
                        "id": "task1",
                        "type": "read",
                        "params": {
                            "type": "file",
                            "object": {
                                "header": True,
                                "delimiter": ";",
                                "type": "csv",
                                "path": "path",
                            },
                            "connector": {"type": "local"},
                        },
                    },
                    {
                        "id": "task2",
                        "dependency": ["task1"],
                        "type": "write",
                        "params": {
                            "type": "file",
                            "object": {"header": True, "type": "csv", "path": "path"},
                            "connector": {"type": "local"},
                        },
                    },
                ],
            ),
            "flink",
            InternalError(
                422,
                "It is not possible for Flink to write a csv with a header.",
                "task2",
            ),
        ),
        # Order Task
        (
            Dag(
                id="dag1",
                tasks=[
                    {
                        "id": "task1",
                        "type": "read",
                        "params": {
                            "type": "file",
                            "object": {
                                "header": True,
                                "delimiter": ";",
                                "type": "csv",
                                "path": "path",
                            },
                            "connector": {"type": "local"},
                        },
                    },
                    {
                        "id": "task2",
                        "dependency": ["task1"],
                        "type": "order",
                        "params": {"columns": [{"name": "tri", "direction": "asc"}]},
                    },
                ],
            ),
            "beam",
            InternalError(422, "Task OrderBy not compatible with Apache_Beam", "task2"),
        ),
    ],
    ids=["Invalid Read", "Invalid Write", "Invalid Order"],
)
def test_verify_framework_invalid_language(
    dag: Dag, language: str, expected_exception: Dict[str, Dict]
):
    try:
        service.verify_framework(dag, language)
    except Exception as exception:
        assert exception.message == expected_exception.message
        assert exception.status_code == expected_exception.status_code
        assert exception.task_id == expected_exception.task_id


def test_full_dag_check(monkeypatch: MonkeyPatch):
    dag = test_valid_dags.read_write_dag()
    expected_schema = test_valid_dags.unchanged_read_structure()
    expected_frameworks = ["java", "pyspark", "pandas", "dask", "beam"]

    def mock_verify_schema(dag):
        return expected_schema

    def mock_verify_framework(dag, language):
        return expected_frameworks

    monkeypatch.setattr(service, "verify_schema", mock_verify_schema)
    monkeypatch.setattr(service, "verify_framework", mock_verify_framework)

    schema, frameworks = service.full_dag_check(dag)

    assert schema == expected_schema
    assert frameworks == expected_frameworks


@pytest.mark.parametrize(
    "read_task, expected_structure",
    [
        # CSV Reader
        (
            ReadTask(
                id="task1",
                type="read",
                params={
                    "type": "file",
                    "object": {
                        "header": True,
                        "delimiter": ";",
                        "type": "csv",
                        "path": "tests/e2e/resources/data/base/data_test",
                    },
                    "connector": {"type": "local"},
                },
            ),
            [
                {"name": "name", "type": "string"},
                {"name": "gender", "type": "string"},
                {"name": "age", "type": "int64"},
                {"name": "city", "type": "string"},
                {"name": "bool", "type": "bool"},
            ],
        ),
        # Parquet Reader
        (
            ReadTask(
                id="task1",
                type="read",
                params={
                    "type": "file",
                    "object": {
                        "header": True,
                        "delimiter": ";",
                        "type": "parquet",
                        "path": "tests/e2e/resources/data/base/postes-publics-bibliotheques",
                    },
                    "connector": {"type": "local"},
                },
            ),
            [
                {"name": "identifiant", "type": "int32"},
                {"name": "tri", "type": "int32"},
                {"name": "etablissement", "type": "string"},
                {"name": "type_poste", "type": "string"},
                {"name": "nombre_ordinateurs", "type": "int64"},
                {"name": "position", "type": "string"},
            ],
        ),
    ],
    ids=["CSV Reader", "Parquet Reader"],
)
def test_inferred_schema(read_task: ReadTask, expected_structure: List[Dict[str, str]]):
    structure = service.get_inferred_schema(read_task)
    assert structure == expected_structure


def test_get_metadata_valid_task(monkeypatch: MonkeyPatch):
    dag = Dag(
        id="dag1",
        tasks=[
            {
                "id": "task1",
                "type": "read",
                "params": {
                    "type": "file",
                    "object": {
                        "header": True,
                        "delimiter": ";",
                        "type": "csv",
                        "path": "tests/e2e/resources/data/base/postes-publics-bibliotheques",
                    },
                    "connector": {"type": "local"},
                },
            }
        ],
    )
    expected_schema = [
        {"name": "identifiant", "type": "int32"},
        {"name": "tri", "type": "int32"},
        {"name": "etablissement", "type": "string"},
        {"name": "type_poste", "type": "string"},
        {"name": "nombre_ordinateurs", "type": "int64"},
        {"name": "position", "type": "string"},
    ]
    task_id = "task1"

    def mock_get_inferred_schema(read: ReadTask):
        return expected_schema

    monkeypatch.setattr(service, "get_inferred_schema", mock_get_inferred_schema)
    schema = service.get_metadata(task_id=task_id, dag=dag)
    assert schema == expected_schema


def test_get_metadata_invalid_task(monkeypatch: MonkeyPatch):
    dag = test_valid_dags.read_write_dag()
    task_id = "task2"

    expected_exception = InternalError(
        422, "Cannot infer schema from a non read task ", task_id
    )

    try:
        service.get_metadata(task_id=task_id, dag=dag)
    except Exception as exception:
        assert exception.message == expected_exception.message
        assert exception.status_code == expected_exception.status_code
        assert exception.task_id == expected_exception.task_id
