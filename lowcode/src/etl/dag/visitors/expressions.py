# SPDX-License-Identifier: Apache-2.0
"""Translation of the expression of a computed column (`ComputeParams.expression`).

The expression is a tree (column, numeric literal, arithmetic operation): each
leaf goes through a door of `codegen.py`, and the structure of the tree is the only
thing that becomes code. A column cannot become a call, a literal cannot
close a string.
"""

from etl.dag.codegen import java_number, java_str, py_literal, py_str, sql_number
from etl.dag.schemas.transforms import (
    BinaryExpression,
    ColumnExpression,
    LiteralExpression,
)

PYTHON_OPERATORS = {"add": "+", "subtract": "-", "multiply": "*", "divide": "/"}
JAVA_SPARK_METHODS = {
    "add": "plus",
    "subtract": "minus",
    "multiply": "multiply",
    "divide": "divide",
}
FLINK_METHODS = {
    "add": "plus",
    "subtract": "minus",
    "multiply": "times",
    "divide": "dividedBy",
}


def frame_expression(df: str, expression) -> str:
    """Pandas, Dask, Beam : `(df["a"] * 2)`."""
    if isinstance(expression, ColumnExpression):
        return f"{df}[{py_str(expression.name)}]"
    if isinstance(expression, LiteralExpression):
        return py_literal(expression.value)
    left = frame_expression(df, expression.left)
    right = frame_expression(df, expression.right)
    return f"({left} {PYTHON_OPERATORS[expression.type]} {right})"


def pyspark_expression(expression) -> str:
    """PySpark : `(F.col("a") * F.lit(2))`."""
    if isinstance(expression, ColumnExpression):
        return f"F.col({py_str(expression.name)})"
    if isinstance(expression, LiteralExpression):
        return f"F.lit({py_literal(expression.value)})"
    left = pyspark_expression(expression.left)
    right = pyspark_expression(expression.right)
    return f"({left} {PYTHON_OPERATORS[expression.type]} {right})"


def java_expression(expression) -> str:
    """Java Spark : `functions.col("a").multiply(functions.lit(2))`."""
    if isinstance(expression, ColumnExpression):
        return f"functions.col({java_str(expression.name)})"
    if isinstance(expression, LiteralExpression):
        return f"functions.lit({java_number(expression.value)})"
    assert isinstance(expression, BinaryExpression)
    left = java_expression(expression.left)
    right = java_expression(expression.right)
    return f"{left}.{JAVA_SPARK_METHODS[expression.type]}({right})"


def flink_expression(expression) -> str:
    """Flink Table API: `$("a").times(lit(2))`.

    Division starts from a DOUBLE: in Flink SQL, `INT / INT` is an INTEGER division,
    whereas Pandas and Spark return a decimal.
    """
    if isinstance(expression, ColumnExpression):
        return f"$({java_str(expression.name)})"
    if isinstance(expression, LiteralExpression):
        return f"lit({java_number(expression.value)})"
    assert isinstance(expression, BinaryExpression)
    left = flink_expression(expression.left)
    right = flink_expression(expression.right)
    if expression.type == "divide":
        left = f"{left}.cast(DataTypes.DOUBLE())"
    return f"{left}.{FLINK_METHODS[expression.type]}({right})"


def polars_expression(expression) -> str:
    """Polars: `(pl.col("a") * pl.lit(2))`; `/` is a decimal division."""
    if isinstance(expression, ColumnExpression):
        return f"pl.col({py_str(expression.name)})"
    if isinstance(expression, LiteralExpression):
        return f"pl.lit({py_literal(expression.value)})"
    left = polars_expression(expression.left)
    right = polars_expression(expression.right)
    return f"({left} {PYTHON_OPERATORS[expression.type]} {right})"


def sql_expression(expression, quote) -> str:
    """SQL (DuckDB): `("a" * 2)`; division starts from a DOUBLE (decimal, like
    Pandas: in SQL, `INT / INT` can be integer). `quote` = identifier door."""

    if isinstance(expression, ColumnExpression):
        return quote(expression.name)
    if isinstance(expression, LiteralExpression):
        return sql_number(expression.value)
    left = sql_expression(expression.left, quote)
    right = sql_expression(expression.right, quote)
    if expression.type == "divide":
        left = f"CAST({left} AS DOUBLE)"
    return f"({left} {PYTHON_OPERATORS[expression.type]} {right})"
