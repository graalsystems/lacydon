# SPDX-License-Identifier: Apache-2.0
import logging

from multipledispatch import dispatch  # type: ignore[import]

from etl.dag import lineage
from etl.dag.codegen import py_list, py_literal, py_str, var
from etl.dag.runtime import RUNTIME_IMPORT
from etl.dag.schemas.enums import ObjectType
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
    ExpectTask,
    ExplodeTask,
    FillNullTask,
    FilterTask,
    JoinTask,
    LimitTask,
    OrderTask,
    PivotTask,
    PredictModelTask,
    PreviewTask,
    PrintTask,
    ReadTask,
    RegexTask,
    RenameTask,
    SampleTask,
    SelectTask,
    StringTask,
    TrainModelTask,
    UnionTask,
    UnpivotTask,
    WindowTask,
    WriteTask,
)
from etl.dag.visitors.abstract_visitor import AbstractVisitor
from etl.dag.visitors.enums import OrderType
from etl.dag.visitors.languages import frames
from etl.dag.visitors.languages.pandas.aggregation_visitor import AggregationVisitor
from etl.dag.visitors.languages.pandas.buffer import Buffer
from etl.dag.visitors.languages.pandas.connector_visitor import ConnectorVisitor
from etl.dag.visitors.languages.pandas.filter_visitor import FilterVisitor
from etl.dag.visitors.languages.pandas.io_visitor import IOVisitor
from etl.dag.visitors.languages.pandas.predict_model_visitor import PredictModelVisitor
from etl.dag.visitors.languages.pandas.train_model_visitor import TrainModelVisitor
from etl.dag.visitors.utils import StringBuffer

logger = logging.getLogger(__name__)


def observed_frame(task):
    """La trame à observer après `task` (Pandas et PySpark), ou None (modèle)."""
    if isinstance(task, TrainModelTask):
        return None
    if isinstance(task, (ReadTask, WriteTask)) and task.params.type == ObjectType.MODEL:
        return None
    if isinstance(task, (WriteTask, PrintTask)):
        return var("df", task.dependency[0])
    return var("df", task.id)


