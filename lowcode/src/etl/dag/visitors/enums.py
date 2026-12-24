# SPDX-License-Identifier: Apache-2.0
"""Enum module for type mapping."""

from enum import Enum

from etl.dag.codegen import UnsafeValueError

VECTOR = "vector"


def dag_type(table, type_name, where: str):
    """The member of `table` (`SparkTypes`, `PandasTypes`, `FlinkTypes`, `SQLTypes`) for a DAG
    column type. The `vector` type (ADR 0120) only has a translation in the runtime module
    (Pandas, PySpark): elsewhere, an EXPLICIT refusal (422) rather than an anonymous `ValueError`."""
    if str(type_name).strip().lower() == VECTOR:
        raise UnsafeValueError(
            f"column type 'vector' refused in {where}: a list of float32 cannot be "
            "expressed there (read a vector through a Qdrant, Milvus, OpenSearch or Neo4j data store, "
            "or convert it with a 'cast' in Pandas or PySpark)"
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
    # `DataTypes.DOUBLE()`: the name `DoubleType` (taken from the Spark types) emitted a
    # `DataTypes.DoubleType()` that javac rejects, observed on 2026-09-28 when compiling
    # the Flink code against flink-table-api-java 1.17.0.
    DOUBLE = "double"


class SQLTypes(str, Enum):
    """Map the dag input to SQLTypes."""

    INT = "int32"
    # Lot L07: `int64` is a DAG column type (`ColumnType`); without it, a PySpark (or Java)
    # SQL read that declared it raised `ValueError` at generation.
    BIGINT = "int64"
    STRING = "str"
    BOOL = "bool"
    DECIMAL = "double"

    @property
    def spark_ddl(self) -> str:
        """The Spark DDL type of the JDBC `customSchema`. Before (measured on k3d on 2026-10-02): the NAME
        of the member, hence `DECIMAL`, which is decimal(10,0) for Spark (12.5 read back as 13), and
        `BOOL`, which Spark rejects."""
        return {
            "int32": "INT",
            "int64": "BIGINT",
            "str": "STRING",
            "bool": "BOOLEAN",
            "double": "DOUBLE",
        }[self.value]
