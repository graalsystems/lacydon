# SPDX-License-Identifier: Apache-2.0
import logging

from multipledispatch import dispatch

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
    """Agrégations nommées, émises dans `.agg(**{"alias": ("colonne", "fonction")})`.

    La forme `**{…}` accepte n'importe quel nom de colonne : l'ancienne forme
    `mean_{colonne}=(…)` faisait du nom de colonne un nom de paramètre Python,
    donc du code.
    """

    def __init__(self, task, buffer):
        self.buffer = buffer
        self.task = task

    def named(self, alias: str, column: str, function: str):
        self.buffer.append(f" {py_str(alias)}: ({py_str(column)}, {py_str(function)}),")

    @dispatch(MeanParams)
    def visit(self, aggregation: MeanParams):
        for column in aggregation.columns:
            self.named(f"mean_{column}", column, "mean")

    @dispatch(MinParams)
    def visit(self, aggregation: MinParams):
        for column in aggregation.columns:
            self.named(f"min_{column}", column, "min")

    @dispatch(MaxParams)
    def visit(self, aggregation: MaxParams):
        for column in aggregation.columns:
            self.named(f"max_{column}", column, "max")

    @dispatch(SumParams)
    def visit(self, aggregation: SumParams):
        for column in aggregation.columns:
            self.named(f"sum_{column}", column, "sum")

    @dispatch(CountParams)
    def visit(self, aggregation: CountParams):
        for column in aggregation.columns:
            self.named("count", column, "count")
