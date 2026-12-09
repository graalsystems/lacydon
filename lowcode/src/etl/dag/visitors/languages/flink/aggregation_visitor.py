# SPDX-License-Identifier: Apache-2.0
import logging

from multipledispatch import dispatch  # type: ignore[import]

from etl.dag.codegen import java_str
from etl.dag.schemas.params import (
    CountParams,
    MaxParams,
    MeanParams,
    MinParams,
    SumParams,
)
from etl.dag.visitors.abstract_visitor import AbstractVisitor

logger = logging.getLogger(__name__)


class AGGVisitor(AbstractVisitor):
    def __init__(self, task, buffer):
        self.buffer = buffer
        self.task = task

    def aliased(self, template: str, columns, prefix: str):
        """`$("x").max().as("max_x"), …` — colonne et alias sont des littéraux Java."""
        expressions = [
            f"$({java_str(col)}){template}.as({java_str(prefix + col)})"
            for col in columns
        ]
        self.buffer.append(", ".join(expressions))

    @dispatch(MeanParams)
    def visit(self, aggregation: MeanParams):
        self.aliased(".cast( DataTypes.FLOAT()).avg()", aggregation.columns, "mean_")

    @dispatch(MinParams)
    def visit(self, aggregation: MinParams):
        self.aliased(".min()", aggregation.columns, "min_")

    @dispatch(MaxParams)
    def visit(self, aggregation: MaxParams):
        self.aliased(".max()", aggregation.columns, "max_")

    @dispatch(SumParams)
    def visit(self, aggregation: SumParams):
        self.aliased(".sum()", aggregation.columns, "sum_")

    @dispatch(CountParams)
    def visit(self, aggregation: CountParams):
        self.buffer.append(f'$({java_str(aggregation.columns[0])}).count().as("count")')
