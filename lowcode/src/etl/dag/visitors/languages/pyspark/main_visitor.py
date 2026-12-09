# SPDX-License-Identifier: Apache-2.0
import logging

from multipledispatch import dispatch  # type: ignore[import]

from etl.dag import lineage
from etl.dag.codegen import literal_regex, py_list, py_literal, py_str, var
from etl.dag.portable import date_spec
from etl.dag.runtime import RUNTIME_IMPORT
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
from etl.dag.visitors.expressions import pyspark_expression
from etl.dag.visitors.languages.pandas.main_visitor import observed_frame
from etl.dag.visitors.languages.pyspark.aggregation_visitor import AggregationVisitor
from etl.dag.visitors.languages.pyspark.buffer import Buffer
from etl.dag.visitors.languages.pyspark.connector_visitor import ConnectorVisitor
from etl.dag.visitors.languages.pyspark.filter_visitor import FilterVisitor
from etl.dag.visitors.languages.pyspark.io_visitor import IOVisitor
from etl.dag.visitors.languages.pyspark.predict_model_visitor import PredictModelVisitor
from etl.dag.visitors.languages.pyspark.train_model_visitor import TrainModelVisitor
from etl.dag.visitors.utils import StringBuffer

logger = logging.getLogger(__name__)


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
        lines = task.params.number_of_lines if task.params else None
        argument = "" if lines is None else py_literal(lines)
        self.buffer.logic.append(f"{var('df', task.dependency[0])}.show({argument})")

    @dispatch(FilterTask)  # type: ignore[no-redef]
    def visit(self, task: FilterTask):
        visitor = FilterVisitor(task.dependency[0])
        logger.info(task)
        filter_string = visitor.visit(task.params)

        self.buffer.logic.append(
            f"{var('df', task.id)} = {var('df', task.dependency[0])}"
            f".filter({filter_string})"
        )
        self.buffer.modules.append("from pyspark.sql.functions import col")

    @dispatch(AggTask)
    def visit(self, task: AggTask):
        buffer = StringBuffer()
        buffer.append(
            f"{var('df', task.id)} = {var('df', task.dependency[0])}"
            f".groupBy({', '.join(py_str(c) for c in task.params.group_columns)})"
            f".agg("
        )

        visitor = AggregationVisitor(task=task, buffer=buffer)

        for agg in task.params.aggregations:
            visitor.visit(agg)
            self.buffer.modules.append(
                f"from pyspark.sql.functions import {agg.type.value}"
            )

        buffer.append(")")

        self.buffer.logic.append(buffer.get())

    @dispatch(OrderTask)  # type: ignore[no-redef]
    def visit(self, task: OrderTask):
        # `direction` est validée (asc ou desc) par OrderParams.
        columns = [
            f"col({py_str(columns['name'])}).{columns['direction']}()"
            for columns in task.params.columns
        ]
        self.buffer.logic.append(
            f"{var('df', task.id)} = {var('df', task.dependency[0])}"
            f".orderBy({', '.join(columns)})"
        )

        self.buffer.modules.append("from pyspark.sql.functions import col")

    @dispatch(RenameTask)  # type: ignore[no-redef]
    def visit(self, task: RenameTask):
        self.buffer.logic.append(
            f"{var('df', task.id)} = {var('df', task.dependency[0])}"
            f".withColumnRenamed({py_str(task.params.old_name)}, "
            f"{py_str(task.params.new_name)})"
        )

    @dispatch(DropTask)  # type: ignore[no-redef]
    def visit(self, task: DropTask):
        """Generate PySpark code given the parameters of the Drop task.

        Parameters
        ----------
        task : DropTask
            Task that contains all the information for a Drop operation.

        Returns
        -------
        str
            PySpark code for a Drop task.
        """
        self.buffer.logic.append(
            f"{var('df', task.id)} = {var('df', task.dependency[0])}"
            f".drop({', '.join(py_str(c) for c in task.params.columns)})"
        )

        self.buffer.modules.append("from pyspark.sql.functions import col")

    @dispatch(JoinTask)  # type: ignore[no-redef]
    def visit(self, task: JoinTask):
        """Generate PySpark code given the parameters of the join task.

        Parameters
        ----------
        task : JoinTask
            Task that contains all the information for a join operation.

        Returns
        -------
        str
            PySpark code for a join task.
        """
        left_columns = [column["left"] for column in task.params.columns]
        right_columns = [column["right"] for column in task.params.columns]
        left, right = var("df", task.dependency[0]), var("df", task.dependency[1])
        if left_columns == right_columns:
            on = py_list(left_columns)
        else:
            keys = [
                f"{left}[{py_str(left_key)}] == {right}[{py_str(right_key)}]"
                for left_key, right_key in zip(left_columns, right_columns)
            ]
            on = f"[{', '.join(keys)}]"
        self.buffer.logic.append(
            f"{var('df', task.id)} = {left}"
            f".join("
            f"other={right}, "
            f"on={on}, "
            f"how={py_str(task.params.join_type)})"
        )

    @dispatch(DistinctTask)  # type: ignore[no-redef]
    def visit(self, task: DistinctTask):
        """Generate PySpark code given the parameters of the Distinct task.

        Parameters
        ----------
        task : DistinctTask
            Task that contains all the information for a Distinct operation.

        Returns
        -------
        str
            PySpark code for a Distinct task.
        """
        self.buffer.logic.append(
            f"{var('df', task.id)} = {var('df', task.dependency[0])}"
            f".dropDuplicates(subset={py_literal(task.params.columns)})"
        )

    @dispatch(TrainModelTask)  # type: ignore[no-redef]
    def visit(self, task: TrainModelTask):
        visitor = TrainModelVisitor(task)
        logger.info(task)
        visitor.visit(task.params)
        self.buffer.append(visitor.buffer)

    @dispatch(PredictModelTask)  # type: ignore[no-redef]
    def visit(self, task: PredictModelTask):
        """Create a model prediction given a model and a dataset.

        Parameters
        ----------
        task : PredictModelTask

        Returns
        -------
        str
            Code for model prediction.
        """
        visitor = PredictModelVisitor()
        logger.info(task)
        visitor.visit(task)
        self.buffer.append(visitor.buffer)

    # ── Préparation de données (2026-09-28) ───────────────────────────────────

    SPARK_TYPES = {
        "int32": "int",
        "int64": "bigint",
        "str": "string",
        "bool": "boolean",
        "double": "double",
    }
    PIVOT_FUNCTIONS = {
        "sum": "sum",
        "mean": "avg",
        "min": "min",
        "max": "max",
        "count": "count",
    }
    STRING_FUNCTIONS = {"upper": "upper", "lower": "lower", "trim": "trim"}
    DATE_FUNCTIONS = {
        "year": "year",
        "quarter": "quarter",
        "month": "month",
        "day": "dayofmonth",
    }

    def emit(self, statement: str, *modules):
        self.buffer.logic.append(statement)
        self.buffer.modules.append("import pyspark.sql.functions as F")
        for module in modules:
            self.buffer.modules.append(module)

    @staticmethod
    def names(task):
        return var("df", task.dependency[0]), var("df", task.id)

    @staticmethod
    def window_spec(params) -> str:
        order = ", ".join(
            f"F.col({py_str(column['name'])}).{column['direction']}()"
            for column in params.order_by
        )
        if params.partition_by:
            partition = ", ".join(py_str(column) for column in params.partition_by)
            return f"Window.partitionBy({partition}).orderBy({order})"
        return f"Window.orderBy({order})"

    @dispatch(SelectTask)  # type: ignore[no-redef]
    def visit(self, task: SelectTask):
        src, out = self.names(task)
        self.emit(
            f"{out} = {src}.select({', '.join(py_str(c) for c in task.params.columns)})"
        )

    @dispatch(UnionTask)  # type: ignore[no-redef]
    def visit(self, task: UnionTask):
        chain = var("df", task.dependency[0]) + "".join(
            f".unionByName({var('df', dep)})" for dep in task.dependency[1:]
        )
        distinct = ".distinct()" if task.params.distinct else ""
        self.emit(f"{var('df', task.id)} = {chain}{distinct}")

    @dispatch(LimitTask)  # type: ignore[no-redef]
    def visit(self, task: LimitTask):
        src, out = self.names(task)
        self.emit(f"{out} = {src}.limit({int(task.params.n)})")

    @dispatch(SampleTask)  # type: ignore[no-redef]
    def visit(self, task: SampleTask):
        src, out = self.names(task)
        seed = "" if task.params.seed is None else f", seed={int(task.params.seed)}"
        self.emit(
            f"{out} = {src}.sample(fraction={py_literal(float(task.params.fraction))}{seed})"
        )

    @dispatch(ComputeTask)  # type: ignore[no-redef]
    def visit(self, task: ComputeTask):
        src, out = self.names(task)
        self.emit(
            f"{out} = {src}.withColumn({py_str(task.params.column)}, "
            f"{pyspark_expression(task.params.expression)})"
        )

    @dispatch(CastTask)  # type: ignore[no-redef]
    def visit(self, task: CastTask):
        src, out = self.names(task)
        casts = "".join(
            # ADR 0120 : `vector` = array<float>, lu depuis le texte JSON de la colonne (un
            # tableau Spark rendu en texte s'écrit aussi « [0.1, 0.2] ») ; illisible → null.
            f".withColumn({py_str(c.name)}, F.from_json(F.col({py_str(c.name)})"
            ".cast('string'), 'array<float>'))"
            if c.type.value == "vector"
            else f".withColumn({py_str(c.name)}, F.col({py_str(c.name)})"
            f".cast({py_str(self.SPARK_TYPES[c.type.value])}))"
            for c in task.params.columns
        )
        self.emit(f"{out} = {src}{casts}")

    @dispatch(FillNullTask)  # type: ignore[no-redef]
    def visit(self, task: FillNullTask):
        src, out = self.names(task)
        self.emit(f"{out} = {src}.fillna({py_literal(dict(task.params.values))})")

    @dispatch(DropNullTask)  # type: ignore[no-redef]
    def visit(self, task: DropNullTask):
        src, out = self.names(task)
        self.emit(
            f"{out} = {src}.dropna(how={py_str(task.params.how.value)}, "
            f"subset={py_list(task.params.columns)})"
        )

    @dispatch(PivotTask)  # type: ignore[no-redef]
    def visit(self, task: PivotTask):
        src, out = self.names(task)
        params = task.params
        function = self.PIVOT_FUNCTIONS[params.aggregation.value]
        self.emit(
            f"{out} = {src}.groupBy({', '.join(py_str(c) for c in params.index)})"
            f".pivot({py_str(params.pivot_column)}, {py_list(params.pivot_values)})"
            f".agg(F.{function}({py_str(params.value_column)}))"
        )

    @dispatch(UnpivotTask)  # type: ignore[no-redef]
    def visit(self, task: UnpivotTask):
        # Une sélection par colonne dépivotée, réunies : portable de Spark 3.0 à 4.x
        # (`DataFrame.unpivot` n'existe qu'à partir de 3.4).
        src, out = self.names(task)
        params = task.params
        ids = [f"F.col({py_str(c)})" for c in params.id_columns]
        selects = [
            f"{src}.select({', '.join(ids + [f'F.lit({py_str(c)}).alias({py_str(params.variable_column)})', f'F.col({py_str(c)}).alias({py_str(params.value_column)})'])})"
            for c in params.value_columns
        ]
        self.emit(
            f"{out} = " + ".unionByName(".join(selects) + ")" * (len(selects) - 1)
        )

    @dispatch(WindowTask)  # type: ignore[no-redef]
    def visit(self, task: WindowTask):
        src, out = self.names(task)
        params = task.params
        spec = self.window_spec(params)
        function = params.function.value
        if function == "cumulative_sum":
            # Cadre en LIGNES : un ex aequo n'hérite pas du cumul de son jumeau (le cadre
            # par défaut de Spark, RANGE, leur donnerait le même cumul).
            expression = (
                f"F.sum({py_str(params.column)}).over({spec}"
                ".rowsBetween(Window.unboundedPreceding, Window.currentRow))"
            )
        elif function in ("lag", "lead"):
            expression = (
                f"F.{function}({py_str(params.column)}, {int(params.lag_offset)})"
                f".over({spec})"
            )
        elif function in ("rolling_sum", "rolling_mean"):
            # Cadre de `size` lignes jusqu'à la ligne courante, comme `rolling` de Pandas.
            aggregate = "sum" if function == "rolling_sum" else "avg"
            expression = (
                f"F.{aggregate}({py_str(params.column)}).over({spec}"
                f".rowsBetween({-(int(params.size) - 1)}, Window.currentRow))"
            )
        else:
            expression = f"F.{function}().over({spec})"
        self.emit(
            f"{out} = {src}.withColumn({py_str(params.output)}, {expression})",
            "from pyspark.sql import Window",
        )

    @dispatch(ExplodeTask)  # type: ignore[no-redef]
    def visit(self, task: ExplodeTask):
        # `split` prend une expression régulière : le séparateur y est échappé
        # (`literal_regex`). `explode_outer` garde une ligne nulle, comme pandas.
        src, out = self.names(task)
        name = py_str(task.params.column)
        self.emit(
            f"{out} = {src}.withColumn({name}, F.explode_outer(F.split(F.col({name}), "
            f"{py_str(literal_regex(task.params.separator))})))"
        )

    @dispatch(StringTask)  # type: ignore[no-redef]
    def visit(self, task: StringTask):
        src, out = self.names(task)
        function = self.STRING_FUNCTIONS[task.params.operation.value]
        self.emit(
            f"{out} = {src}.withColumn({py_str(task.params.output or task.params.column)}, "
            f"F.{function}(F.col({py_str(task.params.column)})))"
        )

    @dispatch(DatePartTask)  # type: ignore[no-redef]
    def visit(self, task: DatePartTask):
        src, out = self.names(task)
        function = self.DATE_FUNCTIONS[task.params.part.value]
        self.emit(
            f"{out} = {src}.withColumn({py_str(task.params.output)}, "
            f"F.{function}(F.to_date(F.col({py_str(task.params.column)}))))"
        )

    # ── Lot « fonctions » (2026-10-27) ────────────────────────────────────────

    @dispatch(DeduplicateTask)  # type: ignore[no-redef]
    def visit(self, task: DeduplicateTask):
        # `row_number` sur la clé, nulls en dernier (comme Pandas), puis la ligne 1.
        src, out = self.names(task)
        params = task.params
        order = ", ".join(
            f"F.col({py_str(c['name'])}).{c['direction']}_nulls_last()"
            for c in params.order_by
        )
        keys = ", ".join(py_str(c) for c in params.keys)
        self.emit(
            f"{out} = {src}.withColumn('__graal_rn', F.row_number().over("
            f"Window.partitionBy({keys}).orderBy({order})))"
            ".filter(F.col('__graal_rn') == 1).drop('__graal_rn')",
            "from pyspark.sql import Window",
        )

    @dispatch(RegexTask)  # type: ignore[no-redef]
    def visit(self, task: RegexTask):
        # `regexp_extract` rend « » sans correspondance : `when(rlike)` rend null, comme
        # Pandas. Groupe 0 = toute la correspondance (numérotation de java.util.regex).
        src, out = self.names(task)
        params = task.params
        column = f"F.col({py_str(params.column)})"
        if params.operation.value == "extract":
            expression = (
                f"F.when({column}.rlike({py_str(params.pattern)}), "
                f"F.regexp_extract({column}, {py_str(params.pattern)}, "
                f"{int(params.group)}))"
            )
        else:
            expression = (
                f"F.regexp_replace({column}, {py_str(params.pattern)}, "
                f"{py_str(params.replacement)})"
            )
        self.emit(
            f"{out} = {src}.withColumn({py_str(params.output or params.column)}, "
            f"{expression})"
        )

    @dispatch(DateParseTask)  # type: ignore[no-redef]
    def visit(self, task: DateParseTask):
        src, out = self.names(task)
        params = task.params
        spec = date_spec(params.format)
        column = f"F.col({py_str(params.column)})"
        expression = (
            f"F.when({column}.rlike({py_str('^' + spec.shape + '$')}), "
            f"F.date_format(F.try_to_timestamp({column}, F.lit({py_str(spec.java)})), "
            f"{py_str(spec.output_java)}))"
        )
        # `try_to_timestamp` (Spark ≥ 3.5) : une date impossible (31/02) rend null, y
        # compris en mode ANSI (défaut de Spark 4, où `to_timestamp` lève). Spark 3 :
        # sous la politique par défaut (EXCEPTION), l'ancien analyseur lirait 31/02 et
        # Spark LÈVERAIT ; CORRECTED rend null.
        self.buffer.logic.append(
            "spark.conf.set('spark.sql.legacy.timeParserPolicy', 'CORRECTED')"
        )
        self.emit(
            f"{out} = {src}.withColumn({py_str(params.output or params.column)}, "
            f"{expression})"
        )

    @dispatch(BinTask)  # type: ignore[no-redef]
    def visit(self, task: BinTask):
        src, out = self.names(task)
        column = f"F.col({py_str(task.params.column)})"
        chain = "F"
        for low, high, label in task.params.intervals():
            chain += (
                f".when(({column} >= {py_literal(low)}) & ({column} < "
                f"{py_literal(high)}), F.lit({py_str(label)}))"
            )
        self.emit(f"{out} = {src}.withColumn({py_str(task.params.output)}, {chain})")

    # ── Lot L07 (2026-10-10) : contrôles qualité, aperçu ─────────────────────
    # Les contrôles s'évaluent par fonctions Spark (agrégats, jamais de collect massif).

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
