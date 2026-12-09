# SPDX-License-Identifier: Apache-2.0
from etl.custom_exceptions import InternalError
from etl.dag.schemas.dag import Dag


def read_rename_dag():
    return Dag(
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
                    "structure": [
                        {"name": "identifiant", "type": "int"},
                        {"name": "tri", "type": "int"},
                    ],
                },
            },
            {
                "id": "task2",
                "type": "rename",
                "dependency": ["task1"],
                "params": {"old_name": "etablissement", "new_name": "etablissements"},
            },
        ],
    )


def rename_exception():
    return InternalError(
        status_code=422,
        message="Task rename 'task2': column 'etablissement' not found in ['identifiant', 'tri'].",
        task_id="task2",
    )


def read_join_dag():
    return Dag(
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
                    "structure": [
                        {"name": "identifiant", "type": "int"},
                        {"name": "tri", "type": "int"},
                    ],
                },
            },
            {
                "id": "task2",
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
                    "structure": [
                        {"name": "identifiant", "type": "int"},
                        {"name": "etablissement", "type": "int"},
                    ],
                },
            },
            {
                "id": "task3",
                "type": "join",
                "dependency": ["task1", "task2"],
                "params": {
                    "join_type": "left",
                    "columns": [{"left": "id", "right": "identifiant"}],
                },
            },
        ],
    )


def join_exception():
    return InternalError(
        status_code=422,
        message="Task join 'task3': column 'id' not found in ['identifiant', 'tri'].",
        task_id="task3",
    )


def read_drop_dag():
    return Dag(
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
                    "structure": [
                        {"name": "identifiant", "type": "int"},
                        {"name": "tri", "type": "int"},
                    ],
                },
            },
            {
                "id": "task2",
                "type": "drop",
                "dependency": ["task1"],
                "params": {"columns": ["id"]},
            },
        ],
    )


def drop_exception():
    return InternalError(
        status_code=422,
        message="Task drop 'task2': column 'id' not found in ['identifiant', 'tri'].",
        task_id="task2",
    )


def read_distinct_dag():
    return Dag(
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
                    "structure": [
                        {"name": "identifiant", "type": "int"},
                        {"name": "tri", "type": "int"},
                    ],
                },
            },
            {
                "id": "task2",
                "type": "distinct",
                "dependency": ["task1"],
                "params": {"columns": ["id"]},
            },
        ],
    )


def distinct_exception():
    return InternalError(
        status_code=422,
        message="Task distinct 'task2': column 'id' not found in ['identifiant', 'tri'].",
        task_id="task2",
    )


def read_order_dag():
    return Dag(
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
                    "structure": [
                        {"name": "identifiant", "type": "int"},
                        {"name": "tri", "type": "int"},
                    ],
                },
            },
            {
                "id": "task2",
                "type": "order",
                "dependency": ["task1"],
                "params": {"columns": [{"name": "id", "direction": "asc"}]},
            },
        ],
    )


def order_exception():
    return InternalError(
        status_code=422,
        message="Task order 'task2': column 'id' not found in ['identifiant', 'tri'].",
        task_id="task2",
    )


def read_aggregation_dag():
    return Dag(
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
                    "structure": [
                        {"name": "identifiant", "type": "int"},
                        {"name": "tri", "type": "int"},
                    ],
                },
            },
            {
                "id": "task2",
                "type": "aggregation",
                "dependency": ["task1"],
                "params": {
                    "group_columns": ["identifiant"],
                    "aggregations": [
                        {"type": "min", "columns": ["id"]},
                        {"type": "max", "columns": ["tri"]},
                    ],
                },
            },
        ],
    )


def aggregation_exception():
    return InternalError(
        status_code=422,
        message="Task aggregation 'task2': column 'id' not found in ['identifiant', 'tri'].",
        task_id="task2",
    )
