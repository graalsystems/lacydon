# SPDX-License-Identifier: Apache-2.0
"""Export Polars (2026-10-27) : le DAG en un script Polars (API « eager », un processus).

Polars est le DataFrame mono-nœud le plus rapide de l'écosystème Python (moteur Rust,
colonnes Arrow) : c'est l'export qui fait tourner sur un poste ou un petit pod ce que
Pandas ferait plus lentement, sans grappe. La référence de sens reste Pandas : chaque
tâche est traduite pour rendre les MÊMES lignes (`tests/unit/dag/test_export_languages.py`
exécute les deux et compare). Les écarts assumés sont écrits dans `lowcode/README.md`.

Sources et destinations : fichiers CSV et Parquet, en local ou sur S3 (identifiants lus
dans l'environnement, comme les autres langages). Le reste est refusé, en le nommant,
par `FrameworkVisitor`. Toute valeur du DAG passe par `codegen.py` (règle 9).
"""

from dataclasses import dataclass, field

from multipledispatch import dispatch  # type: ignore[import]

from etl.dag.codegen import (
    S3_ACCESS_KEY_ENV,
    S3_ENDPOINT_ENV,
    S3_SECRET_KEY_ENV,
    S3_SESSION_TOKEN_ENV,
    UnsafeValueError,
    py_env,
    py_list,
    py_literal,
    py_str,
    py_value,
    var,
)
from etl.dag.portable import date_spec
from etl.dag.schemas import column_types
from etl.dag.schemas.enums import ConnectorType
from etl.dag.schemas.operators import (
    AndFilter,
    BetweenFilter,
    EqualFilter,
    GreaterOrEqualThanFilter,
    GreaterThanFilter,
    InFilter,
    LessOrEqualThanFilter,
    LessThanFilter,
    LikeFilter,
    NotEqualFilter,
    NotFilter,
    NotNullFilter,
    OrFilter,
)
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
from etl.dag.visitors import schema_hints
from etl.dag.visitors.abstract_visitor import AbstractVisitor
from etl.dag.visitors.enums import Separator
from etl.dag.visitors.expressions import polars_expression
from etl.dag.visitors.interfaces import IntVisitor
from etl.dag.visitors.languages.dask.buffer import get_python_configuration
from etl.dag.visitors.languages.exports_io import column_type, require_files
from etl.dag.visitors.utils import StringBuffer, VisitorBuffer

POLARS_REQUIREMENT = "polars>=1.30,<2"
POLARS_TYPES = {
    "int32": "pl.Int32",
    "int64": "pl.Int64",
    "str": "pl.String",
    "bool": "pl.Boolean",
    "double": "pl.Float64",
}
JOIN_TYPES = {
    "inner": "inner",
    "left": "left",
    "right": "right",
    "outer": "full",
    "full": "full",
}


@dataclass
class Buffer(VisitorBuffer):
    requirements: StringBuffer = field(
        default_factory=lambda: StringBuffer(
            prefix=POLARS_REQUIREMENT,
            separator=Separator.SIMPLE_CARRIAGE,
            unique=True,
        ),
        metadata={"filename": "requirements.txt"},
    )
    modules: StringBuffer = field(
        default_factory=lambda: StringBuffer(
            prefix="import polars as pl",
            separator=Separator.SIMPLE_CARRIAGE,
            unique=True,
        ),
        metadata={"filename": "src/code.py"},
    )
    logic: StringBuffer = field(
        default_factory=lambda: StringBuffer(separator=Separator.SIMPLE_CARRIAGE),
        metadata={"filename": "src/code.py"},
    )
    pyproject: StringBuffer = field(
        default_factory=lambda: StringBuffer(
            dedent=True,
            prefix=get_python_configuration(
                package="src",
                description="Run a pipeline in Polars",
                dependencies=['python = "^3.10"', 'polars = ">=1.30,<2"'],
            ),
            unique=True,
        ),
        metadata={"filename": "pyproject.toml"},
    )


def col(name: str) -> str:
    return f"pl.col({py_str(name)})"


