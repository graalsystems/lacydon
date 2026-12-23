# SPDX-License-Identifier: Apache-2.0
import logging

from multipledispatch import dispatch  # type: ignore[import]

from etl.dag.codegen import py_list, py_literal, py_str, var
from etl.dag.schemas.tasks import (
    AggTask,
    BinTask,
    CastTask,
    ComputeTask,
    DateParseTask,
    DatePartTask,
    DeduplicateTask,
    DistinctTask,
    DropNullTask,
    DropTask,
    ExplodeTask,
    FillNullTask,
    FilterTask,
    JoinTask,
    LimitTask,
    OrderTask,
    PivotTask,
    PrintTask,
    ReadTask,
    RegexTask,
    RenameTask,
    SampleTask,
    SelectTask,
    StringTask,
    UnionTask,
    UnpivotTask,
    WindowTask,
    WriteTask,
)
from etl.dag.visitors.abstract_visitor import AbstractVisitor
from etl.dag.visitors.enums import OrderType
from etl.dag.visitors.expressions import frame_expression
from etl.dag.visitors.languages import frames
from etl.dag.visitors.languages.apache_beam.aggregation_visitor import (
    AggregationVisitor,
)
from etl.dag.visitors.languages.apache_beam.buffer import Buffer
from etl.dag.visitors.languages.apache_beam.connector_visitor import ConnectorVisitor
from etl.dag.visitors.languages.apache_beam.filter_visitor import FilterVisitor
from etl.dag.visitors.languages.apache_beam.io_visitor import IOVisitor
from etl.dag.visitors.utils import StringBuffer

logger = logging.getLogger(__name__)


