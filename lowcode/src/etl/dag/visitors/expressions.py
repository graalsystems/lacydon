# SPDX-License-Identifier: Apache-2.0
"""Traduction de l'expression d'une colonne calculée (`ComputeParams.expression`).

L'expression est un arbre (colonne, littéral numérique, opération arithmétique) : chaque
feuille passe par une porte de `codegen.py`, et la structure de l'arbre est la seule
chose qui devient du code. Une colonne ne peut pas devenir un appel, un littéral ne peut
pas fermer une chaîne.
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
    """Flink Table API : `$("a").times(lit(2))`.

    La division part d'un DOUBLE : en SQL Flink, `INT / INT` est une division ENTIÈRE,
    là où Pandas et Spark rendent un décimal.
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
    """Polars : `(pl.col("a") * pl.lit(2))` ; `/` est une division décimale."""
    if isinstance(expression, ColumnExpression):
        return f"pl.col({py_str(expression.name)})"
    if isinstance(expression, LiteralExpression):
        return f"pl.lit({py_literal(expression.value)})"
    left = polars_expression(expression.left)
    right = polars_expression(expression.right)
    return f"({left} {PYTHON_OPERATORS[expression.type]} {right})"


def sql_expression(expression, quote) -> str:
    """SQL (DuckDB) : `("a" * 2)` ; la division part d'un DOUBLE (décimale, comme
    Pandas : en SQL, `INT / INT` peut être entière). `quote` = porte des identifiants."""

    if isinstance(expression, ColumnExpression):
        return quote(expression.name)
    if isinstance(expression, LiteralExpression):
        return sql_number(expression.value)
    left = sql_expression(expression.left, quote)
    right = sql_expression(expression.right, quote)
    if expression.type == "divide":
        left = f"CAST({left} AS DOUBLE)"
    return f"({left} {PYTHON_OPERATORS[expression.type]} {right})"
