# SPDX-License-Identifier: Apache-2.0
import logging

from multipledispatch import dispatch  # type: ignore[import]

from etl.dag.codegen import py_str, py_value, var
from etl.dag.schemas.operators import (
    AndFilter,
    BetweenFilter,
    EqualFilter,
    GreaterOrEqualThanFilter,
    GreaterThanFilter,
    InFilter,
    LessOrEqualThanFilter,
    LessThanFilter,
    LikeFilter,
    NotEqualFilter,
    NotFilter,
    NotNullFilter,
    OrFilter,
)
from etl.dag.visitors.interfaces import IntVisitor

logger = logging.getLogger(__name__)


class FilterVisitor(IntVisitor):
    """PySpark filter: a `Column` expression, `df["column"] <op> <literal>`.

    The column is a literal (`df["x"]`, never `df.x`) and each value goes
    through `py_value`: no string of the DAG is interpolated as is. This is where
    the 2026-09-27 review measured an executable `os.system`.
    """

    def __init__(self, dataframe_name: str):
        logger.info("Initializing PysparkFilterVisitor")
        self.df = var("df", dataframe_name)

    def column(self, node) -> str:
        return f"{self.df}[{py_str(node.left)}]"

    def compare(self, node, op: str) -> str:
        return f"{self.column(node)} {op} {py_value(node.right)}"

    @dispatch(AndFilter)
    def visit(self, node):
        return f"({') & ('.join([n.accept(self) for n in node.conditions])})"

    @dispatch(OrFilter)
    def visit(self, node):
        return f"({') | ('.join([n.accept(self) for n in node.conditions])})"

    @dispatch(NotFilter)
    def visit(self, node):
        return f"~({node.condition.accept(self)})"

    @dispatch(GreaterThanFilter)
    def visit(self, node):
        return self.compare(node, ">")

    @dispatch(GreaterOrEqualThanFilter)
    def visit(self, node):
        return self.compare(node, ">=")

    @dispatch(LessThanFilter)
    def visit(self, node):
        return self.compare(node, "<")

    @dispatch(LessOrEqualThanFilter)
    def visit(self, node):
        return self.compare(node, "<=")

    @dispatch(EqualFilter)
    def visit(self, node):
        return self.compare(node, "==")

    @dispatch(NotEqualFilter)
    def visit(self, node):
        return self.compare(node, "!=")

    @dispatch(NotNullFilter)
    def visit(self, node):
        return f"{self.column(node)}.isNotNull()"

    @dispatch(LikeFilter)
    def visit(self, node):
        return f"{self.column(node)}.like({py_str(node.right)})"

    @dispatch(InFilter)
    def visit(self, node):
        values = ", ".join(py_value(value) for value in node.values())
        return f"{self.column(node)}.isin({values})"

    @dispatch(BetweenFilter)
    def visit(self, node):
        low, high = (py_value(value) for value in node.values())
        return f"{self.column(node)}.between({low}, {high})"