class Visitor(AbstractVisitor):
    def __init__(self):
        self.buffer = Buffer()

    def visit_io(self, task):
        visitor = IOVisitor(task=task)
        visitor.visit(task.params.object)
        self.buffer.append(visitor.buffer)

    def visit_connector(self, task):
        visitor = ConnectorVisitor()
        visitor.visit(task.params.connector)
        self.buffer.append(visitor.buffer)

    @dispatch(ReadTask)  # type: ignore[no-redef]
    def visit(self, task: ReadTask):
        self.visit_io(task=task)
        self.visit_connector(task=task)

    @dispatch(WriteTask)  # type: ignore[no-redef]
    def visit(self, task: WriteTask):
        self.visit_io(task=task)
        self.visit_connector(task=task)

    @dispatch(PrintTask)  # type: ignore[no-redef]
    def visit(self, task: PrintTask):
        self.buffer.logic.append("output = []")
        self.buffer.logic.append("def collect(row):")
        self.buffer.logic.append("   output.append(row)")
        self.buffer.logic.append("   return True")
        self.buffer.logic.append(
            f"{var('df', task.dependency[0])} | 'print' >> beam.Map(collect)"
        )
        self.buffer.logic.append("result = p.run()")
        self.buffer.logic.append(
            f"print(output[:{py_literal(task.params.number_of_lines)}])"
        )

    @dispatch(FilterTask)  # type: ignore[no-redef]
    def visit(self, task: FilterTask):
        visitor = FilterVisitor(task.dependency[0])
        logger.info(task)
        filter_string = visitor.visit(task.params)

        self.buffer.logic.append(
            f"{var('df', task.id)} = {var('df', task.dependency[0])}[{filter_string}]"
        )

    @dispatch(AggTask)
    def visit(self, task: AggTask):
        self.buffer.logic.append(
            f"pcollection = to_pcollection({var('df', task.dependency[0])})"
        )

        buffer = StringBuffer()
        row_buffer = StringBuffer()

        # `beam.Row(**{"column": getattr(word, "column")})`: the column name
        # stays a literal, whereas `column=word.column` turned it into code.
        row_buffer.append("| 'ToRows' >> beam.Map(lambda word: beam.Row(**{")

        for col in task.params.group_columns:
            row_buffer.append(f"{py_str(col)}: getattr(word, {py_str(col)}), ")

        group_columns = [py_str(col) for col in task.params.group_columns]

        buffer.append(
            f"{var('df', task.id)} = ( pcollection"
            f"| beam.GroupBy({', '.join(group_columns)})"
        )

        visitor = AggregationVisitor(task=task, buffer=buffer, row_buffer=row_buffer)

        for agg in task.params.aggregations:
            visitor.visit(agg)

        visitor.row_buffer.append("})))")
        visitor.buffer.append(visitor.row_buffer.get())

        self.buffer.logic.append(visitor.buffer.get())

        self.buffer.logic.append(
            f"{var('df', task.id)} = to_dataframe({var('df', task.id)})"
        )

        self.buffer.modules.append("from apache_beam import dataframe")
        self.buffer.modules.append(
            "from apache_beam.transforms.combiners import MeanCombineFn,CountCombineFn"
        )
        self.buffer.modules.append(
            "from apache_beam.dataframe.convert import to_pcollection,to_dataframe"
        )

    @dispatch(OrderTask)  # type: ignore[no-redef]
    def visit(self, task: OrderTask):
        # get the direction of each column
        directions = [
            True if x["direction"] == OrderType.ASC else False
            for x in task.params.columns
        ]
        # concatenate the name of the columns and the direction for sorting
        names = py_list(column["name"] for column in task.params.columns)
        sort_string = f"{names}, ascending={py_literal(directions)}"

        self.buffer.logic.append(
            f"{var('df', task.id)} = "
            f"{var('df', task.dependency[0])}"
            f".sort_values(by={sort_string}, "
            f"axis=0)"
        )

    @dispatch(RenameTask)  # type: ignore[no-redef]
    def visit(self, task: RenameTask):
        self.buffer.logic.append(
            f"{var('df', task.id)} = "
            f"{var('df', task.dependency[0])}"
            f".rename(columns="
            f"{py_literal({task.params.old_name: task.params.new_name})})"
        )

    @dispatch(DropTask)  # type: ignore[no-redef]
    def visit(self, task: DropTask):
        self.buffer.logic.append(
            f"{var('df', task.id)} = {var('df', task.dependency[0])}"
            f".drop(columns={py_list(task.params.columns)})"
        )

    @dispatch(JoinTask)  # type: ignore[no-redef]
    def visit(self, task: JoinTask):
        """Generate Apache Beam code given the parameters of the join task.


        To support distributed processing, Beam invokes DataFrame operations on
        subsets of data in parallel. Some DataFrame operations can’t be
        parallelized (such as merging), and these operations raise a
        NonParallelOperation error by default.

        Parameters
        ----------
        task : JoinTask
            Task that contains all the information for a join operation.

        Returns
        -------
        str
            Apache Beam code for a join task.
        """
        left_columns = [column["left"] for column in task.params.columns]
        right_columns = [column["right"] for column in task.params.columns]

        self.buffer.logic.append(
            f"with dataframe.allow_non_parallel_operations():"
            f"{var('df', task.id)} = "
            f"{var('df', task.dependency[0])}"
            f".merge(right={var('df', task.dependency[1])}, "
            f"left_on={py_list(left_columns)}, "
            f"right_on={py_list(right_columns)}, "
            f"how={py_str(task.params.join_type)})"
        )

        self.buffer.modules.append("from apache_beam import dataframe")

    @dispatch(DistinctTask)  # type: ignore[    no-redef]
    def visit(self, task: DistinctTask):
        self.buffer.logic.append(
            f"{var('df', task.id)} = {var('df', task.dependency[0])}"
            f".drop_duplicates("
            f'keep = "any", '
            f"subset = {py_literal(task.params.columns)})"
        )

    # ── Data preparation (2026-09-28) ─────────────────────────────────────────
    # Beam's DataFrame API. What depends on row order (limit, window) is
    # refused by FrameworkVisitor (UnsupportedTaskError); what the DataFrame API does not
    # parallelize goes down to the PCollection level (union, sample) or runs under
    # `allow_non_parallel_operations` (pivot), like the existing join.

    def emit(self, statements, *modules):
        for statement in statements:
            self.buffer.logic.append(statement)
        self.buffer.modules.append("import apache_beam as beam")
        for module in modules:
            self.buffer.modules.append(module)

    @staticmethod
    def names(task):
        return var("df", task.dependency[0]), var("df", task.id)

    @dispatch(SelectTask)  # type: ignore[no-redef]
    def visit(self, task: SelectTask):
        self.emit(frames.select(*self.names(task), task.params))

    @dispatch(UnionTask)  # type: ignore[no-redef]
    def visit(self, task: UnionTask):
        # `pd.concat` is not deferred: the tables become PCollections, reordered
        # like the first one (union BY NAME), then `Flatten`.
        first = var("df", task.dependency[0])
        frames_ = [first] + [
            f"{var('df', dep)}[list({first}.columns)]" for dep in task.dependency[1:]
        ]
        # Deduplication on the PCollection (`beam.Distinct`, key = encoded row):
        # Beam DataFrame's `drop_duplicates` fails as soon as a row holds a null.
        label = f"union {task.id}"
        distinct = (
            f" | {py_str(label + ' distinct')} >> beam.Distinct()"
            if task.params.distinct
            else ""
        )
        statements = [
            f"{var('df', task.id)} = to_dataframe("
            f"to_pcollection({', '.join(frames_)}, label={py_str(label + ' in')}) "
            f"| {py_str(label)} >> beam.Flatten(){distinct}, label={py_str(label + ' out')})"
        ]
        self.emit(
            statements,
            "from apache_beam.dataframe.convert import to_pcollection,to_dataframe",
        )

    @dispatch(LimitTask)  # type: ignore[no-redef]
    def visit(self, task: LimitTask):
        raise NotImplementedError("limit: refused for Beam by FrameworkVisitor")

    @dispatch(WindowTask)  # type: ignore[no-redef]
    def visit(self, task: WindowTask):
        raise NotImplementedError("window: refused for Beam by FrameworkVisitor")

    @dispatch(SampleTask)  # type: ignore[no-redef]
    def visit(self, task: SampleTask):
        # `DataFrame.sample(frac=…)` is not implemented by Beam: Bernoulli sampling
        # on the PCollection (the generator is a default argument, created once).
        src, out = self.names(task)
        seed = "" if task.params.seed is None else str(int(task.params.seed))
        label = f"sample {task.id}"
        self.emit(
            [
                f"{out} = to_dataframe(to_pcollection({src}, label={py_str(label + ' in')}) "
                f"| {py_str(label)} >> beam.Filter("
                f"lambda _row, _rng=random.Random({seed}): "
                f"_rng.random() < {py_literal(float(task.params.fraction))}), "
                f"label={py_str(label + ' out')})"
            ],
            "import random",
            "from apache_beam.dataframe.convert import to_pcollection,to_dataframe",
        )

    @dispatch(ComputeTask)  # type: ignore[no-redef]
    def visit(self, task: ComputeTask):
        # Per partition: Beam refuses to assign a scalar (expression without a column).
        src, out = self.names(task)
        expression = frame_expression("frame", task.params.expression)
        self.emit(
            [frames.assign_per_partition(src, out, [(task.params.column, expression)])]
        )

    @dispatch(CastTask)  # type: ignore[no-redef]
    def visit(self, task: CastTask):
        # Per partition: `pd.to_numeric` and `np.trunc` are not deferred by Beam.
        src, out = self.names(task)
        pairs = frames.cast_pairs("frame", task.params)
        self.emit(
            [frames.assign_per_partition(src, out, pairs)],
            "import numpy as np",
            "import pandas as pd",
        )

    @dispatch(FillNullTask)  # type: ignore[no-redef]
    def visit(self, task: FillNullTask):
        self.emit(frames.fill_null(*self.names(task), task.params))

    @dispatch(DropNullTask)  # type: ignore[no-redef]
    def visit(self, task: DropNullTask):
        self.emit(frames.drop_null(*self.names(task), task.params))

    @dispatch(PivotTask)  # type: ignore[no-redef]
    def visit(self, task: PivotTask):
        statements = frames.conditional_pivot(*self.names(task), task.params)
        self.emit(
            ["with dataframe.allow_non_parallel_operations():"]
            + [f"    {statement}" for statement in statements],
            "from apache_beam import dataframe",
        )

    @dispatch(UnpivotTask)  # type: ignore[no-redef]
    def visit(self, task: UnpivotTask):
        # `ignore_index=True` (the default) depends on row order: refused by Beam.
        self.emit(
            frames.unpivot(*self.names(task), task.params, ", ignore_index=False")
        )

    @dispatch(ExplodeTask)  # type: ignore[no-redef]
    def visit(self, task: ExplodeTask):
        self.emit(frames.explode(*self.names(task), task.params))

    @dispatch(StringTask)  # type: ignore[no-redef]
    def visit(self, task: StringTask):
        self.emit(frames.string(*self.names(task), task.params))

    @dispatch(DatePartTask)  # type: ignore[no-redef]
    def visit(self, task: DatePartTask):
        # Per partition: `pd.to_datetime` is not deferred by Beam.
        src, out = self.names(task)
        expression = frames.date_expression("frame", task.params)
        self.emit(
            [frames.assign_per_partition(src, out, [(task.params.output, expression)])],
            "import pandas as pd",
        )

    # ── "Functions" lot (2026-10-27) ──────────────────────────────────────────
    # Per partition: `str.extract`, `pd.to_datetime(format=…)` and `pd.cut` are not
    # deferred by Beam. Ordered deduplication is refused by FrameworkVisitor.

    @dispatch(DeduplicateTask)  # type: ignore[no-redef]
    def visit(self, task: DeduplicateTask):
        raise NotImplementedError("deduplicate: refused for Beam by FrameworkVisitor")

    @dispatch(RegexTask)  # type: ignore[no-redef]
    def visit(self, task: RegexTask):
        src, out = self.names(task)
        expression = frames.regex_expression("frame", task.params)
        output = task.params.output or task.params.column
        self.emit([frames.assign_per_partition(src, out, [(output, expression)])])

    @dispatch(DateParseTask)  # type: ignore[no-redef]
    def visit(self, task: DateParseTask):
        src, out = self.names(task)
        expression = frames.date_parse_expression("frame", task.params)
        output = task.params.output or task.params.column
        self.emit(
            [frames.assign_per_partition(src, out, [(output, expression)])],
            "import pandas as pd",
        )

    @dispatch(BinTask)  # type: ignore[no-redef]
    def visit(self, task: BinTask):
        src, out = self.names(task)
        expression = frames.bin_expression("frame", task.params)
        self.emit(
            [frames.assign_per_partition(src, out, [(task.params.output, expression)])],
            "import pandas as pd",
        )
