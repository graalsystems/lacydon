# SPDX-License-Identifier: Apache-2.0
import logging

from multipledispatch import dispatch

from etl.dag.codegen import (
    java_args,
    java_literal,
    java_number,
    java_str,
    literal_regex,
    var,
)
from etl.dag.portable import date_spec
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
from etl.dag.visitors.expressions import java_expression
from etl.dag.visitors.languages.java.aggregation_visitor import AggregationVisitor
from etl.dag.visitors.languages.java.buffer import Buffer
from etl.dag.visitors.languages.java.connector_visitor import ConnectorVisitor
from etl.dag.visitors.languages.java.filter_visitor import FilterVisitor
from etl.dag.visitors.languages.java.io_visitor import IOVisitor
from etl.dag.visitors.utils import StringBuffer

logger = logging.getLogger(__name__)


class Visitor(AbstractVisitor):
    """Main visitor."""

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
    def visit(self, task):
        self.visit_io(task=task)
        self.visit_connector(task=task)

    @dispatch(WriteTask)  # type: ignore[no-redef]
    def visit(self, task):
        self.visit_io(task=task)
        self.visit_connector(task=task)

    @dispatch(PrintTask)  # type: ignore[no-redef]
    def visit(self, task: PrintTask):
        lines = task.params.number_of_lines if task.params else None
        argument = "" if lines is None else str(int(lines))
        self.buffer.logic.append(f"{var('df', task.dependency[0])}.show({argument});")

    @dispatch(FilterTask)  # type: ignore[no-redef]
    def visit(self, task: FilterTask):
        visitor = FilterVisitor(task.dependency[0])

        self.buffer.logic.append(
            f"Dataset<Row> {var('df', task.id)} = {var('df', task.dependency[0])}"
            f".filter({visitor.visit(task.params)});"
        )

        self.buffer.modules.append("import org.apache.spark.sql.Row;").append(
            "import org.apache.spark.sql.Dataset;"
        ).append("import org.apache.spark.sql.functions;")

    @dispatch(OrderTask)  # type: ignore[no-redef]
    def visit(self, task: OrderTask):
        # `direction` est validée (asc ou desc) par OrderParams.
        source = var("df", task.dependency[0])
        columns = [
            f"{source}.col({java_str(columns['name'])}).{columns['direction']}()"
            for columns in task.params.columns
        ]
        self.buffer.logic.append(
            f"Dataset<Row> {var('df', task.id)} = {source}"
            f".orderBy({', '.join(columns)});"
        )

        self.buffer.modules.append("import org.apache.spark.sql.Row;").append(
            "import org.apache.spark.sql.Dataset;"
        )

    @dispatch(RenameTask)  # type: ignore[no-redef]
    def visit(self, task: RenameTask):
        self.buffer.logic.append(
            f"Dataset<Row> {var('df', task.id)} = {var('df', task.dependency[0])}"
            f".withColumnRenamed({java_str(task.params.old_name)}, "
            f"{java_str(task.params.new_name)});"
        )

        self.buffer.modules.append("import org.apache.spark.sql.Row;").append(
            "import org.apache.spark.sql.Dataset;"
        )

    @dispatch(DropTask)  # type: ignore[no-redef]
    def visit(self, task: DropTask):
        self.buffer.logic.append(
            f"Dataset<Row> {var('df', task.id)} = {var('df', task.dependency[0])}"
            f".drop({java_args(task.params.columns)});"
        )

        self.buffer.modules.append("import org.apache.spark.sql.Row;").append(
            "import org.apache.spark.sql.Dataset;"
        )

    @dispatch(AggTask)
    def visit(self, task: AggTask):
        buffer = StringBuffer()
        buffer.append(
            f"Dataset<Row> {var('df', task.id)} = {var('df', task.dependency[0])}"
            f".groupBy({java_args(task.params.group_columns)})"
            f".agg("
        )

        visitor = AggregationVisitor(task=task, buffer=buffer)

        for agg in task.params.aggregations:
            visitor.visit(agg)
            if agg != task.params.aggregations[-1]:
                buffer.append(", ")

        buffer.append(");")
        self.buffer.logic.append(buffer.get())

        self.buffer.modules.append("import org.apache.spark.sql.Row;")
        self.buffer.modules.append("import org.apache.spark.sql.Dataset;")
        self.buffer.modules.append("import org.apache.spark.sql.functions;")

    @dispatch(JoinTask)  # type: ignore[no-redef]
    def visit(self, task: JoinTask):
        """Generate JavaSpark code given the parameters of the join task.

        Parameters
        ----------
        task : JoinTask
            Task that represents a join.

        Returns
        -------
        str
            JavaSpark code for a join task.
        """
        left, right = var("df", task.dependency[0]), var("df", task.dependency[1])
        columns_to_merge = [
            f"({left}.col({java_str(columns['left'])})"
            f".equalTo({right}.col({java_str(columns['right'])})))"
            for columns in task.params.columns
        ]
        self.buffer.logic.append(
            f"Dataset<Row> {var('df', task.id)} = {left}."
            f"join({right}, {'.and'.join(columns_to_merge)}, "
            f"{java_str(task.params.join_type)});"
        )

        self.buffer.modules.append("import org.apache.spark.sql.Column;").append(
            "import org.apache.spark.sql.Row;"
        ).append("import org.apache.spark.sql.Dataset;").append(
            "import scala.collection.immutable.Set;"
        )

    @dispatch(DistinctTask)  # type: ignore[no-redef]
    def visit(self, task: DistinctTask):
        columns = task.params.columns or []
        self.buffer.logic.append(
            f"Dataset<Row> {var('df', task.id)} = {var('df', task.dependency[0])}"
            f".dropDuplicates({java_args(columns)});"
        )
        # subset={task.params.columns}
        self.buffer.modules.append("import org.apache.spark.sql.Row;").append(
            "import org.apache.spark.sql.Dataset;"
        )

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
        self.buffer.modules.append("import org.apache.spark.sql.Row;").append(
            "import org.apache.spark.sql.Dataset;"
        ).append("import org.apache.spark.sql.functions;")
        for module in modules:
            self.buffer.modules.append(module)

    @staticmethod
    def names(task):
        return var("df", task.dependency[0]), var("df", task.id)

    @staticmethod
    def col(name: str) -> str:
        return f"functions.col({java_str(name)})"

    @dispatch(SelectTask)  # type: ignore[no-redef]
    def visit(self, task: SelectTask):
        src, out = self.names(task)
        self.emit(
            f"Dataset<Row> {out} = {src}.select({java_args(task.params.columns)});"
        )

    @dispatch(UnionTask)  # type: ignore[no-redef]
    def visit(self, task: UnionTask):
        chain = var("df", task.dependency[0]) + "".join(
            f".unionByName({var('df', dep)})" for dep in task.dependency[1:]
        )
        distinct = ".distinct()" if task.params.distinct else ""
        self.emit(f"Dataset<Row> {var('df', task.id)} = {chain}{distinct};")

    @dispatch(LimitTask)  # type: ignore[no-redef]
    def visit(self, task: LimitTask):
        src, out = self.names(task)
        self.emit(f"Dataset<Row> {out} = {src}.limit({int(task.params.n)});")

    @dispatch(SampleTask)  # type: ignore[no-redef]
    def visit(self, task: SampleTask):
        src, out = self.names(task)
        seed = "" if task.params.seed is None else f", {int(task.params.seed)}L"
        self.emit(
            f"Dataset<Row> {out} = {src}.sample("
            f"{java_number(float(task.params.fraction))}{seed});"
        )

    @dispatch(ComputeTask)  # type: ignore[no-redef]
    def visit(self, task: ComputeTask):
        src, out = self.names(task)
        self.emit(
            f"Dataset<Row> {out} = {src}.withColumn({java_str(task.params.column)}, "
            f"{java_expression(task.params.expression)});"
        )

    @dispatch(CastTask)  # type: ignore[no-redef]
    def visit(self, task: CastTask):
        src, out = self.names(task)
        casts = "".join(
            f".withColumn({java_str(c.name)}, {self.col(c.name)}"
            f".cast({java_str(self.SPARK_TYPES[c.type.value])}))"
            for c in task.params.columns
        )
        self.emit(f"Dataset<Row> {out} = {src}{casts};")

    @dispatch(FillNullTask)  # type: ignore[no-redef]
    def visit(self, task: FillNullTask):
        # `Map<String, Object>` explicite : `na().fill(Map)` ne prend que ce type.
        src, out = self.names(task)
        entries = ", ".join(
            f"java.util.Map.entry({java_str(name)}, {java_literal(value)})"
            for name, value in task.params.values.items()
        )
        self.emit(
            f"Dataset<Row> {out} = {src}.na().fill("
            f"java.util.Map.<String, Object>ofEntries({entries}));"
        )

    @dispatch(DropNullTask)  # type: ignore[no-redef]
    def visit(self, task: DropNullTask):
        src, out = self.names(task)
        self.emit(
            f"Dataset<Row> {out} = {src}.na().drop({java_str(task.params.how.value)}, "
            f"new String[] {{{java_args(task.params.columns)}}});"
        )

    @dispatch(PivotTask)  # type: ignore[no-redef]
    def visit(self, task: PivotTask):
        src, out = self.names(task)
        params = task.params
        function = self.PIVOT_FUNCTIONS[params.aggregation.value]
        self.emit(
            f"Dataset<Row> {out} = {src}.groupBy({java_args(params.index)})"
            f".pivot({java_str(params.pivot_column)}, "
            f"java.util.Arrays.<Object>asList({java_args(params.pivot_values)}))"
            f".agg(functions.{function}({java_str(params.value_column)}));"
        )

    @dispatch(UnpivotTask)  # type: ignore[no-redef]
    def visit(self, task: UnpivotTask):
        # Une sélection par colonne dépivotée, réunies (Spark 3.3 n'a pas `unpivot`).
        src, out = self.names(task)
        params = task.params
        ids = [self.col(c) for c in params.id_columns]
        selects = [
            f"{src}.select("
            + ", ".join(
                ids
                + [
                    f"functions.lit({java_str(c)}).as({java_str(params.variable_column)})",
                    f"{self.col(c)}.as({java_str(params.value_column)})",
                ]
            )
            + ")"
            for c in params.value_columns
        ]
        chain = selects[0] + "".join(
            f".unionByName({select})" for select in selects[1:]
        )
        self.emit(f"Dataset<Row> {out} = {chain};")

    @dispatch(WindowTask)  # type: ignore[no-redef]
    def visit(self, task: WindowTask):
        src, out = self.names(task)
        params = task.params
        order = ", ".join(
            f"{self.col(column['name'])}.{column['direction']}()"
            for column in params.order_by
        )
        if params.partition_by:
            partition = ", ".join(self.col(c) for c in params.partition_by)
            spec = f"Window.partitionBy({partition}).orderBy({order})"
        else:
            spec = f"Window.orderBy({order})"
        if params.function == "cumulative_sum":
            # Cadre en LIGNES, comme le cumul Pandas (voir le visiteur PySpark).
            expression = (
                f"functions.sum({java_str(params.column)}).over({spec}"
                ".rowsBetween(Window.unboundedPreceding(), Window.currentRow()))"
            )
        elif params.function in ("lag", "lead"):
            expression = (
                f"functions.{params.function.value}({java_str(params.column)}, "
                f"{int(params.lag_offset)}).over({spec})"
            )
        elif params.function in ("rolling_sum", "rolling_mean"):
            aggregate = "sum" if params.function == "rolling_sum" else "avg"
            expression = (
                f"functions.{aggregate}({java_str(params.column)}).over({spec}"
                f".rowsBetween({-(int(params.size) - 1)}L, Window.currentRow()))"
            )
        else:
            expression = f"functions.{params.function.value}().over({spec})"
        self.emit(
            f"Dataset<Row> {out} = {src}.withColumn({java_str(params.output)}, {expression});",
            "import org.apache.spark.sql.expressions.Window;",
        )

    @dispatch(ExplodeTask)  # type: ignore[no-redef]
    def visit(self, task: ExplodeTask):
        src, out = self.names(task)
        name = task.params.column
        self.emit(
            f"Dataset<Row> {out} = {src}.withColumn({java_str(name)}, "
            f"functions.explode_outer(functions.split({self.col(name)}, "
            f"{java_str(literal_regex(task.params.separator))})));"
        )

    @dispatch(StringTask)  # type: ignore[no-redef]
    def visit(self, task: StringTask):
        src, out = self.names(task)
        function = self.STRING_FUNCTIONS[task.params.operation.value]
        self.emit(
            f"Dataset<Row> {out} = {src}.withColumn("
            f"{java_str(task.params.output or task.params.column)}, "
            f"functions.{function}({self.col(task.params.column)}));"
        )

    @dispatch(DatePartTask)  # type: ignore[no-redef]
    def visit(self, task: DatePartTask):
        src, out = self.names(task)
        function = self.DATE_FUNCTIONS[task.params.part.value]
        self.emit(
            f"Dataset<Row> {out} = {src}.withColumn({java_str(task.params.output)}, "
            f"functions.{function}(functions.to_date({self.col(task.params.column)})));"
        )

    # ── Lot « fonctions » (2026-10-27) ────────────────────────────────────────

    @dispatch(DeduplicateTask)  # type: ignore[no-redef]
    def visit(self, task: DeduplicateTask):
        src, out = self.names(task)
        params = task.params
        order = ", ".join(
            f"{self.col(c['name'])}.{c['direction']}_nulls_last()"
            for c in params.order_by
        )
        keys = ", ".join(self.col(c) for c in params.keys)
        self.emit(
            f'Dataset<Row> {out} = {src}.withColumn("__graal_rn", '
            f"functions.row_number().over(Window.partitionBy({keys}).orderBy({order})))"
            '.filter(functions.col("__graal_rn").equalTo(1)).drop("__graal_rn");',
            "import org.apache.spark.sql.expressions.Window;",
        )

    @dispatch(RegexTask)  # type: ignore[no-redef]
    def visit(self, task: RegexTask):
        src, out = self.names(task)
        params = task.params
        column = self.col(params.column)
        if params.operation.value == "extract":
            expression = (
                f"functions.when({column}.rlike({java_str(params.pattern)}), "
                f"functions.regexp_extract({column}, "
                f"{java_str(params.pattern)}, {int(params.group)}))"
            )
        else:
            expression = (
                f"functions.regexp_replace({column}, {java_str(params.pattern)}, "
                f"{java_str(params.replacement)})"
            )
        self.emit(
            f"Dataset<Row> {out} = {src}.withColumn("
            f"{java_str(params.output or params.column)}, {expression});"
        )

    @dispatch(DateParseTask)  # type: ignore[no-redef]
    def visit(self, task: DateParseTask):
        src, out = self.names(task)
        params = task.params
        spec = date_spec(params.format)
        column = self.col(params.column)
        # Voir PySpark : une date impossible lèverait sous la politique EXCEPTION.
        self.buffer.logic.append(
            'spark.conf().set("spark.sql.legacy.timeParserPolicy", "CORRECTED");'
        )
        self.emit(
            f"Dataset<Row> {out} = {src}.withColumn("
            f"{java_str(params.output or params.column)}, functions.when("
            f"{column}.rlike({java_str('^' + spec.shape + '$')}), "
            f"functions.date_format(functions.to_timestamp({column}, "
            f"{java_str(spec.java)}), {java_str(spec.output_java)})));"
        )

    @dispatch(BinTask)  # type: ignore[no-redef]
    def visit(self, task: BinTask):
        src, out = self.names(task)
        column = self.col(task.params.column)
        chain = "functions"
        for low, high, label in task.params.intervals():
            chain += (
                f".when({column}.geq(functions.lit({java_number(low)}))"
                f".and({column}.lt(functions.lit({java_number(high)}))), "
                f"functions.lit({java_str(label)}))"
            )
        self.emit(
            f"Dataset<Row> {out} = {src}.withColumn("
            f"{java_str(task.params.output)}, {chain});"
        )
