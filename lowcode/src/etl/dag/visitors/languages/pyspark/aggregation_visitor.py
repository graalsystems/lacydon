# SPDX-License-Identifier: Apache-2.0
import logging

from multipledispatch import dispatch  # type: ignore[import]

from etl.dag.codegen import py_str
from etl.dag.schemas.params import (
    CountParams,
    MaxParams,
    MeanParams,
    MinParams,
    SumParams,
)
from etl.dag.visitors.abstract_visitor import AbstractVisitor

logger = logging.getLogger(__name__)


class AggregationVisitor(AbstractVisitor):
    def __init__(self, task, buffer):
        self.buffer = buffer
        self.task = task

    def aliased(self, function: str, columns, prefix: str = "", alias: str = None):
        """`mean("x").alias("mean_x"), …` — colonne et alias sont des littéraux.

        L'ancienne jointure `'", "'.join(...)` rendait un code invalide dès deux
        colonnes (`mean("a").alias("mean_a")", "mean("b")…`).
        """
        expressions = [
            f"{function}({py_str(column)})"
            f".alias({py_str(alias if alias is not None else prefix + column)})"
            for column in columns
        ]
        self.buffer.append(f"{', '.join(expressions)}, ")

    @dispatch(MeanParams)
    def visit(self, aggregation: MeanParams):
        self.aliased("mean", aggregation.columns, prefix="mean_")

    @dispatch(MinParams)
    def visit(self, aggregation: MinParams):
        self.aliased("min", aggregation.columns, prefix="min_")

    @dispatch(MaxParams)
    def visit(self, aggregation: MaxParams):
        self.aliased("max", aggregation.columns, prefix="max_")

    @dispatch(SumParams)
    def visit(self, aggregation: SumParams):
        self.aliased("sum", aggregation.columns, prefix="sum_")

    @dispatch(CountParams)
    def visit(self, aggregation: CountParams):
        self.aliased("count", aggregation.columns, alias="count")
