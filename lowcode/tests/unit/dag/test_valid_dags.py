# SPDX-License-Identifier: Apache-2.0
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
                        {"name": "etablissement", "type": "str"},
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


def read_rename_structure():
    return {
        "task1": [
            {"name": "identifiant", "type": "int"},
            {"name": "tri", "type": "int"},
            {"name": "etablissement", "type": "str"},
        ],
        "task2": [
            {"name": "identifiant", "type": "int"},
            {"name": "tri", "type": "int"},
            {"name": "etablissements", "type": "str"},
        ],
    }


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
                    "columns": [{"left": "identifiant", "right": "identifiant"}],
                },
            },
        ],
    )


def read_join_structure():
    return {
        "task1": [
            {"name": "identifiant", "type": "int"},
            {"name": "tri", "type": "int"},
        ],
        "task2": [
            {"name": "identifiant", "type": "int"},
            {"name": "etablissement", "type": "int"},
        ],
        "task3": [
            {"name": "identifiant", "type": "int"},
            {"name": "tri", "type": "int"},
            {"name": "etablissement", "type": "int"},
        ],
    }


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
                "params": {"columns": ["tri"]},
            },
        ],
    )


def read_drop_structure():
    return {
        "task1": [
            {"name": "identifiant", "type": "int"},
            {"name": "tri", "type": "int"},
        ],
        "task2": [{"name": "identifiant", "type": "int"}],
    }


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
                "params": {"columns": ["tri"]},
            },
        ],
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
                "params": {"columns": [{"name": "tri", "direction": "asc"}]},
            },
        ],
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
                        {"type": "min", "columns": ["tri"]},
                        {"type": "max", "columns": ["tri"]},
                    ],
                },
            },
        ],
    )


def read_aggregation_structure():
    return {
        "task1": [
            {"name": "identifiant", "type": "int"},
            {"name": "tri", "type": "int"},
        ],
        "task2": [
            {"name": "identifiant", "type": "int"},
            {"name": "min_tri", "type": "int"},
            {"name": "max_tri", "type": "int"},
        ],
    }


def read_print_dag():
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
                "type": "print",
                "dependency": ["task1"],
                "params": {"number_of_lines": 10},
            },
        ],
    )


def read_filter_dag():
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
                "type": "filter",
                "dependency": ["task1"],
                "params": {
                    "type": "and",
                    "conditions": [
                        {"type": "equal", "left": "type_poste", "right": "Poste Adulte"}
                    ],
                },
            },
        ],
    )


def read_predict_model_dag():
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
                "type": "train_model",
                "dependency": ["task1"],
                "params": {
                    "model": "random_forest",
                    "test_size": 0.3,
                    "predict_column": "species_bool",
                    "features_column": [
                        "sepal_length_cm",
                        "sepal_width_cm",
                        "petal_length_cm",
                        "petal_width_cm",
                    ],
                    "number_trees": 500,
                    "max_depth": 4,
                    "seed": 42,
                },
            },
            {
                "id": "task3",
                "type": "predict_model",
                "dependency": ["task2", "task1"],
                "params": {},
            },
        ],
    )


def read_train_model_dag():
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
                "type": "train_model",
                "dependency": ["task1"],
                "params": {
                    "model": "random_forest",
                    "test_size": 0.3,
                    "predict_column": "species_bool",
                    "features_column": [
                        "sepal_length_cm",
                        "sepal_width_cm",
                        "petal_length_cm",
                        "petal_width_cm",
                    ],
                    "number_trees": 500,
                    "max_depth": 4,
                    "seed": 42,
                },
            },
        ],
    )


def read_write_dag():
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
                "type": "write",
                "dependency": ["task1"],
                "params": {
                    "type": "file",
                    "object": {"header": True, "type": "csv", "path": "path"},
                    "connector": {"type": "local"},
                },
            },
        ],
    )


def unchanged_read_structure():
    return {
        "task1": [
            {"name": "identifiant", "type": "int"},
            {"name": "tri", "type": "int"},
        ],
        "task2": [
            {"name": "identifiant", "type": "int"},
            {"name": "tri", "type": "int"},
        ],
    }


def prediction_read_structure():
    return {
        "task1": [
            {"name": "identifiant", "type": "int"},
            {"name": "tri", "type": "int"},
        ],
        "task2": [
            {"name": "identifiant", "type": "int"},
            {"name": "tri", "type": "int"},
        ],
        "task3": [
            {"name": "identifiant", "type": "int"},
            {"name": "tri", "type": "int"},
        ],
    }