def typed_value(value: str, kind) -> str:
    """Littéral d'un filtre selon le type CONNU de la colonne : Polars refuse de comparer
    un texte à un nombre (Pandas rendrait faux). Type inconnu : règle de `py_value`."""
    if kind == column_types.STR:
        return py_str(value)
    if kind in (column_types.INT, column_types.FLOAT):
        try:
            number = float(value)
        except ValueError:
            return py_str(value)
        if number.is_integer() and value.strip().lstrip("-").isdigit():
            return py_literal(int(value))
        return py_literal(number)
    return py_value(value)


class FilterVisitor(IntVisitor):
    """Filtre Polars : une expression `pl.col("x") <op> <littéral>`."""

    def __init__(self, schema):
        self.schema = schema

    def value(self, node, raw) -> str:
        return typed_value(raw, schema_hints.family(self.schema, node.left))

    def compare(self, node, op: str) -> str:
        return f"({col(node.left)} {op} {self.value(node, node.right)})"

    @dispatch(AndFilter)
    def visit(self, node):
        return "(" + " & ".join(n.accept(self) for n in node.conditions) + ")"

    @dispatch(OrFilter)
    def visit(self, node):
        return "(" + " | ".join(n.accept(self) for n in node.conditions) + ")"

    @dispatch(NotFilter)
    def visit(self, node):
        return f"~({node.condition.accept(self)})"

    @dispatch(GreaterThanFilter)
    def visit(self, node):
        return self.compare(node, ">")

    @dispatch(GreaterOrEqualThanFilter)
    def visit(self, node):
        return self.compare(node, ">=")

    @dispatch(LessThanFilter)
    def visit(self, node):
        return self.compare(node, "<")

    @dispatch(LessOrEqualThanFilter)
    def visit(self, node):
        return self.compare(node, "<=")

    @dispatch(EqualFilter)
    def visit(self, node):
        return self.compare(node, "==")

    @dispatch(NotEqualFilter)
    def visit(self, node):
        return self.compare(node, "!=")

    @dispatch(NotNullFilter)
    def visit(self, node):
        return f"{col(node.left)}.is_not_null()"

    @dispatch(LikeFilter)
    def visit(self, node):
        # Même sens que Pandas (`str.contains`) : recherche d'une expression régulière.
        return f"{col(node.left)}.str.contains({py_str(node.right)})"

    @dispatch(InFilter)
    def visit(self, node):
        values = ", ".join(self.value(node, v) for v in node.values())
        return f"{col(node.left)}.is_in([{values}])"

    @dispatch(BetweenFilter)
    def visit(self, node):
        low, high = (self.value(node, v) for v in node.values())
        return f"{col(node.left)}.is_between({low}, {high})"


