# SPDX-License-Identifier: Apache-2.0
"""What the Polars and DuckDB exports read and write (2026-10-27).

`FrameworkVisitor` refuses the rest at verification, NAMING IT; this guard also refuses
it in the visitor, for a call that would bypass verification (direct generation).
"""

from etl.dag.schemas.enums import ConnectorType, FileType, ObjectType
from etl.dag.visitors.enums import SparkTypes, dag_type

CONNECTORS = (ConnectorType.LOCAL, ConnectorType.S3)
FORMATS = (FileType.CSV, FileType.PARQUET)


def require_files(params, language: str):
    if (
        params.type != ObjectType.FILE
        or params.connector.type not in CONNECTORS
        or params.object.type not in FORMATS
    ):
        raise NotImplementedError(
            f"{language}: only CSV and Parquet files, local or on S3, are "
            "generated (refused by FrameworkVisitor)"
        )


def column_type(type_name: str) -> str:
    """The DAG column type (`int32`…); an unknown name raises `ValueError` naming
    it, like the other languages that emit the structure."""
    return dag_type(
        SparkTypes, type_name, "the structure of a Polars or DuckDB export"
    ).value
