# SPDX-License-Identifier: Apache-2.0
import logging

from multipledispatch import dispatch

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
from etl.dag.visitors.languages import frames
from etl.dag.visitors.languages.dask.aggregation_visitor import AggregationVisitor
from etl.dag.visitors.languages.dask.buffer import Buffer
from etl.dag.visitors.languages.dask.connector_visitor import ConnectorVisitor
from etl.dag.visitors.languages.dask.filter_visitor import FilterVisitor
from etl.dag.visitors.languages.dask.io_visitor import IOVisitor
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

    @dispatch(ReadTask)
    def visit(self, task: ReadTask):
        self.visit_io(task=task)
        self.visit_connector(task=task)

    @dispatch(WriteTask)
    def visit(self, task: WriteTask):
        self.visit_io(task=task)
        self.visit_connector(task=task)

    @dispatch(PrintTask)  # type: ignore[no-redef]
    def visit(self, task: PrintTask):
        self.buffer.modules.append("import pandas as pd")

        self.buffer.logic.append("pd.set_option('display.max_columns', None)")

        self.buffer.logic.append(
            f"print({var('df', task.dependency[0])}"
            f".head({py_literal(task.params.number_of_lines)}, npartitions=-1))"
        )

    @dispatch(FilterTask)
    def visit(self, task: FilterTask):
        visitor = FilterVisitor(task.dependency[0])
        logger.info(task)
        filter_string = visitor.visit(task.params)

        # Un masque booléen et non plus `.query("…")` : la chaîne de requête était
        # elle-même un langage (pandas.eval) où les valeurs entraient sans échappement.
        self.buffer.logic.append(
            f"{var('df', task.id)} = {var('df', task.dependency[0])}[{filter_string}]"
        )

    @dispatch(OrderTask)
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
            # f".compute()"
        )

    @dispatch(RenameTask)
    def visit(self, task: RenameTask):
        self.buffer.logic.append(
            f"{var('df', task.id)} = "
            f"{var('df', task.dependency[0])}"
            f".rename("
            f"columns={py_literal({task.params.old_name: task.params.new_name})})"
            # f".compute()"
        )

    @dispatch(DropTask)
    def visit(self, task: DropTask):
        self.buffer.logic.append(
            f"{var('df', task.id)} = {var('df', task.dependency[0])}"
            f".drop(columns={py_list(task.params.columns)})"
            # f".compute()"
        )

    @dispatch(JoinTask)
    def visit(self, task: JoinTask):
        """Generate Dask code given the parameters of the join task.

        Parameters
        ----------
        task : JoinTask
            Task that contains all the information for a join operation.

        Returns
        -------
        str
            Dask code for a join task.
        """
        left_columns = [column["left"] for column in task.params.columns]
        right_columns = [column["right"] for column in task.params.columns]
        self.buffer.logic.append(
            f"{var('df', task.id)} = "
            f"{var('df', task.dependency[0])}"
            f".merge(right={var('df', task.dependency[1])}, "
            f"left_on={py_list(left_columns)}, "
            f"right_on={py_list(right_columns)}, "
            f"how={py_str(task.params.join_type)})"
            # f".compute()"
        )

    @dispatch(DistinctTask)
    def visit(self, task: DistinctTask):
        self.buffer.logic.append(
            f"{var('df', task.id)} = {var('df', task.dependency[0])}"
            f".drop_duplicates(subset={py_literal(task.params.columns)})"
            f".reset_index(drop=True)"
            # f".compute()"
        )

    @dispatch(AggTask)
    def visit(self, task: AggTask):
        buffer = StringBuffer()
        buffer.append(
            f"{var('df', task.id)} = "
            f"{var('df', task.dependency[0])}"
            f".groupby(by={py_list(task.params.group_columns)})"
            f".aggregate(**{{"
        )

        visitor = AggregationVisitor(task=task, buffer=buffer)
        for agg in task.params.aggregations:
            visitor.visit(agg)

        buffer.append("}).reset_index()")

        self.buffer.logic.append(buffer.get())

    # ── Préparation de données (2026-09-28) ───────────────────────────────────
    # Une instruction par entrée du tampon : le séparateur de `logic` indente chaque
    # entrée dans `main()`, pas les lignes d'une entrée multiligne.

    def emit(self, statements, *modules):
        for statement in statements:
            self.buffer.logic.append(statement)
        self.buffer.modules.append("import dask.dataframe as dd")
        for module in modules:
            self.buffer.modules.append(module)

    @staticmethod
    def names(task):
        return var("df", task.dependency[0]), var("df", task.id)

    @dispatch(SelectTask)
    def visit(self, task: SelectTask):
        self.emit(frames.select(*self.names(task), task.params))

    @dispatch(UnionTask)
    def visit(self, task: UnionTask):
        # Union PAR NOM de colonne : chaque table est réordonnée comme la première.
        first = var("df", task.dependency[0])
        others = [
            f"{var('df', dep)}[list({first}.columns)]" for dep in task.dependency[1:]
        ]
        distinct = ".drop_duplicates()" if task.params.distinct else ""
        self.emit(
            [
                f"{var('df', task.id)} = dd.concat([{', '.join([first, *others])}]){distinct}"
            ]
        )

    @dispatch(LimitTask)
    def visit(self, task: LimitTask):
        src, out = self.names(task)
        # `npartitions=-1` : les n premières lignes du jeu, pas de la première partition.
        self.emit(
            [f"{out} = {src}.head({int(task.params.n)}, npartitions=-1, compute=False)"]
        )

    @dispatch(SampleTask)
    def visit(self, task: SampleTask):
        src, out = self.names(task)
        self.emit(
            [
                f"{out} = {src}.sample(frac={py_literal(float(task.params.fraction))}, "
                f"random_state={py_literal(task.params.seed)})"
            ]
        )

    @dispatch(ComputeTask)
    def visit(self, task: ComputeTask):
        self.emit(frames.compute(*self.names(task), task.params))

    @dispatch(CastTask)
    def visit(self, task: CastTask):
        self.emit(
            frames.cast(*self.names(task), task.params, numeric="dd.to_numeric"),
            "import numpy as np",
        )

    @dispatch(FillNullTask)
    def visit(self, task: FillNullTask):
        self.emit(frames.fill_null(*self.names(task), task.params))

    @dispatch(DropNullTask)
    def visit(self, task: DropNullTask):
        self.emit(frames.drop_null(*self.names(task), task.params))

    @dispatch(PivotTask)
    def visit(self, task: PivotTask):
        # `pivot_table` de Dask exige une colonne catégorielle et UNE seule colonne
        # d'index : agrégation conditionnelle, comme Pandas et Beam.
        self.emit(frames.conditional_pivot(*self.names(task), task.params))

    @dispatch(UnpivotTask)
    def visit(self, task: UnpivotTask):
        self.emit(frames.unpivot(*self.names(task), task.params))

    @dispatch(WindowTask)
    def visit(self, task: WindowTask):
        # `rank` et `dense_rank` sont refusés par FrameworkVisitor (UnsupportedTaskError).
        src, out = self.names(task)
        params = task.params
        partition = list(params.partition_by)
        order = [column["name"] for column in params.order_by]
        ascending = [True] * len(partition) + [
            column["direction"] == "asc" for column in params.order_by
        ]
        statements = [
            f"{out} = {src}.sort_values(by={py_list(partition + order)}, "
            f"ascending={py_literal(ascending)})"
        ]
        output = py_str(params.output)
        if params.function == "row_number":
            if partition:
                expression = (
                    f"({out}.groupby({py_list(partition)}, dropna=False).cumcount() + 1)"
                    ".astype('int32')"
                )
                statements.append(
                    frames.assign(out, out, [(params.output, expression)])
                )
            else:
                statements.append(f"{out} = {out}.assign(**{{{output}: 1}})")
                statements.append(
                    frames.assign(
                        out,
                        out,
                        [(params.output, f"{out}[{output}].cumsum().astype('int32')")],
                    )
                )
        else:
            column = py_str(params.column)
            expression = (
                f"{out}.groupby({py_list(partition)}, dropna=False)[{column}].cumsum()"
                if partition
                else f"{out}[{column}].cumsum()"
            )
            statements.append(frames.assign(out, out, [(params.output, expression)]))
        self.emit(statements)

    @dispatch(ExplodeTask)
    def visit(self, task: ExplodeTask):
        self.emit(frames.explode(*self.names(task), task.params, dask=True))

    @dispatch(StringTask)
    def visit(self, task: StringTask):
        self.emit(frames.string(*self.names(task), task.params))

    @dispatch(DatePartTask)
    def visit(self, task: DatePartTask):
        self.emit(
            frames.date_part(
                *self.names(task), task.params, to_datetime="dd.to_datetime"
            )
        )

    # ── Lot « fonctions » (2026-10-27) ────────────────────────────────────────
    # Le code Pandas, appliqué partition par partition (`map_partitions`) : `str.extract`,
    # `pd.to_datetime(format=…)` et `pd.cut` n'ont pas d'équivalent différé dans Dask.

    @staticmethod
    def per_partition(src: str, out: str, name: str, expression: str) -> str:
        return (
            f"{out} = {src}.map_partitions(lambda frame: frame.assign("
            f"**{{{py_str(name)}: {expression}}}))"
        )

    @dispatch(DeduplicateTask)
    def visit(self, task: DeduplicateTask):
        # `shuffle(on=clé)` : toutes les lignes d'une clé dans la même partition, puis
        # le tri et la première ligne par clé, comme Pandas, dans chaque partition.
        src, out = self.names(task)
        self.emit(
            [
                f"{out} = {src}.shuffle(on={py_list(task.params.keys)}).map_partitions("
                f"lambda part: {frames.deduplicate_sort('part', task.params)}, "
                f"meta={src}._meta)"
            ]
        )

    @dispatch(RegexTask)
    def visit(self, task: RegexTask):
        src, out = self.names(task)
        expression = frames.regex_expression("frame", task.params)
        output = task.params.output or task.params.column
        self.emit([self.per_partition(src, out, output, expression)])

    @dispatch(DateParseTask)
    def visit(self, task: DateParseTask):
        src, out = self.names(task)
        expression = frames.date_parse_expression("frame", task.params)
        output = task.params.output or task.params.column
        self.emit(
            [self.per_partition(src, out, output, expression)], "import pandas as pd"
        )

    @dispatch(BinTask)
    def visit(self, task: BinTask):
        src, out = self.names(task)
        expression = frames.bin_expression("frame", task.params)
        self.emit(
            [self.per_partition(src, out, task.params.output, expression)],
            "import pandas as pd",
        )