class Visitor(AbstractVisitor):
    def __init__(self):
        self.buffer = Buffer()
        self.schemas = {}

    def before_tasks(self, dag):
        self.schemas = schema_hints.known_schemas(dag)

    # ── Outils ────────────────────────────────────────────────────────────────

    def emit(self, statement: str, *modules):
        self.buffer.logic.append(statement)
        for module in modules:
            self.buffer.modules.append(module)

    @staticmethod
    def names(task):
        return var("df", task.dependency[0]), var("df", task.id)

    def schema(self, task_id):
        return self.schemas.get(task_id)

    def path(self, params) -> str:
        """Chemin du fichier : `s3a://` (Hadoop) devient `s3://` (object_store)."""
        path = params.get_file_path(protocol="abfs")
        if path.startswith("s3a://"):
            path = "s3://" + path[len("s3a://") :]
        return py_str(path)

    def storage_options(self, params) -> str:
        """Identifiants S3 lus dans l'environnement (règle 10), jamais un littéral."""
        connector = params.connector
        if connector.type != ConnectorType.S3:
            return ""
        options = connector.options
        entries = [
            f"'aws_access_key_id': {py_env(S3_ACCESS_KEY_ENV)}",
            f"'aws_secret_access_key': {py_env(S3_SECRET_KEY_ENV)}",
        ]
        if options.session_token:
            entries.append(f"'aws_session_token': {py_env(S3_SESSION_TOKEN_ENV)}")
        if options.endpoint:
            # L'endpoint vient du bucket (MinIO, Ceph RGW) : adressage par chemin.
            entries.append(f"'aws_endpoint_url': {py_env(S3_ENDPOINT_ENV)}")
            entries.append("'aws_virtual_hosted_style_request': 'false'")
            entries.append("'aws_allow_http': 'true'")
        if options.region_name:
            entries.append(f"'aws_region': {py_str(options.region_name)}")
        self.buffer.modules.append("import os")
        return ", storage_options={" + ", ".join(entries) + "}"

    @staticmethod
    def separator(csv) -> str:
        value = csv.separator or csv.delimiter
        if value is None:
            return ""
        if len(value) != 1:
            raise UnsafeValueError(
                "export Polars : séparateur CSV refusé, un seul caractère attendu"
            )
        return f", separator={py_str(value)}"

    # ── Lecture, écriture, affichage ──────────────────────────────────────────

    def visit_read(self, task: ReadTask):
        # `scan_*().collect()` et non `read_*` : le `read_csv` « eager » de Polars ne lit S3 que par
        # fsspec (« fsspec is required for storage_options », mesuré le 2026-10-27 sur MinIO avec
        # l'image polars-duckdb), le `scan_*` par son client natif (object_store).
        params = task.params
        out = var("df", task.id)
        kind = params.object.type.value
        if kind == "parquet":
            self.emit(
                f"{out} = pl.scan_parquet({self.path(params)}"
                f"{self.storage_options(params)}).collect()"
            )
            return
        csv = params.object
        arguments = f", has_header={py_literal(bool(csv.header))}"
        arguments += self.separator(csv)
        if params.structure:
            types = ", ".join(
                f"{py_str(c['name'])}: {POLARS_TYPES[column_type(c['type'])]}"
                for c in params.structure
            )
            arguments += f", schema=pl.Schema({{{types}}})"
        else:
            arguments += ", infer_schema_length=10000"
        self.emit(
            f"{out} = pl.scan_csv({self.path(params)}{arguments}"
            f"{self.storage_options(params)}).collect()"
        )

    def visit_write(self, task: WriteTask):
        params = task.params
        src = var("df", task.dependency[0])
        if params.object.type.value == "parquet":
            self.emit(
                f"{src}.write_parquet({self.path(params)}{self.storage_options(params)})"
            )
            return
        csv = params.object
        self.emit(
            f"{src}.write_csv({self.path(params)}, "
            f"include_header={py_literal(bool(csv.header))}{self.separator(csv)}"
            f"{self.storage_options(params)})"
        )

    @dispatch(ReadTask)  # type: ignore[no-redef]
    def visit(self, task: ReadTask):
        require_files(task.params, "polars")
        self.visit_read(task)

    @dispatch(WriteTask)  # type: ignore[no-redef]
    def visit(self, task: WriteTask):
        require_files(task.params, "polars")
        self.visit_write(task)

    @dispatch(PrintTask)  # type: ignore[no-redef]
    def visit(self, task: PrintTask):
        lines = task.params.number_of_lines if task.params else None
        head = "" if lines is None else f".head({int(lines)})"
        self.emit(f"print({var('df', task.dependency[0])}{head})")

    # ── Tâches historiques ────────────────────────────────────────────────────

    @dispatch(FilterTask)  # type: ignore[no-redef]
    def visit(self, task: FilterTask):
        src, out = self.names(task)
        predicate = FilterVisitor(self.schema(task.dependency[0])).visit(task.params)
        self.emit(f"{out} = {src}.filter({predicate})")

    @staticmethod
    def sort(columns, prefix=()) -> str:
        names = list(prefix) + [c["name"] for c in columns]
        descending = [False] * len(prefix) + [c["direction"] == "desc" for c in columns]
        return (
            f".sort(by={py_list(names)}, descending={py_literal(descending)}, "
            "nulls_last=True, maintain_order=True)"
        )

    @dispatch(OrderTask)  # type: ignore[no-redef]
    def visit(self, task: OrderTask):
        src, out = self.names(task)
        self.emit(f"{out} = {src}{self.sort(task.params.columns)}")

    @dispatch(RenameTask)  # type: ignore[no-redef]
    def visit(self, task: RenameTask):
        src, out = self.names(task)
        mapping = py_literal({task.params.old_name: task.params.new_name})
        self.emit(f"{out} = {src}.rename({mapping})")

    @dispatch(DropTask)  # type: ignore[no-redef]
    def visit(self, task: DropTask):
        src, out = self.names(task)
        self.emit(f"{out} = {src}.drop({py_list(task.params.columns)})")

    @dispatch(DistinctTask)  # type: ignore[no-redef]
    def visit(self, task: DistinctTask):
        src, out = self.names(task)
        subset = py_literal(task.params.columns or None)
        self.emit(
            f"{out} = {src}.unique(subset={subset}, keep='first', maintain_order=True)"
        )

    @dispatch(JoinTask)  # type: ignore[no-redef]
    def visit(self, task: JoinTask):
        """Comme `DataFrame.merge` de Pandas : une clé de même nom n'apparaît qu'une fois
        (valeur de droite à défaut de gauche), deux clés de noms différents restent
        toutes deux ; une autre colonne présente des deux côtés devient `_x`/`_y`."""
        params = task.params
        how = JOIN_TYPES.get(params.join_type)
        if how is None:
            raise UnsafeValueError(
                f"jointure : type {params.join_type!r} refusé, attendu "
                f"{', '.join(sorted(JOIN_TYPES))}"
            )
        left, right = (var("df", dep) for dep in task.dependency)
        out = var("df", task.id)
        keys = [
            (c["left"], c["right"], f"__graal_key_{i}")
            for i, c in enumerate(params.columns)
        ]
        overlap = schema_hints.join_overlap(
            self.schema(task.dependency[0]), self.schema(task.dependency[1]), params
        )
        aliases = ", ".join(f"{col(r)}.alias({py_str(a)})" for _, r, a in keys)
        right_frame = f"{right}.with_columns({aliases})"
        same = [r for lk, r, _ in keys if lk == r]
        if same:
            right_frame += f".drop({py_list(same)})"
        left_frame = left
        if overlap:
            left_frame += f".rename({py_literal({c: c + '_x' for c in overlap})})"
            right_frame += f".rename({py_literal({c: c + '_y' for c in overlap})})"
        self.emit(
            f"{out} = {left_frame}.join({right_frame}, "
            f"left_on={py_list(lk for lk, _, _ in keys)}, "
            f"right_on={py_list(a for _, _, a in keys)}, how={py_str(how)}, "
            "coalesce=False, suffix='_y')"
        )
        coalesced = ", ".join(
            f"pl.coalesce({col(lk)}, {col(a)}).alias({py_str(lk)})"
            for lk, r, a in keys
            if lk == r
        )
        if coalesced:
            self.emit(f"{out} = {out}.with_columns({coalesced})")
        self.emit(f"{out} = {out}.drop({py_list(a for _, _, a in keys)})")

    AGGREGATIONS = {"sum": "sum", "min": "min", "max": "max", "mean": "mean"}

    @dispatch(AggTask)  # type: ignore[no-redef]
    def visit(self, task: AggTask):
        # Pandas (`groupby`) écarte les groupes de clé nulle : même chose ici.
        src, out = self.names(task)
        groups = task.params.group_columns
        expressions = []
        for aggregation in task.params.aggregations:
            kind = aggregation.type.value
            for column in aggregation.columns:
                if kind == "count":
                    expressions.append(f"{col(column)}.count().alias('count')")
                else:
                    expressions.append(
                        f"{col(column)}.{self.AGGREGATIONS[kind]}()"
                        f".alias({py_str(kind + '_' + column)})"
                    )
        self.emit(
            f"{out} = {src}.drop_nulls(subset={py_list(groups)})"
            f".group_by({py_list(groups)}, maintain_order=True)"
            f".agg({', '.join(expressions)})"
        )

    # ── Préparation de données ────────────────────────────────────────────────

    @dispatch(SelectTask)  # type: ignore[no-redef]
    def visit(self, task: SelectTask):
        src, out = self.names(task)
        self.emit(f"{out} = {src}.select({py_list(task.params.columns)})")

    @dispatch(UnionTask)  # type: ignore[no-redef]
    def visit(self, task: UnionTask):
        # Union PAR NOM : chaque table est réordonnée comme la première.
        first = var("df", task.dependency[0])
        others = [
            f"{var('df', dep)}.select({first}.columns)" for dep in task.dependency[1:]
        ]
        distinct = ".unique(maintain_order=True)" if task.params.distinct else ""
        self.emit(
            f"{var('df', task.id)} = pl.concat([{', '.join([first, *others])}], "
            f"how='vertical_relaxed'){distinct}"
        )

    @dispatch(LimitTask)  # type: ignore[no-redef]
    def visit(self, task: LimitTask):
        src, out = self.names(task)
        self.emit(f"{out} = {src}.head({int(task.params.n)})")

    @dispatch(SampleTask)  # type: ignore[no-redef]
    def visit(self, task: SampleTask):
        src, out = self.names(task)
        self.emit(
            f"{out} = {src}.sample(fraction={py_literal(float(task.params.fraction))}, "
            f"seed={py_literal(task.params.seed)})"
        )

    @dispatch(ComputeTask)  # type: ignore[no-redef]
    def visit(self, task: ComputeTask):
        src, out = self.names(task)
        expression = polars_expression(task.params.expression)
        self.emit(
            f"{out} = {src}.with_columns({expression}.alias({py_str(task.params.column)}))"
        )

    @dispatch(CastTask)  # type: ignore[no-redef]
    def visit(self, task: CastTask):
        # Conversion tolérante (une valeur illisible devient nulle) ; vers un entier, la
        # partie décimale est TRONQUÉE, comme Pandas (`np.trunc`) et Spark.
        src, out = self.names(task)
        casts = []
        for target in task.params.columns:
            kind = target.type.value
            source = col(target.name)
            if kind in ("int32", "int64"):
                expression = (
                    f"{source}.cast(pl.Float64, strict=False)"
                    f".cast({POLARS_TYPES[kind]}, strict=False)"
                )
            elif kind == "str":
                expression = f"{source}.cast(pl.String)"
            else:
                expression = f"{source}.cast({POLARS_TYPES[kind]}, strict=False)"
            casts.append(expression)
        self.emit(f"{out} = {src}.with_columns({', '.join(casts)})")

    @dispatch(FillNullTask)  # type: ignore[no-redef]
    def visit(self, task: FillNullTask):
        src, out = self.names(task)
        fills = ", ".join(
            f"{col(name)}.fill_null(pl.lit({py_literal(value)}))"
            for name, value in task.params.values.items()
        )
        self.emit(f"{out} = {src}.with_columns({fills})")

    @dispatch(DropNullTask)  # type: ignore[no-redef]
    def visit(self, task: DropNullTask):
        src, out = self.names(task)
        columns = task.params.columns
        if task.params.how.value == "any":
            self.emit(f"{out} = {src}.drop_nulls(subset={py_list(columns)})")
            return
        nulls = ", ".join(f"{col(c)}.is_null()" for c in columns)
        self.emit(f"{out} = {src}.filter(~pl.all_horizontal({nulls}))")

    @dispatch(PivotTask)  # type: ignore[no-redef]
    def visit(self, task: PivotTask):
        # Agrégation conditionnelle, comme Pandas : null (pas 0) pour une combinaison
        # sans valeur, groupes de clé nulle écartés.
        src, out = self.names(task)
        params = task.params
        method = {"sum": "sum", "mean": "mean", "min": "min", "max": "max"}
        cells = []
        for value in params.pivot_values:
            selected = (
                f"{col(params.value_column)}.filter({col(params.pivot_column)} == "
                f"{py_str(value)})"
            )
            aggregate = (
                f"{selected}.count()"
                if params.aggregation.value == "count"
                else f"{selected}.{method[params.aggregation.value]}()"
            )
            cells.append(
                f"pl.when({selected}.count() > 0).then({aggregate}).alias({py_str(value)})"
            )
        self.emit(
            f"{out} = {src}.drop_nulls(subset={py_list(params.index)})"
            f".group_by({py_list(params.index)}, maintain_order=True)"
            f".agg({', '.join(cells)})"
        )

    @dispatch(UnpivotTask)  # type: ignore[no-redef]
    def visit(self, task: UnpivotTask):
        src, out = self.names(task)
        params = task.params
        frame = src
        schema = self.schema(task.dependency[0])
        families = {schema_hints.family(schema, c) for c in params.value_columns}
        if column_types.FLOAT in families and families <= {
            column_types.INT,
            column_types.FLOAT,
        }:
            # Polars n'empile que des colonnes de même type : entiers et décimaux en Float64.
            frame += f".with_columns(pl.col({py_list(params.value_columns)}).cast(pl.Float64))"
        self.emit(
            f"{out} = {frame}.unpivot(on={py_list(params.value_columns)}, "
            f"index={py_list(params.id_columns)}, "
            f"variable_name={py_str(params.variable_column)}, "
            f"value_name={py_str(params.value_column)})"
        )

    @staticmethod
    def over(partition) -> str:
        return f".over({py_list(partition)})" if partition else ""

    @dispatch(WindowTask)  # type: ignore[no-redef]
    def visit(self, task: WindowTask):
        # Tri stable par partition puis par ordre (nulls en dernier, comme Pandas), puis
        # l'expression évaluée partition par partition (`over`).
        src, out = self.names(task)
        params = task.params
        partition = list(params.partition_by)
        over = self.over(partition)
        self.emit(f"{out} = {src}{self.sort(params.order_by, partition)}")
        function = params.function.value
        row_number = "pl.int_range(1, pl.len() + 1, dtype=pl.Int32)"
        if function == "row_number":
            expression = f"{row_number}{over}"
        elif function == "rank":
            # Le rang d'une ligne : le numéro de la PREMIÈRE ligne de ses ex aequo.
            ties = partition + [c["name"] for c in params.order_by]
            self.emit(
                f"{out} = {out}.with_columns({row_number}{over}.alias('__graal_rn'))"
            )
            expression = f"pl.col('__graal_rn').min().over({py_list(ties)})"
        elif function == "dense_rank":
            ties = partition + [c["name"] for c in params.order_by]
            expression = (
                f"pl.struct({py_list(ties)}).is_first_distinct().cast(pl.Int32)"
                f".cum_sum(){over}"
            )
        elif function == "cumulative_sum":
            expression = f"{col(params.column)}.cum_sum(){over}"
        elif function in ("lag", "lead"):
            offset = params.lag_offset if function == "lag" else -params.lag_offset
            expression = f"{col(params.column)}.shift({int(offset)}){over}"
        else:
            method = "rolling_sum" if function == "rolling_sum" else "rolling_mean"
            expression = (
                f"{col(params.column)}.{method}(window_size={int(params.size)}, "
                f"min_samples=1){over}"
            )
        self.emit(
            f"{out} = {out}.with_columns({expression}.alias({py_str(params.output)}))"
        )
        if function == "rank":
            self.emit(f"{out} = {out}.drop('__graal_rn')")

    @dispatch(ExplodeTask)  # type: ignore[no-redef]
    def visit(self, task: ExplodeTask):
        # `str.split` de Polars coupe sur un texte LITTÉRAL ; un null reste une ligne nulle.
        src, out = self.names(task)
        name = py_str(task.params.column)
        self.emit(
            f"{out} = {src}.with_columns({col(task.params.column)}.str.split("
            f"{py_str(task.params.separator)})).explode({name})"
        )

    STRING_METHODS = {
        "upper": ".str.to_uppercase()",
        "lower": ".str.to_lowercase()",
        "trim": ".str.strip_chars(' ')",
    }

    @dispatch(StringTask)  # type: ignore[no-redef]
    def visit(self, task: StringTask):
        src, out = self.names(task)
        params = task.params
        expression = col(params.column) + self.STRING_METHODS[params.operation.value]
        self.emit(
            f"{out} = {src}.with_columns({expression}.alias("
            f"{py_str(params.output or params.column)}))"
        )

    DATE_PARTS = {"year": "year", "quarter": "quarter", "month": "month", "day": "day"}

    @dispatch(DatePartTask)  # type: ignore[no-redef]
    def visit(self, task: DatePartTask):
        # Date ISO (`AAAA-MM-JJ`, avec ou sans heure) ; illisible : null.
        src, out = self.names(task)
        params = task.params
        source = col(params.column)
        parsed = ", ".join(
            f"{source}.str.strptime(pl.Datetime, {py_str(fmt)}, strict=False)"
            for fmt in ("%Y-%m-%dT%H:%M:%S", "%Y-%m-%d %H:%M:%S", "%Y-%m-%d")
        )
        self.emit(
            f"{out} = {src}.with_columns(pl.coalesce({parsed})"
            f".dt.{self.DATE_PARTS[params.part.value]}().cast(pl.Int32)"
            f".alias({py_str(params.output)}))"
        )

    # ── Lot « fonctions » (2026-10-27) ────────────────────────────────────────

    @dispatch(DeduplicateTask)  # type: ignore[no-redef]
    def visit(self, task: DeduplicateTask):
        src, out = self.names(task)
        self.emit(
            f"{out} = {src}{self.sort(task.params.order_by)}"
            f".unique(subset={py_list(task.params.keys)}, keep='first', "
            "maintain_order=True)"
        )

    @dispatch(RegexTask)  # type: ignore[no-redef]
    def visit(self, task: RegexTask):
        src, out = self.names(task)
        params = task.params
        source = col(params.column)
        if params.operation.value == "extract":
            # Groupe 0 = toute la correspondance (numérotation du moteur) ; null sans
            # correspondance, comme Pandas.
            expression = (
                f"{source}.str.extract({py_str(params.pattern)}, {int(params.group)})"
            )
        else:
            expression = (
                f"{source}.str.replace_all({py_str(params.pattern)}, "
                f"{py_str(params.replacement)})"
            )
        self.emit(
            f"{out} = {src}.with_columns({expression}.alias("
            f"{py_str(params.output or params.column)}))"
        )

    @dispatch(DateParseTask)  # type: ignore[no-redef]
    def visit(self, task: DateParseTask):
        src, out = self.names(task)
        params = task.params
        spec = date_spec(params.format)
        source = col(params.column)
        kind = "pl.Datetime" if spec.has_time else "pl.Date"
        expression = (
            f"pl.when({source}.str.contains({py_str('^' + spec.shape + '$')}))"
            f".then({source}.str.strptime({kind}, {py_str(spec.strftime)}, strict=False)"
            f".dt.strftime({py_str(spec.output_strftime)}))"
        )
        self.emit(
            f"{out} = {src}.with_columns({expression}.alias("
            f"{py_str(params.output or params.column)}))"
        )

    @dispatch(BinTask)  # type: ignore[no-redef]
    def visit(self, task: BinTask):
        src, out = self.names(task)
        source = col(task.params.column)
        chain = "pl"
        for low, high, label in task.params.intervals():
            chain += (
                f".when(({source} >= {py_literal(low)}) & ({source} < {py_literal(high)}))"
                f".then(pl.lit({py_str(label)}))"
            )
        self.emit(
            f"{out} = {src}.with_columns({chain}.otherwise(pl.lit(None, dtype=pl.String))"
            f".alias({py_str(task.params.output)}))"
        )
