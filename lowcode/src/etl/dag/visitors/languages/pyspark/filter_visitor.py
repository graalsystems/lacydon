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
    """Filtre PySpark : une expression de `Column`, `df["colonne"] <op> <littéral>`.

    La colonne est un littéral (`df["x"]`, jamais `df.x`) et chaque valeur passe
    par `py_value` : aucune chaîne du DAG n'est interpolée telle quelle. C'est ici
    que la revue du 2026-09-27 a mesuré un `os.system` exécutable.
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
