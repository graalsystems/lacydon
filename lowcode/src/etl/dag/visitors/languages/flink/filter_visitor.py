# SPDX-License-Identifier: Apache-2.0
import logging

from multipledispatch import dispatch  # type: ignore[import]

from etl.dag.codegen import java_str, java_value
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
    """Filtre Flink : expressions de la Table API, `$("colonne").isEqual(valeur)`.

    Colonne et valeurs sont des littéraux Java (`java_str`, `java_value`). Corrige au
    passage deux défauts de l'ancien visiteur : `isGreater` sans point (Java
    invalide) et un `IN` réduit à sa première valeur (`return` dans la boucle).
    """

    def __init__(self):
        logger.info("Initializing FlinksFilterVisitor")

    @staticmethod
    def column(node) -> str:
        return f"$({java_str(node.left)})"

    def compare(self, node, method: str) -> str:
        return f"{self.column(node)}.{method}({java_value(node.right)})"

    @staticmethod
    def combine(function: str, expressions) -> str:
        # `and(a, b, …)` et `or(a, b, …)` exigent au moins deux arguments.
        if len(expressions) == 1:
            return expressions[0]
        return f"{function}({', '.join(expressions)})"

    @dispatch(AndFilter)
    def visit(self, node):
        return self.combine("and", [n.accept(self) for n in node.conditions])

    @dispatch(OrFilter)
    def visit(self, node):
        return self.combine("or", [n.accept(self) for n in node.conditions])

    @dispatch(NotFilter)
    def visit(self, node):
        return f"not({node.condition.accept(self)})"

    @dispatch(GreaterThanFilter)
    def visit(self, node):
        return self.compare(node, "isGreater")

    @dispatch(GreaterOrEqualThanFilter)
    def visit(self, node):
        return self.compare(node, "isGreaterOrEqual")

    @dispatch(LessThanFilter)
    def visit(self, node):
        return self.compare(node, "isLess")

    @dispatch(LessOrEqualThanFilter)
    def visit(self, node):
        return self.compare(node, "isLessOrEqual")

    @dispatch(EqualFilter)
    def visit(self, node):
        return self.compare(node, "isEqual")

    @dispatch(NotEqualFilter)
    def visit(self, node):
        return self.compare(node, "isNotEqual")

    @dispatch(NotNullFilter)
    def visit(self, node):
        return f"{self.column(node)}.isNotNull()"

    @dispatch(LikeFilter)
    def visit(self, node):
        return f"{self.column(node)}.like({java_str(node.right)})"

    @dispatch(InFilter)
    def visit(self, node):
        values = ", ".join(java_value(value) for value in node.values())
        return f"{self.column(node)}.in({values})"

    @dispatch(BetweenFilter)
    def visit(self, node):
        low, high = (java_value(value) for value in node.values())
        return f"{self.column(node)}.between({low}, {high})"
