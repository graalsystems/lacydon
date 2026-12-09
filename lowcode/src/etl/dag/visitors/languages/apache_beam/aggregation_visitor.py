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
    def __init__(self, task, buffer, row_buffer):
        self.buffer = buffer
        self.row_buffer = row_buffer
        self.task = task

    def field(self, column: str, combiner: str, alias: str):
        """`.aggregate_field("colonne", fn, "alias")` et `"alias": getattr(word, "alias")`."""
        self.buffer.append(
            f".aggregate_field({py_str(column)}, {combiner}, {py_str(alias)}) "
        )
        self.row_buffer.append(f"{py_str(alias)}: getattr(word, {py_str(alias)}), ")

    @dispatch(MeanParams)
    def visit(self, aggregation: MeanParams):
        for col in aggregation.columns:
            self.field(col, "MeanCombineFn()", f"mean_{col}")

    @dispatch(MinParams)
    def visit(self, aggregation: MinParams):
        for col in aggregation.columns:
            self.field(col, "min", f"min_{col}")

    @dispatch(MaxParams)
    def visit(self, aggregation: MaxParams):
        for col in aggregation.columns:
            self.field(col, "max", f"max_{col}")

    @dispatch(SumParams)
    def visit(self, aggregation: SumParams):
        for col in aggregation.columns:
            self.field(col, "sum", f"sum_{col}")

    @dispatch(CountParams)
    def visit(self, aggregation: CountParams):
        for col in aggregation.columns:
            self.field(col, "CountCombineFn()", "count")
