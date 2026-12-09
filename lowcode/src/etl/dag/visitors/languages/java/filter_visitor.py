# SPDX-License-Identifier: Apache-2.0
import logging

from multipledispatch import dispatch  # type: ignore[import]

from etl.dag.codegen import java_str, java_value, var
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
    """Filtre Java Spark : une expression de `Column`, plus une chaîne SQL.

    L'ancien visiteur écrivait `df.filter("colonne == 'valeur'")` : une expression
    SQL Spark, elle-même dans une chaîne Java, sans aucun échappement — deux niveaux
    d'injection. Ici, chaque colonne est `df.col("…")` et chaque valeur un littéral
    Java (`java_str`, `java_value`) : Spark ne réanalyse plus rien.
    """

    def __init__(self, dataframe_name: str):
        logger.info("Initializing Java FilterVisitor")
        self.df = var("df", dataframe_name)

    def column(self, node) -> str:
        return f"{self.df}.col({java_str(node.left)})"

    def compare(self, node, method: str) -> str:
        return f"{self.column(node)}.{method}({java_value(node.right)})"

    @staticmethod
    def chain(expressions, method: str) -> str:
        head, *tail = expressions
        return head + "".join(f".{method}({expression})" for expression in tail)

    @dispatch(AndFilter)
    def visit(self, node):
        return self.chain([n.accept(self) for n in node.conditions], "and")

    @dispatch(OrFilter)
    def visit(self, node):
        return self.chain([n.accept(self) for n in node.conditions], "or")

    @dispatch(NotFilter)
    def visit(self, node):
        return f"functions.not({node.condition.accept(self)})"

    @dispatch(GreaterThanFilter)
    def visit(self, node):
        return self.compare(node, "gt")

    @dispatch(GreaterOrEqualThanFilter)
    def visit(self, node):
        return self.compare(node, "geq")

    @dispatch(LessThanFilter)
    def visit(self, node):
        return self.compare(node, "lt")

    @dispatch(LessOrEqualThanFilter)
    def visit(self, node):
        return self.compare(node, "leq")

    @dispatch(EqualFilter)
    def visit(self, node):
        return self.compare(node, "equalTo")

    @dispatch(NotEqualFilter)
    def visit(self, node):
        return self.compare(node, "notEqual")

    @dispatch(NotNullFilter)
    def visit(self, node):
        return f"{self.column(node)}.isNotNull()"

    @dispatch(LikeFilter)
    def visit(self, node):
        return f"{self.column(node)}.like({java_str(node.right)})"

    @dispatch(InFilter)
    def visit(self, node):
        values = ", ".join(java_value(value) for value in node.values())
        return f"{self.column(node)}.isin({values})"

    @dispatch(BetweenFilter)
    def visit(self, node):
        low, high = (java_value(value) for value in node.values())
        return f"{self.column(node)}.between({low}, {high})"
