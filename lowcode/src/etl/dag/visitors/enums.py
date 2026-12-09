# SPDX-License-Identifier: Apache-2.0
"""Enum module for type mapping."""

from enum import Enum

from etl.dag.codegen import UnsafeValueError

VECTOR = "vector"


def dag_type(table, type_name, where: str):
    """Le membre de `table` (`SparkTypes`, `PandasTypes`, `FlinkTypes`, `SQLTypes`) d'un type de
    colonne du DAG. Le type `vector` (ADR 0120) n'a de traduction que dans le module d'exécution
    (Pandas, PySpark) : ailleurs, refus NOMMÉ (422) plutôt qu'un `ValueError` anonyme."""
    if str(type_name).strip().lower() == VECTOR:
        raise UnsafeValueError(
            f"type de colonne « vector » refusé dans {where} : une liste de float32 ne s'y "
            "exprime pas (lire un vecteur par un magasin Qdrant, Milvus, OpenSearch ou Neo4j, "
            "ou le convertir par un « cast » en Pandas ou PySpark)"
        )
    return table(type_name)


class LanguageType(str, Enum):
    """Map the dag input to LanguageType."""

    PYSPARK = "pyspark"
    PANDAS = "pandas"
    JAVA = "java"
    DASK = "dask"
    BEAM = "beam"
    FLINK = "flink"
    POLARS = "polars"
    DUCKDB = "duckdb"


class Separator(str, Enum):
    """Map the Separator object to a string object."""

    EMPTY = ""
    SIMPLE_CARRIAGE = "\n"
    DOUBLE_CARRIAGE = 2 * "\n"
    DOUBLE_TAB = "\t\t"
    CARRIAGE_SIMPLE_TAB = "\n\t"
    CARRIAGE_DOUBLE_TAB = "\n\t\t"
    CARRIAGE_QUAD_TAB = "\n\t\t\t\t"


class OrderType(str, Enum):
    """Map the OrderType object to a string object for the SQL query."""

    DESC = "desc"
    ASC = "asc"


class SparkTypes(str, Enum):
    """Map the dag input to SparkTypes."""

    IntegerType = "int32"
    LongType = "int64"
    StringType = "str"
    BooleanType = "bool"
    DoubleType = "double"


class PandasTypes(str, Enum):
    """Map the dag input to PandasTypes."""

    int32 = "int32"
    int64 = "int64"
    str = "str"
    bool = "bool"
    float = "double"


class FlinkTypes(str, Enum):
    """Map the dag input to FlinkTypes."""

    STRING = "str"
    BOOLEAN = "bool"
    INT = "int32"
    BIGINT = "int64"
    # `DataTypes.DOUBLE()` : le nom `DoubleType` (repris des types Spark) émettait un
    # `DataTypes.DoubleType()` que javac refuse — constaté le 2026-09-28 en compilant
    # le code Flink contre flink-table-api-java 1.17.0.
    DOUBLE = "double"


class SQLTypes(str, Enum):
    """Map the dag input to SQLTypes."""

    INT = "int32"
    # Lot L07 : `int64` est un type de colonne du DAG (`ColumnType`) ; sans lui, une lecture SQL
    # PySpark (ou Java) qui le déclarait levait `ValueError` à la génération.
    BIGINT = "int64"
    STRING = "str"
    BOOL = "bool"
    DECIMAL = "double"

    @property
    def spark_ddl(self) -> str:
        """Le type DDL Spark du `customSchema` JDBC. Avant (mesuré sur k3d le 2026-10-02) : le NOM du
        membre, donc `DECIMAL` — decimal(10,0) pour Spark, 12.5 relu 13 — et `BOOL`, que Spark
        refuse."""
        return {
            "int32": "INT",
            "int64": "BIGINT",
            "str": "STRING",
            "bool": "BOOLEAN",
            "double": "DOUBLE",
        }[self.value]
