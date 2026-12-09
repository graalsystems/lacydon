# SPDX-License-Identifier: Apache-2.0
import logging

from multipledispatch import dispatch  # type: ignore[import]

from etl.dag.codegen import (
    java_literal,
    java_number,
    java_str,
    sql_number,
    sql_quote,
    sql_str,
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
from etl.dag.visitors.enums import Separator
from etl.dag.visitors.expressions import flink_expression
from etl.dag.visitors.languages.flink.aggregation_visitor import AGGVisitor
from etl.dag.visitors.languages.flink.buffer import Buffer
from etl.dag.visitors.languages.flink.connector_visitor import ConnectorVisitor
from etl.dag.visitors.languages.flink.filter_visitor import FilterVisitor
from etl.dag.visitors.languages.flink.io_visitor import IOVisitor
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
    def visit(self, task):
        self.visit_io(task=task)
        self.visit_connector(task=task)

    @dispatch(WriteTask)  # type: ignore[no-redef]
    def visit(self, task):
        self.visit_io(task=task)
        self.visit_connector(task=task)

    @dispatch(PrintTask)  # type: ignore[no-redef]
    def visit(self, task: PrintTask):
        # L'ancien code émettait du Python dans le Java (`pd.set_option(...)`,
        # `print(df_x.execute().print(n)` sans parenthèse fermante).
        lines = task.params.number_of_lines if task.params else None
        limit = "" if lines is None else f".limit({int(lines)})"
        self.buffer.logic.append(
            f"{var('table', task.dependency[0])}{limit}.execute().print();"
        )

    @dispatch(FilterTask)  # type: ignore[no-redef]
    def visit(self, task: FilterTask):
        visitor = FilterVisitor()

        self.buffer.logic.append(
            f"Table {var('table', task.id)} = {var('table', task.dependency[0])}"
            f".filter({visitor.visit(task.params)});"
        )

    @dispatch(OrderTask)  # type: ignore[no-redef]
    def visit(self, task: OrderTask):
        # `direction` est validée (asc ou desc) par OrderParams.
        columns = [
            f"$({java_str(columns['name'])}).{columns['direction']}()"
            for columns in task.params.columns
        ]
        self.buffer.logic.append(
            f"Table {var('table', task.id)} = {var('table', task.dependency[0])}"
            f".orderBy({', '.join(columns)});"
        )

    @dispatch(RenameTask)  # type: ignore[no-redef]
    def visit(self, task: RenameTask):
        self.buffer.logic.append(
            f"Table {var('table', task.id)} = {var('table', task.dependency[0])}"
            f".renameColumns($({java_str(task.params.old_name)})"
            f".as({java_str(task.params.new_name)}));"
        )

    @dispatch(DropTask)  # type: ignore[no-redef]
    def visit(self, task: DropTask):
        self.buffer.logic.append(
            f"Table {var('table', task.id)} = {var('table', task.dependency[0])}"
            f".dropColumns("
            f"{', '.join(f'$({java_str(column)})' for column in task.params.columns)});"
        )

    @dispatch(AggTask)
    def visit(self, task: AggTask):
        buffer = StringBuffer()

        group_columns = [f"$({java_str(col)})" for col in task.params.group_columns]

        buffer.append(
            f"Table {var('table', task.id)} = {var('table', task.dependency[0])}"
            f".groupBy({', '.join(group_columns)})"
            f".select({', '.join(group_columns)}, "
        )

        visitor = AGGVisitor(task=task, buffer=buffer)
        for agg in task.params.aggregations:
            visitor.visit(agg)

            if agg != task.params.aggregations[-1]:
                buffer.append(", ")

        buffer.append(");")

        self.buffer.logic.append(buffer.get())

    @dispatch(JoinTask)  # type: ignore[no-redef]
    def visit(self, task: JoinTask):
        """Generate Flink code given the parameters of the join task.

        Parameters
        ----------
        task : JoinTask
            Task that contains all the information for a join operation.

        Returns
        -------
        str
            Flink code for a join task.
        """
        columns_to_merge = [
            f".where($({java_str(columns['right'])})"
            f".isEqual($({java_str(columns['left'])})))"
            for columns in task.params.columns
        ]
        columns_to_merge[-1] += ";"

        buffer = StringBuffer(separator=Separator.CARRIAGE_DOUBLE_TAB)

        buffer.append(
            f"Table {var('table', task.id)} = {var('table', task.dependency[0])}"
            f".join({var('table', task.dependency[1])})"
        )
        for condition in columns_to_merge:
            buffer.append(condition)

        self.buffer.logic.append(buffer.get())

    @dispatch(DistinctTask)  # type: ignore[no-redef]
    def visit(self, task: DistinctTask):
        # Requête SQL Flink : colonnes quotées par backticks (`sql_quote`), nom de
        # table issu d'un id validé, puis la requête entière en littéral Java.
        if not task.params.columns:
            # Sans colonnes : toutes. L'ancienne requête rendait `PARTITION BY ` vide
            # (SQL invalide) ; la Table API a `distinct()`.
            self.buffer.logic.append(
                f"Table {var('table', task.id)} = "
                f"{var('table', task.dependency[0])}.distinct();"
            )
            return
        columns = ", ".join(sql_quote(column) for column in task.params.columns or [])
        query = (
            f"SELECT * FROM (SELECT *, ROW_NUMBER() OVER (PARTITION BY {columns} "
            f"ORDER BY {columns}) AS rn FROM {var('table', task.dependency[0])}) "
            f"as a WHERE a.rn = 1;"
        )
        self.buffer.logic.append(
            f"Table table_temp = tEnv.sqlQuery({java_str(query)});"
            f'\nTable {var("table", task.id)} = table_temp.dropColumns($("rn"));'
        )

    # ── Préparation de données (2026-09-28) ───────────────────────────────────
    # Table API en mode batch. Ce que la Table API n'exprime pas (pivot, fenêtre) passe
    # par une requête SQL sur une vue temporaire : colonnes quotées (`sql_quote`),
    # valeurs en littéraux SQL (`sql_str`), puis la requête entière en `java_str`.

    FLINK_TYPES = {
        "int32": "INT",
        "int64": "BIGINT",
        "str": "STRING",
        "bool": "BOOLEAN",
        "double": "DOUBLE",
    }
    STRING_METHODS = {"upper": "upperCase", "lower": "lowerCase", "trim": "trim"}
    DATE_UNITS = {"year": "YEAR", "quarter": "QUARTER", "month": "MONTH", "day": "DAY"}
    SQL_WINDOW = {
        "row_number": "ROW_NUMBER",
        "rank": "RANK",
        "dense_rank": "DENSE_RANK",
    }
    ALIGN = (
        "static Table alignColumns(Table table, Table reference) {"
        "\n\t\treturn table.select(reference.getResolvedSchema().getColumnNames().stream()"
        ".map(Expressions::$).toArray(Expression[]::new));\n\t}"
    )

    @staticmethod
    def names(task):
        return var("table", task.dependency[0]), var("table", task.id)

    @staticmethod
    def col(name: str) -> str:
        return f"$({java_str(name)})"

    def view(self, task) -> str:
        """Enregistre l'entrée comme vue temporaire et rend son nom, quoté pour le SQL."""
        name = var("view", task.id)
        self.buffer.logic.append(
            f"tEnv.createTemporaryView({java_str(name)}, {var('table', task.dependency[0])});"
        )
        return sql_quote(name)

    def emit(self, statement: str):
        self.buffer.logic.append(statement)

    @dispatch(SelectTask)  # type: ignore[no-redef]
    def visit(self, task: SelectTask):
        src, out = self.names(task)
        columns = ", ".join(self.col(c) for c in task.params.columns)
        self.emit(f"Table {out} = {src}.select({columns});")

    @dispatch(UnionTask)  # type: ignore[no-redef]
    def visit(self, task: UnionTask):
        # Flink réunit par POSITION : chaque table est réordonnée comme la première.
        # `union` retire les doublons, `unionAll` les garde.
        first = var("table", task.dependency[0])
        method = "union" if task.params.distinct else "unionAll"
        chain = first + "".join(
            f".{method}(alignColumns({var('table', dep)}, {first}))"
            for dep in task.dependency[1:]
        )
        self.buffer.main_class.append(self.ALIGN)
        self.buffer.modules.append(
            "import org.apache.flink.table.expressions.Expression;"
        )
        self.emit(f"Table {var('table', task.id)} = {chain};")

    @dispatch(LimitTask)  # type: ignore[no-redef]
    def visit(self, task: LimitTask):
        src, out = self.names(task)
        self.emit(f"Table {out} = {src}.limit({int(task.params.n)});")

    @dispatch(SampleTask)  # type: ignore[no-redef]
    def visit(self, task: SampleTask):
        # Tirage de Bernoulli, comme `sample` de Spark : `rand() < fraction`.
        src, out = self.names(task)
        seed = "" if task.params.seed is None else str(int(task.params.seed))
        self.emit(
            f"Table {out} = {src}.filter(rand({seed})"
            f".isLess(lit({java_number(float(task.params.fraction))})));"
        )

    @dispatch(ComputeTask)  # type: ignore[no-redef]
    def visit(self, task: ComputeTask):
        src, out = self.names(task)
        self.emit(
            f"Table {out} = {src}.addOrReplaceColumns("
            f"{flink_expression(task.params.expression)}.as({java_str(task.params.column)}));"
        )

    @dispatch(CastTask)  # type: ignore[no-redef]
    def visit(self, task: CastTask):
        # `tryCast` : une valeur illisible devient nulle (comme Spark non ANSI), là où
        # `cast` ferait échouer le job.
        src, out = self.names(task)
        columns = ", ".join(
            f"{self.col(c.name)}.tryCast(DataTypes.{self.FLINK_TYPES[c.type.value]}())"
            f".as({java_str(c.name)})"
            for c in task.params.columns
        )
        self.emit(f"Table {out} = {src}.addOrReplaceColumns({columns});")

    @dispatch(FillNullTask)  # type: ignore[no-redef]
    def visit(self, task: FillNullTask):
        src, out = self.names(task)
        columns = ", ".join(
            f"ifThenElse({self.col(name)}.isNull(), lit({java_literal(value)}), "
            f"{self.col(name)}).as({java_str(name)})"
            for name, value in task.params.values.items()
        )
        self.emit(f"Table {out} = {src}.addOrReplaceColumns({columns});")

    @dispatch(DropNullTask)  # type: ignore[no-redef]
    def visit(self, task: DropNullTask):
        src, out = self.names(task)
        conditions = [f"{self.col(c)}.isNotNull()" for c in task.params.columns]
        if len(conditions) == 1:
            predicate = conditions[0]
        else:
            # `any` : la ligne part si UNE colonne est nulle, donc toutes non nulles.
            combine = "and" if task.params.how == "any" else "or"
            predicate = f"{combine}({', '.join(conditions)})"
        self.emit(f"Table {out} = {src}.filter({predicate});")

    @dispatch(PivotTask)  # type: ignore[no-redef]
    def visit(self, task: PivotTask):
        # Agrégation conditionnelle en SQL : `CASE WHEN pivot = 'p' THEN valeur END`,
        # nul hors de `p`. `NULLIF(COUNT(…), 0)` et la moyenne en DOUBLE donnent le même
        # résultat que Spark (null pour une combinaison absente, moyenne décimale).
        params = task.params
        view = self.view(task)
        index = ", ".join(sql_quote(c) for c in params.index)
        cells = []
        for value in params.pivot_values:
            case = (
                f"CASE WHEN {sql_quote(params.pivot_column)} = {sql_str(value)} "
                f"THEN {sql_quote(params.value_column)} END"
            )
            aggregation = params.aggregation.value
            if aggregation == "count":
                cell = f"NULLIF(COUNT({case}), 0)"
            elif aggregation == "mean":
                cell = f"AVG(CAST({case} AS DOUBLE))"
            else:
                cell = f"{aggregation.upper()}({case})"
            cells.append(f"{cell} AS {sql_quote(value)}")
        query = f"SELECT {index}, {', '.join(cells)} FROM {view} GROUP BY {index}"
        self.emit(f"Table {var('table', task.id)} = tEnv.sqlQuery({java_str(query)});")

    @dispatch(UnpivotTask)  # type: ignore[no-redef]
    def visit(self, task: UnpivotTask):
        src, out = self.names(task)
        params = task.params
        ids = [self.col(c) for c in params.id_columns]
        selects = [
            f"{src}.select("
            + ", ".join(
                ids
                + [
                    f"lit({java_str(c)}).as({java_str(params.variable_column)})",
                    f"{self.col(c)}.as({java_str(params.value_column)})",
                ]
            )
            + ")"
            for c in params.value_columns
        ]
        chain = selects[0] + "".join(f".unionAll({select})" for select in selects[1:])
        self.emit(f"Table {out} = {chain};")

    @dispatch(WindowTask)  # type: ignore[no-redef]
    def visit(self, task: WindowTask):
        params = task.params
        view = self.view(task)
        clauses = []
        if params.partition_by:
            clauses.append(
                "PARTITION BY " + ", ".join(sql_quote(c) for c in params.partition_by)
            )
        clauses.append(
            "ORDER BY "
            + ", ".join(
                f"{sql_quote(c['name'])} {c['direction'].upper()}"
                for c in params.order_by
            )
        )
        over = " ".join(clauses)
        if params.function == "cumulative_sum":
            expression = (
                f"SUM({sql_quote(params.column)}) OVER ({over} "
                "ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW)"
            )
        elif params.function in ("lag", "lead"):
            expression = (
                f"{params.function.value.upper()}({sql_quote(params.column)}, "
                f"{int(params.lag_offset)}) OVER ({over})"
            )
        elif params.function in ("rolling_sum", "rolling_mean"):
            column = sql_quote(params.column)
            aggregate = (
                f"SUM({column})"
                if params.function == "rolling_sum"
                else f"AVG(CAST({column} AS DOUBLE))"
            )
            expression = (
                f"{aggregate} OVER ({over} ROWS BETWEEN {int(params.size) - 1} "
                "PRECEDING AND CURRENT ROW)"
            )
        else:
            expression = (
                f"CAST({self.SQL_WINDOW[params.function.value]}() OVER ({over}) AS INT)"
            )
        # Colonne temporaire puis `addOrReplaceColumns` : la colonne produite remplace
        # une colonne existante à sa place, comme dans les autres langages.
        query = f"SELECT *, {expression} AS `__graal_window` FROM {view}"
        self.emit(
            f"Table {var('table', task.id)} = tEnv.sqlQuery({java_str(query)})"
            f'.addOrReplaceColumns($("__graal_window").as({java_str(params.output)}))'
            f'.dropColumns($("__graal_window"));'
        )

    @dispatch(ExplodeTask)  # type: ignore[no-redef]
    def visit(self, task: ExplodeTask):
        raise NotImplementedError("explode : refusé pour Flink par FrameworkVisitor")

    @dispatch(StringTask)  # type: ignore[no-redef]
    def visit(self, task: StringTask):
        src, out = self.names(task)
        method = self.STRING_METHODS[task.params.operation.value]
        self.emit(
            f"Table {out} = {src}.addOrReplaceColumns({self.col(task.params.column)}"
            f".{method}().as({java_str(task.params.output or task.params.column)}));"
        )

    @dispatch(DatePartTask)  # type: ignore[no-redef]
    def visit(self, task: DatePartTask):
        # `tryCast` vers TIMESTAMP : lit `AAAA-MM-JJ` comme `AAAA-MM-JJ HH:MM:SS`, et
        # rend null pour une date illisible.
        src, out = self.names(task)
        unit = self.DATE_UNITS[task.params.part.value]
        self.emit(
            f"Table {out} = {src}.addOrReplaceColumns({self.col(task.params.column)}"
            f".tryCast(DataTypes.TIMESTAMP(3)).extract(TimeIntervalUnit.{unit})"
            f".cast(DataTypes.INT()).as({java_str(task.params.output)}));"
        )
        self.buffer.modules.append(
            "import org.apache.flink.table.expressions.TimeIntervalUnit;"
        )

    # ── Lot « fonctions » (2026-10-27) ────────────────────────────────────────
    # Requêtes SQL sur une vue temporaire, comme la fenêtre : colonnes quotées
    # (`sql_quote`), valeurs en littéraux SQL (`sql_str`), requête en `java_str`.

    def column_query(self, task, expression: str, output: str):
        query = f"SELECT *, {expression} AS `__graal_col` FROM {self.view(task)}"
        self.emit(
            f"Table {var('table', task.id)} = tEnv.sqlQuery({java_str(query)})"
            f'.addOrReplaceColumns($("__graal_col").as({java_str(output)}))'
            f'.dropColumns($("__graal_col"));'
        )

    @dispatch(DeduplicateTask)  # type: ignore[no-redef]
    def visit(self, task: DeduplicateTask):
        params = task.params
        view = self.view(task)
        keys = ", ".join(sql_quote(c) for c in params.keys)
        order = ", ".join(
            f"{sql_quote(c['name'])} {c['direction'].upper()} NULLS LAST"
            for c in params.order_by
        )
        query = (
            f"SELECT * FROM (SELECT *, ROW_NUMBER() OVER (PARTITION BY {keys} "
            f"ORDER BY {order}) AS `__graal_rn` FROM {view}) WHERE `__graal_rn` = 1"
        )
        self.emit(
            f"Table {var('table', task.id)} = tEnv.sqlQuery({java_str(query)})"
            '.dropColumns($("__graal_rn"));'
        )

    @dispatch(RegexTask)  # type: ignore[no-redef]
    def visit(self, task: RegexTask):
        params = task.params
        column = sql_quote(params.column)
        if params.operation.value == "extract":
            expression = (
                f"CASE WHEN REGEXP({column}, {sql_str(params.pattern)}) THEN "
                f"REGEXP_EXTRACT({column}, {sql_str(params.pattern)}, "
                f"{int(params.group)}) END"
            )
        else:
            expression = (
                f"REGEXP_REPLACE({column}, {sql_str(params.pattern)}, "
                f"{sql_str(params.replacement)})"
            )
        self.column_query(task, expression, params.output or params.column)

    @dispatch(DateParseTask)  # type: ignore[no-redef]
    def visit(self, task: DateParseTask):
        params = task.params
        spec = date_spec(params.format)
        column = sql_quote(params.column)
        parsed = f"TO_TIMESTAMP({column}, {sql_str(spec.java)})"
        # `TO_TIMESTAMP` de Flink est TOLÉRANT (31/02 devient 29/02, mesuré le 2026-10-27) :
        # la date relue doit se réécrire à l'identique, sinon elle n'existe pas → null.
        expression = (
            f"CASE WHEN REGEXP({column}, {sql_str('^' + spec.shape + '$')}) "
            f"AND DATE_FORMAT({parsed}, {sql_str(spec.java)}) = {column} THEN "
            f"DATE_FORMAT({parsed}, {sql_str(spec.output_java)}) END"
        )
        self.column_query(task, expression, params.output or params.column)

    @dispatch(BinTask)  # type: ignore[no-redef]
    def visit(self, task: BinTask):
        column = sql_quote(task.params.column)
        cases = " ".join(
            f"WHEN {column} >= {sql_number(low)} AND {column} < {sql_number(high)} "
            f"THEN {sql_str(label)}"
            for low, high, label in task.params.intervals()
        )
        self.column_query(task, f"CASE {cases} END", task.params.output)