class Visitor(AbstractVisitor):
    def __init__(self):
        self.buffer = Buffer()

    def visit_io(self, task):
        visitor = IOVisitor(task=task)
        # Une source CDC n'a pas d'objet : elle se visite par son connecteur.
        target = task.params.object
        visitor.visit(task.params.connector if target is None else target)
        self.buffer.append(visitor.buffer)

    # ── Lignage (lot L07, §8) : `gr.start` puis `gr.observe` après chaque tâche ──

    def before_tasks(self, dag):
        self.buffer.modules.append(RUNTIME_IMPORT)
        self.buffer.logic.append(
            f"gr.start({py_str(dag.id)}, {py_literal(lineage.plan(dag))})"
        )

    def after_task(self, task):
        frame = observed_frame(task)
        if frame is not None:
            self.buffer.logic.append(f"gr.observe({py_str(task.id)}, {frame})")

    def visit_connector(self, task):
        visitor = ConnectorVisitor()
        visitor.visit(task.params.connector)
        self.buffer.append(visitor.buffer)

    @dispatch(TrainModelTask)  # type: ignore[no-redef]
    def visit(self, task: TrainModelTask):
        visitor = TrainModelVisitor(task)
        logger.info(task)
        visitor.visit(task.params)
        self.buffer.append(visitor.buffer)
        self.buffer.modules.append(
            "from sklearn.model_selection import train_test_split"
        ).append("from sklearn import model_selection").append(
            "from sklearn.metrics import accuracy_score"
        )
        self.buffer.requirements.append("scikit-learn").append("pyarrow")

    @dispatch(PredictModelTask)  # type: ignore[no-redef]
    def visit(self, task: PredictModelTask):
        visitor = PredictModelVisitor()
        logger.info(task)
        visitor.visit(task)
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
        self.buffer.logic.append(
            f"print({var('df', task.dependency[0])}"
            f".head({py_literal(task.params.number_of_lines)}))"
        )

    @dispatch(FilterTask)  # type: ignore[no-redef]
    def visit(self, task: FilterTask):
        visitor = FilterVisitor(task.dependency[0])
        logger.info(task)
        filter_string = visitor.visit(task.params)

        self.buffer.logic.append(
            f"{var('df', task.id)} = {var('df', task.dependency[0])}[{filter_string}]"
            f".reset_index(drop=True)"
        )

    @dispatch(AggTask)
    def visit(self, task: AggTask):
        buffer = StringBuffer()
        buffer.append(
            f"{var('df', task.id)} = {var('df', task.dependency[0])}"
            f".groupby(by={py_list(task.params.group_columns)})"
            f".agg(**{{"
        )
        visitor = AggregationVisitor(task=task, buffer=buffer)
        for agg in task.params.aggregations:
            visitor.visit(agg)

        buffer.append("}).reset_index()")

        self.buffer.logic.append(buffer.get())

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
            f".reset_index(drop=True)"
        )

    @dispatch(RenameTask)  # type: ignore[no-redef]
    def visit(self, task: RenameTask):
        self.buffer.logic.append(
            f"{var('df', task.id)} = "
            f"{var('df', task.dependency[0])}"
            f".rename(columns="
            f"{py_literal({task.params.old_name: task.params.new_name})})"
            f".reset_index(drop=True)"
        )

    @dispatch(DropTask)  # type: ignore[no-redef]
    def visit(self, task: DropTask):
        """Generate Pandas code given the parameters of the drop task.

        Parameters
        ----------
        task : DropTask
            Task that contains all the information for a drop operation.

        Returns
        -------
        str
            Pandas code for a drop task.
        """
        self.buffer.logic.append(
            f"{var('df', task.id)} = {var('df', task.dependency[0])}"
            f".drop(columns={py_list(task.params.columns)})"
            f".reset_index(drop=True)"
        )

    @dispatch(JoinTask)  # type: ignore[no-redef]
    def visit(self, task: JoinTask):
        """Generate Pandas code given the parameters of the join task.

        Parameters
        ----------
        task : JoinTask
            Task that contains all the information for a join operation.

        Returns
        -------
        str
            Pandas code for a join task.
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
            f".reset_index(drop=True)"
        )

    @dispatch(DistinctTask)  # type: ignore[no-redef]
    def visit(self, task: DistinctTask):
        self.buffer.logic.append(
            f"{var('df', task.id)} = {var('df', task.dependency[0])}"
            f".drop_duplicates(subset={py_literal(task.params.columns)})"
            f".reset_index(drop=True)"
        )

    # ── Préparation de données (2026-09-28) ───────────────────────────────────

    def emit(self, statements, *modules):
        for statement in statements:
            self.buffer.logic.append(statement)
        self.buffer.modules.append("import pandas as pd")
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
        # Union PAR NOM de colonne : chaque table est réordonnée comme la première.
        first = var("df", task.dependency[0])
        others = [f"{var('df', dep)}[{first}.columns]" for dep in task.dependency[1:]]
        distinct = (
            ".drop_duplicates().reset_index(drop=True)" if task.params.distinct else ""
        )
        self.emit(
            [
                f"{var('df', task.id)} = pd.concat([{', '.join([first, *others])}], "
                f"ignore_index=True){distinct}"
            ]
        )

    @dispatch(LimitTask)  # type: ignore[no-redef]
    def visit(self, task: LimitTask):
        src, out = self.names(task)
        self.emit([f"{out} = {src}.head({int(task.params.n)}).reset_index(drop=True)"])

    @dispatch(SampleTask)  # type: ignore[no-redef]
    def visit(self, task: SampleTask):
        src, out = self.names(task)
        self.emit(
            [
                f"{out} = {src}.sample(frac={py_literal(float(task.params.fraction))}, "
                f"random_state={py_literal(task.params.seed)}).reset_index(drop=True)"
            ]
        )

    @dispatch(ComputeTask)  # type: ignore[no-redef]
    def visit(self, task: ComputeTask):
        self.emit(frames.compute(*self.names(task), task.params))

    @dispatch(CastTask)  # type: ignore[no-redef]
    def visit(self, task: CastTask):
        modules = ["import numpy as np"]
        if any(column.type.value == "vector" for column in task.params.columns):
            modules.append(RUNTIME_IMPORT)
        self.emit(frames.cast(*self.names(task), task.params), *modules)

    @dispatch(FillNullTask)  # type: ignore[no-redef]
    def visit(self, task: FillNullTask):
        self.emit(frames.fill_null(*self.names(task), task.params))

    @dispatch(DropNullTask)  # type: ignore[no-redef]
    def visit(self, task: DropNullTask):
        self.emit(
            frames.drop_null(*self.names(task), task.params, ".reset_index(drop=True)")
        )

    @dispatch(PivotTask)  # type: ignore[no-redef]
    def visit(self, task: PivotTask):
        # Agrégation conditionnelle plutôt que `pivot_table` : `pivot_table(aggfunc="sum")`
        # rend 0 pour un groupe dont toutes les valeurs sont nulles, Spark rend null.
        # Même code, donc même résultat, que Dask et Beam.
        self.emit(frames.conditional_pivot(*self.names(task), task.params))

    @dispatch(UnpivotTask)  # type: ignore[no-redef]
    def visit(self, task: UnpivotTask):
        self.emit(frames.unpivot(*self.names(task), task.params))

    @dispatch(WindowTask)  # type: ignore[no-redef]
    def visit(self, task: WindowTask):
        src, out = self.names(task)
        params = task.params
        partition = list(params.partition_by)
        order = [column["name"] for column in params.order_by]
        ascending = [True] * len(partition) + [
            column["direction"] == "asc" for column in params.order_by
        ]
        # Tri stable par partition puis par ordre : les ex aequo gardent leur ordre
        # d'arrivée, et chaque partition est contiguë.
        statements = [
            f"{out} = {src}.sort_values(by={py_list(partition + order)}, "
            f"ascending={py_literal(ascending)}, kind='stable').reset_index(drop=True)"
        ]
        keys = f"[{', '.join(f'{out}[{py_str(c)}]' for c in partition)}]"
        grouped = f"{out}.groupby({py_list(partition)}, sort=False, dropna=False)"
        row_number = (
            f"({grouped}.cumcount() + 1)"
            if partition
            else f"pd.Series(range(1, len({out}) + 1), index={out}.index)"
        )
        function = params.function.value
        if function == "row_number":
            expression = f"{row_number}.astype('int32')"
        elif function == "rank":
            # Le rang d'une ligne est le numéro de la PREMIÈRE ligne de ses ex aequo.
            ties = f"[{', '.join(f'{out}[{py_str(c)}]' for c in partition + order)}]"
            expression = (
                f"{row_number}.groupby({ties}, dropna=False).transform('min')"
                f".astype('int32')"
            )
        elif function == "dense_rank":
            first = f"(~{out}.duplicated(subset={py_list(partition + order)}))"
            expression = (
                f"{first}.groupby({keys}, dropna=False).cumsum().astype('int32')"
                if partition
                else f"{first}.cumsum().astype('int32')"
            )
        elif function == "cumulative_sum":
            expression = (
                f"{grouped}[{py_str(params.column)}].cumsum()"
                if partition
                else f"{out}[{py_str(params.column)}].cumsum()"
            )
        else:
            expression = self.shifted(out, grouped, partition, params)
        statements.append(frames.assign(out, out, [(params.output, expression)]))
        self.emit(statements)

    @staticmethod
    def shifted(out, grouped, partition, params) -> str:
        """`lag`/`lead` : `shift` par partition ; `rolling_*` : cadre de `size` lignes
        jusqu'à la ligne courante, partiel en tête (`min_periods=1`), nulls ignorés."""
        source = f"[{py_str(params.column)}]"
        series = f"{grouped}{source}" if partition else f"{out}{source}"
        function = params.function.value
        if function in ("lag", "lead"):
            offset = params.lag_offset if function == "lag" else -params.lag_offset
            return f"{series}.shift({int(offset)})"
        method = "sum" if function == "rolling_sum" else "mean"
        rolling = f"rolling({int(params.size)}, min_periods=1).{method}()"
        if partition:
            return f"{series}.transform(lambda s: s.{rolling})"
        return f"{series}.{rolling}"

    @dispatch(ExplodeTask)  # type: ignore[no-redef]
    def visit(self, task: ExplodeTask):
        self.emit(frames.explode(*self.names(task), task.params, ", ignore_index=True"))

    @dispatch(StringTask)  # type: ignore[no-redef]
    def visit(self, task: StringTask):
        self.emit(frames.string(*self.names(task), task.params))

    @dispatch(DatePartTask)  # type: ignore[no-redef]
    def visit(self, task: DatePartTask):
        self.emit(frames.date_part(*self.names(task), task.params))

    # ── Lot « fonctions » (2026-10-27) ────────────────────────────────────────

    @dispatch(DeduplicateTask)  # type: ignore[no-redef]
    def visit(self, task: DeduplicateTask):
        src, out = self.names(task)
        self.emit(
            [
                f"{out} = {frames.deduplicate_sort(src, task.params)}.reset_index(drop=True)"
            ]
        )

    @dispatch(RegexTask)  # type: ignore[no-redef]
    def visit(self, task: RegexTask):
        src, out = self.names(task)
        output = task.params.output or task.params.column
        self.emit(
            [
                frames.assign(
                    src, out, [(output, frames.regex_expression(src, task.params))]
                )
            ]
        )

    @dispatch(DateParseTask)  # type: ignore[no-redef]
    def visit(self, task: DateParseTask):
        src, out = self.names(task)
        output = task.params.output or task.params.column
        expression = frames.date_parse_expression(src, task.params)
        self.emit([frames.assign(src, out, [(output, expression)])])

    @dispatch(BinTask)  # type: ignore[no-redef]
    def visit(self, task: BinTask):
        src, out = self.names(task)
        expression = frames.bin_expression(src, task.params)
        self.emit([frames.assign(src, out, [(task.params.output, expression)])])

    # ── Lot L07 (2026-10-10) : contrôles qualité, aperçu ─────────────────────

    @dispatch(ExpectTask)  # type: ignore[no-redef]
    def visit(self, task: ExpectTask):
        src, out = self.names(task)
        self.buffer.modules.append(RUNTIME_IMPORT)
        self.buffer.logic.append(
            f"gr.expect({py_str(task.id)}, {src}, "
            f"{py_literal(task.params.checks_literal())})"
        )
        self.buffer.logic.append(f"{out} = {src}")

    @dispatch(PreviewTask)  # type: ignore[no-redef]
    def visit(self, task: PreviewTask):
        src, out = self.names(task)
        self.buffer.modules.append(RUNTIME_IMPORT)
        self.buffer.logic.append(
            f"gr.preview({py_str(task.dependency[0])}, {src}, {int(task.params.limit)})"
        )
        self.buffer.logic.append(f"{out} = {src}")
