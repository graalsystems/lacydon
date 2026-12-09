# SPDX-License-Identifier: Apache-2.0
"""Ce que les exports Polars et DuckDB lisent et écrivent (2026-10-27).

`FrameworkVisitor` refuse le reste EN LE NOMMANT à la vérification ; ce garde-fou refuse
aussi au visiteur, pour un appel qui contournerait la vérification (génération directe).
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
            f"{language} : seuls les fichiers CSV et Parquet, en local ou sur S3, sont "
            "générés (refusé par FrameworkVisitor)"
        )


def column_type(type_name: str) -> str:
    """Le type de colonne du DAG (`int32`…) ; un nom inconnu lève `ValueError` en le
    nommant, comme les autres langages qui émettent la structure."""
    return dag_type(
        SparkTypes, type_name, "la structure d'un export Polars ou DuckDB"
    ).value
