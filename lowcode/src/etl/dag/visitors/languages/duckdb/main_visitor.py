# SPDX-License-Identifier: Apache-2.0
"""Export DuckDB (2026-10-27) : le DAG en un script SQL DuckDB.

DuckDB est un moteur SQL analytique embarqué (un processus, aucun serveur) : l'export qui
se RELIT — un analyste ou un auditeur lit le pipeline en SQL —, qui se rejoue avec la
seule CLI (`duckdb < src/pipeline.sql`) et dont le dialecte est proche du SQL standard
(une base pour Trino ou dbt ensuite). La référence de sens reste Pandas : chaque tâche est
traduite pour rendre les MÊMES lignes (`tests/unit/dag/test_export_languages.py`).

Chaque tâche devient une vue temporaire `"df_<id>"` (l'échantillon, lui, une table : un
tirage doit être fait UNE fois) ; chaque écriture, un `COPY … TO`. Colonnes en
identifiants entre guillemets (`sql_ident`), valeurs en littéraux (`ansi_str`,
`sql_number`) : aucune chaîne du DAG n'entre telle quelle dans le SQL (règle 9).

L'archive porte aussi `src/code.py`, un lanceur Python FIXE : il ouvre DuckDB, pose, si le
pipeline lit ou écrit S3, un secret construit à l'exécution depuis l'environnement (jamais
depuis le DAG, règle 10), puis exécute `pipeline.sql`.
"""

from dataclasses import dataclass, field

from multipledispatch import dispatch  # type: ignore[import]

from etl.custom_exceptions import UnsupportedTaskError
from etl.dag.codegen import (
    UnsafeValueError,
    ansi_str,
    py_literal,
    sql_ident,
    sql_number,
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
from etl.dag.visitors.expressions import sql_expression
from etl.dag.visitors.interfaces import IntVisitor
from etl.dag.visitors.languages.dask.buffer import get_python_configuration
from etl.dag.visitors.languages.exports_io import column_type, require_files
from etl.dag.visitors.utils import StringBuffer, VisitorBuffer

DUCKDB_REQUIREMENT = "duckdb>=1.1,<2"
SQL_FILE = "src/pipeline.sql"
DUCKDB_TYPES = {
    "int32": "INTEGER",
    "int64": "BIGINT",
    "str": "VARCHAR",
    "bool": "BOOLEAN",
    "double": "DOUBLE",
}
JOIN_TYPES = {
    "inner": "INNER JOIN",
    "left": "LEFT JOIN",
    "right": "RIGHT JOIN",
    "outer": "FULL OUTER JOIN",
    "full": "FULL OUTER JOIN",
}
HEADER = """-- Pipeline généré par graal (moteur low-code), dialecte DuckDB.
-- Exécution : `python src/code.py` (pose le secret S3 depuis l'environnement si besoin),
-- ou `duckdb < src/pipeline.sql` pour des fichiers locaux.
"""

RUNNER = '''"""Lanceur de l'export DuckDB de graal : exécute `pipeline.sql` (fichier voisin).

Si le pipeline lit ou écrit S3, le secret DuckDB est construit ICI, à l'exécution, depuis
l'environnement (AWS_ACCESS_KEY_ID, AWS_SECRET_ACCESS_KEY, AWS_SESSION_TOKEN facultatif,
AWS_ENDPOINT_URL facultatif) : aucune clé n'est écrite dans le code ni dans le SQL.
L'extension `httpfs` doit être présente : dans l'image `polars-duckdb` de graal, elle l'est
(GRAAL_DUCKDB_EXTENSION_DIRECTORY) ; ailleurs, `INSTALL httpfs` une fois, hors du run. Le lanceur ne
télécharge jamais d'extension (autoinstall coupé).
"""

import os
import urllib.parse
from pathlib import Path

import duckdb

USES_S3 = {uses_s3}
S3_REGION = {region}


def quoted(value):
    return "'" + str(value).replace("'", "''") + "'"


def s3_secret(connection):
    options = [
        "TYPE s3",
        "KEY_ID " + quoted(os.environ["AWS_ACCESS_KEY_ID"]),
        "SECRET " + quoted(os.environ["AWS_SECRET_ACCESS_KEY"]),
    ]
    if os.environ.get("AWS_SESSION_TOKEN"):
        options.append("SESSION_TOKEN " + quoted(os.environ["AWS_SESSION_TOKEN"]))
    endpoint = os.environ.get("AWS_ENDPOINT_URL")
    if endpoint:
        url = urllib.parse.urlsplit(endpoint)
        options.append("ENDPOINT " + quoted(url.netloc))
        options.append("URL_STYLE 'path'")
        options.append("USE_SSL " + ("true" if url.scheme == "https" else "false"))
    if S3_REGION:
        options.append("REGION " + quoted(S3_REGION))
    connection.execute("LOAD httpfs")
    connection.execute("CREATE OR REPLACE SECRET graal_s3 (" + ", ".join(options) + ")")


def configuration():
    # Jamais de téléchargement d'extension pendant le run ; l'image de graal (polars-duckdb) porte
    # httpfs dans GRAAL_DUCKDB_EXTENSION_DIRECTORY. Hors de graal : le répertoire par défaut.
    config = {"autoinstall_known_extensions": False}
    directory = os.environ.get("GRAAL_DUCKDB_EXTENSION_DIRECTORY")
    if directory:
        config["extension_directory"] = directory
    return config


def main():
    connection = duckdb.connect(config=configuration())
    if USES_S3:
        s3_secret(connection)
    script = (Path(__file__).parent / "pipeline.sql").read_text(encoding="utf-8")
    connection.execute(script)


if __name__ == "__main__":
    main()
'''


@dataclass
class Buffer(VisitorBuffer):
    requirements: StringBuffer = field(
        default_factory=lambda: StringBuffer(
            prefix=DUCKDB_REQUIREMENT,
            separator=Separator.SIMPLE_CARRIAGE,
            unique=True,
        ),
        metadata={"filename": "requirements.txt"},
    )
    sql: StringBuffer = field(
        default_factory=lambda: StringBuffer(
            prefix=HEADER, separator=Separator.SIMPLE_CARRIAGE
        ),
        metadata={"filename": SQL_FILE},
    )
    runner: StringBuffer = field(
        default_factory=StringBuffer,
        metadata={"filename": "src/code.py"},
    )
    pyproject: StringBuffer = field(
        default_factory=lambda: StringBuffer(
            dedent=True,
            prefix=get_python_configuration(
                package="src",
                description="Run a pipeline in DuckDB",
                dependencies=['python = "^3.10"', 'duckdb = ">=1.1,<2"'],
            ),
            unique=True,
        ),
        metadata={"filename": "pyproject.toml"},
    )


def q(name: str) -> str:
    return sql_ident(name)


def typed_value(value: str, kind) -> str:
    """Littéral d'un filtre selon le type CONNU de la colonne : DuckDB convertirait la
    colonne texte en entier pour la comparer à `5`, et échouerait. Type inconnu : un
    nombre ASCII reste un nombre (règle de `py_value`)."""
    if kind == column_types.STR:
        return ansi_str(value)
    text = value.strip()
    if kind in (column_types.INT, column_types.FLOAT):
        try:
            number = float(text)
        except ValueError:
            return ansi_str(value)
        if text.lstrip("-").isdigit():
            return sql_number(int(text))
        return sql_number(number)
    if text.isascii() and text.isdigit():
        return sql_number(int(text))
    return ansi_str(value)


def scalar(value) -> str:
    """Valeur de remplacement d'un null : booléen, nombre ou texte."""
    if isinstance(value, bool):
        return "TRUE" if value else "FALSE"
    if isinstance(value, (int, float)):
        return sql_number(value)
    return ansi_str(value)


class FilterVisitor(IntVisitor):
    def __init__(self, schema):
        self.schema = schema

    def value(self, node, raw) -> str:
        return typed_value(raw, schema_hints.family(self.schema, node.left))

    def compare(self, node, op: str) -> str:
        return f"({q(node.left)} {op} {self.value(node, node.right)})"

    @dispatch(AndFilter)
    def visit(self, node):
        return "(" + " AND ".join(n.accept(self) for n in node.conditions) + ")"

    @dispatch(OrFilter)
    def visit(self, node):
        return "(" + " OR ".join(n.accept(self) for n in node.conditions) + ")"

    @dispatch(NotFilter)
    def visit(self, node):
        return f"(NOT {node.condition.accept(self)})"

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
        return self.compare(node, "=")

    @dispatch(NotEqualFilter)
    def visit(self, node):
        return self.compare(node, "<>")

    @dispatch(NotNullFilter)
    def visit(self, node):
        return f"({q(node.left)} IS NOT NULL)"

    @dispatch(LikeFilter)
    def visit(self, node):
        # Même sens que Pandas (`str.contains`) : recherche d'une expression régulière.
        return f"regexp_matches({q(node.left)}, {ansi_str(node.right)})"

    @dispatch(InFilter)
    def visit(self, node):
        values = ", ".join(self.value(node, v) for v in node.values())
        return f"({q(node.left)} IN ({values}))"

    @dispatch(BetweenFilter)
    def visit(self, node):
        low, high = (self.value(node, v) for v in node.values())
        return f"({q(node.left)} BETWEEN {low} AND {high})"


class Visitor(AbstractVisitor):
    def __init__(self):
        self.buffer = Buffer()
        self.schemas = {}
        self.uses_s3 = False
        self.region = None

    def before_tasks(self, dag):
        self.schemas = schema_hints.known_schemas(dag)
        for task in dag.tasks:
            pair = schema_hints.case_collision(self.schemas.get(task.id))
            if pair is not None:
                raise UnsupportedTaskError(
                    task_type=task.type.value,
                    language="duckdb",
                    reason=schema_hints.case_collision_reason(pair),
                    task_id=task.id,
                )

    def to_zip(self):
        self.buffer.runner.append(
            RUNNER.replace("{uses_s3}", py_literal(self.uses_s3)).replace(
                "{region}", py_literal(self.region)
            )
        )
        return super().to_zip()

    # ── Outils ────────────────────────────────────────────────────────────────

    def statement(self, text: str):
        self.buffer.sql.append(text + ";")

    def view(self, task, query: str, table: bool = False):
        kind = "TABLE" if table else "VIEW"
        self.statement(
            f"CREATE OR REPLACE TEMP {kind} {q(var('df', task.id))} AS {query}"
        )

    @staticmethod
    def source(task, index: int = 0) -> str:
        return q(var("df", task.dependency[index]))

    def schema(self, task_id):
        return self.schemas.get(task_id)

    def input_names(self, task, index: int = 0):
        return schema_hints.names(self.schema(task.dependency[index]))

    def replace_or_add(self, task, pairs):
        """`SELECT * REPLACE (…)` pour une colonne existante (à sa place, comme
        `DataFrame.assign`), `SELECT *, …` pour une nouvelle."""
        existing = self.input_names(task) or []
        replaced = [f"{e} AS {q(n)}" for n, e in pairs if n in existing]
        added = [f"{e} AS {q(n)}" for n, e in pairs if n not in existing]
        select = "*"
        if replaced:
            select += f" REPLACE ({', '.join(replaced)})"
        if added:
            select += ", " + ", ".join(added)
        self.view(task, f"SELECT {select} FROM {self.source(task)}")

    def path(self, params) -> str:
        path = params.get_file_path(protocol="abfs")
        if path.startswith("s3a://"):
            path = "s3://" + path[len("s3a://") :]
        if params.connector.type == ConnectorType.S3:
            self.uses_s3 = True
            self.region = params.connector.options.region_name or self.region
        return ansi_str(path)

    @staticmethod
    def delimiter(csv) -> str:
        value = csv.separator or csv.delimiter
        return "" if value is None else f", delim = {ansi_str(value)}"

    @staticmethod
    def order(columns) -> str:
        return ", ".join(
            f"{q(c['name'])} {c['direction'].upper()} NULLS LAST" for c in columns
        )

    # ── Lecture, écriture, affichage ──────────────────────────────────────────

    @dispatch(ReadTask)  # type: ignore[no-redef]
    def visit(self, task: ReadTask):
        params = task.params
        require_files(params, "duckdb")
        if params.object.type.value == "parquet":
            self.view(task, f"SELECT * FROM read_parquet({self.path(params)})")
            return
        csv = params.object
        options = f", header = {'true' if csv.header else 'false'}"
        options += self.delimiter(csv)
        if params.structure:
            columns = ", ".join(
                f"{ansi_str(c['name'])}: {ansi_str(DUCKDB_TYPES[column_type(c['type'])])}"
                for c in params.structure
            )
            options += f", columns = {{{columns}}}"
        self.view(task, f"SELECT * FROM read_csv({self.path(params)}{options})")

    @dispatch(WriteTask)  # type: ignore[no-redef]
    def visit(self, task: WriteTask):
        params = task.params
        require_files(params, "duckdb")
        if params.object.type.value == "parquet":
            options = "FORMAT parquet"
        else:
            csv = params.object
            options = f"FORMAT csv, HEADER {'true' if csv.header else 'false'}"
            value = csv.separator or csv.delimiter
            if value is not None:
                options += f", DELIMITER {ansi_str(value)}"
        self.statement(
            f"COPY (SELECT * FROM {self.source(task)}) TO {self.path(params)} ({options})"
        )

    @dispatch(PrintTask)  # type: ignore[no-redef]
    def visit(self, task: PrintTask):
        lines = task.params.number_of_lines if task.params else None
        limit = "" if lines is None else f" LIMIT {int(lines)}"
        self.statement(
            f"COPY (SELECT * FROM {self.source(task)}{limit}) TO '/dev/stdout' "
            "(FORMAT csv, HEADER true)"
        )

    # ── Tâches historiques ────────────────────────────────────────────────────

    @dispatch(FilterTask)  # type: ignore[no-redef]
    def visit(self, task: FilterTask):
        predicate = FilterVisitor(self.schema(task.dependency[0])).visit(task.params)
        self.view(task, f"SELECT * FROM {self.source(task)} WHERE {predicate}")

    @dispatch(OrderTask)  # type: ignore[no-redef]
    def visit(self, task: OrderTask):
        self.view(
            task,
            f"SELECT * FROM {self.source(task)} ORDER BY {self.order(task.params.columns)}",
        )

    @dispatch(RenameTask)  # type: ignore[no-redef]
    def visit(self, task: RenameTask):
        self.view(
            task,
            f"SELECT * RENAME ({q(task.params.old_name)} AS {q(task.params.new_name)}) "
            f"FROM {self.source(task)}",
        )

    @dispatch(DropTask)  # type: ignore[no-redef]
    def visit(self, task: DropTask):
        columns = ", ".join(q(c) for c in task.params.columns)
        self.view(task, f"SELECT * EXCLUDE ({columns}) FROM {self.source(task)}")

    @dispatch(DistinctTask)  # type: ignore[no-redef]
    def visit(self, task: DistinctTask):
        if not task.params.columns:
            self.view(task, f"SELECT DISTINCT * FROM {self.source(task)}")
            return
        columns = ", ".join(q(c) for c in task.params.columns)
        # Une ligne par valeur des colonnes ; laquelle n'est pas garantie (comme Spark).
        self.view(task, f"SELECT DISTINCT ON ({columns}) * FROM {self.source(task)}")

    @dispatch(JoinTask)  # type: ignore[no-redef]
    def visit(self, task: JoinTask):
        """Comme `DataFrame.merge` de Pandas : une clé de même nom n'apparaît qu'une fois
        (`COALESCE` gauche, droite), deux clés de noms différents restent toutes deux ;
        une autre colonne présente des deux côtés devient `_x`/`_y` (schémas connus)."""
        params = task.params
        join = JOIN_TYPES.get(params.join_type)
        if join is None:
            raise UnsafeValueError(
                f"jointure : type {params.join_type!r} refusé, attendu "
                f"{', '.join(sorted(JOIN_TYPES))}"
            )
        same = [c["left"] for c in params.columns if c["left"] == c["right"]]
        condition = " AND ".join(
            f"l.{q(c['left'])} = r.{q(c['right'])}" for c in params.columns
        )
        left_names = self.input_names(task, 0)
        right_names = self.input_names(task, 1)
        if left_names is not None and right_names is not None:
            overlap = set(
                schema_hints.join_overlap(
                    self.schema(task.dependency[0]),
                    self.schema(task.dependency[1]),
                    params,
                )
            )
            selected = []
            for name in left_names:
                if name in same:
                    selected.append(f"COALESCE(l.{q(name)}, r.{q(name)}) AS {q(name)}")
                elif name in overlap:
                    selected.append(f"l.{q(name)} AS {q(name + '_x')}")
                else:
                    selected.append(f"l.{q(name)}")
            for name in right_names:
                if name in same:
                    continue
                if name in overlap:
                    selected.append(f"r.{q(name)} AS {q(name + '_y')}")
                else:
                    selected.append(f"r.{q(name)}")
            columns = ", ".join(selected)
        else:
            replace = ", ".join(f"COALESCE(l.{q(n)}, r.{q(n)}) AS {q(n)}" for n in same)
            exclude = ", ".join(q(n) for n in same)
            columns = "l.*" + (f" REPLACE ({replace})" if same else "")
            columns += ", r.*" + (f" EXCLUDE ({exclude})" if same else "")
        self.view(
            task,
            f"SELECT {columns} FROM {self.source(task, 0)} AS l {join} "
            f"{self.source(task, 1)} AS r ON {condition}",
        )

    AGGREGATIONS = {"sum": "SUM", "min": "MIN", "max": "MAX", "mean": "AVG"}

    @dispatch(AggTask)  # type: ignore[no-redef]
    def visit(self, task: AggTask):
        # Pandas (`groupby`) écarte les groupes de clé nulle : même chose ici.
        groups = [q(c) for c in task.params.group_columns]
        selected = list(groups)
        for aggregation in task.params.aggregations:
            kind = aggregation.type.value
            for column in aggregation.columns:
                if kind == "count":
                    selected.append(f'COUNT({q(column)}) AS "count"')
                elif kind == "sum":
                    # Pandas : la somme d'un groupe sans valeur vaut 0 (SQL : NULL).
                    selected.append(
                        f"COALESCE(SUM({q(column)}), 0) AS {q('sum_' + column)}"
                    )
                else:
                    selected.append(
                        f"{self.AGGREGATIONS[kind]}({q(column)}) AS {q(kind + '_' + column)}"
                    )
        not_null = " AND ".join(f"{g} IS NOT NULL" for g in groups)
        self.view(
            task,
            f"SELECT {', '.join(selected)} FROM {self.source(task)} "
            f"WHERE {not_null} GROUP BY {', '.join(groups)}",
        )

    # ── Préparation de données ────────────────────────────────────────────────

    @dispatch(SelectTask)  # type: ignore[no-redef]
    def visit(self, task: SelectTask):
        columns = ", ".join(q(c) for c in task.params.columns)
        self.view(task, f"SELECT {columns} FROM {self.source(task)}")

    @dispatch(UnionTask)  # type: ignore[no-redef]
    def visit(self, task: UnionTask):
        # Union PAR NOM de colonne ; `UNION BY NAME` retire les doublons.
        operator = " UNION BY NAME " if task.params.distinct else " UNION ALL BY NAME "
        query = operator.join(
            f"SELECT * FROM {self.source(task, i)}" for i in range(len(task.dependency))
        )
        self.view(task, query)

    @dispatch(LimitTask)  # type: ignore[no-redef]
    def visit(self, task: LimitTask):
        self.view(task, f"SELECT * FROM {self.source(task)} LIMIT {int(task.params.n)}")

    @dispatch(SampleTask)  # type: ignore[no-redef]
    def visit(self, task: SampleTask):
        # Tirage de Bernoulli ; une TABLE : une vue retirerait à chaque lecture.
        percent = sql_number(float(task.params.fraction) * 100)
        seed = (
            "" if task.params.seed is None else f" REPEATABLE ({int(task.params.seed)})"
        )
        self.view(
            task,
            f"SELECT * FROM {self.source(task)} USING SAMPLE bernoulli({percent} PERCENT)"
            f"{seed}",
            table=True,
        )

    @dispatch(ComputeTask)  # type: ignore[no-redef]
    def visit(self, task: ComputeTask):
        expression = sql_expression(task.params.expression, q)
        self.replace_or_add(task, [(task.params.column, expression)])

    @dispatch(CastTask)  # type: ignore[no-redef]
    def visit(self, task: CastTask):
        # Conversion tolérante (`TRY_CAST`) ; vers un entier, partie décimale TRONQUÉE.
        pairs = []
        for target in task.params.columns:
            kind = target.type.value
            source = q(target.name)
            if kind in ("int32", "int64"):
                expression = f"TRY_CAST(TRUNC(TRY_CAST({source} AS DOUBLE)) AS {DUCKDB_TYPES[kind]})"
            elif kind == "str":
                expression = f"CAST({source} AS VARCHAR)"
            else:
                expression = f"TRY_CAST({source} AS {DUCKDB_TYPES[kind]})"
            pairs.append((target.name, expression))
        self.replace_or_add(task, pairs)

    @dispatch(FillNullTask)  # type: ignore[no-redef]
    def visit(self, task: FillNullTask):
        pairs = [
            (name, f"COALESCE({q(name)}, {scalar(value)})")
            for name, value in task.params.values.items()
        ]
        self.replace_or_add(task, pairs)

    @dispatch(DropNullTask)  # type: ignore[no-redef]
    def visit(self, task: DropNullTask):
        columns = task.params.columns
        if task.params.how.value == "any":
            predicate = " AND ".join(f"{q(c)} IS NOT NULL" for c in columns)
        else:
            predicate = "NOT (" + " AND ".join(f"{q(c)} IS NULL" for c in columns) + ")"
        self.view(task, f"SELECT * FROM {self.source(task)} WHERE {predicate}")

    @dispatch(PivotTask)  # type: ignore[no-redef]
    def visit(self, task: PivotTask):
        # Agrégation conditionnelle : null (pas 0) pour une combinaison sans valeur,
        # groupes de clé nulle écartés, comme Pandas.
        params = task.params
        index = [q(c) for c in params.index]
        cells = []
        for value in params.pivot_values:
            case = (
                f"CASE WHEN {q(params.pivot_column)} = {ansi_str(value)} "
                f"THEN {q(params.value_column)} END"
            )
            aggregation = params.aggregation.value
            if aggregation == "count":
                cell = f"NULLIF(COUNT({case}), 0)"
            elif aggregation == "mean":
                cell = f"AVG({case})"
            else:
                cell = f"{aggregation.upper()}({case})"
            cells.append(f"{cell} AS {q(value)}")
        not_null = " AND ".join(f"{c} IS NOT NULL" for c in index)
        self.view(
            task,
            f"SELECT {', '.join(index + cells)} FROM {self.source(task)} "
            f"WHERE {not_null} GROUP BY {', '.join(index)}",
        )

    @dispatch(UnpivotTask)  # type: ignore[no-redef]
    def visit(self, task: UnpivotTask):
        # Une sélection par colonne dépivotée, réunies : `UNPIVOT` de DuckDB écarterait
        # les nulls, que Pandas (`melt`) garde.
        params = task.params
        ids = [q(c) for c in params.id_columns]
        selects = [
            "SELECT "
            + ", ".join(
                ids
                + [
                    f"{ansi_str(c)} AS {q(params.variable_column)}",
                    f"{q(c)} AS {q(params.value_column)}",
                ]
            )
            + f" FROM {self.source(task)}"
            for c in params.value_columns
        ]
        self.view(task, " UNION ALL ".join(selects))

    def over(self, params) -> str:
        clauses = []
        if params.partition_by:
            clauses.append(
                "PARTITION BY " + ", ".join(q(c) for c in params.partition_by)
            )
        clauses.append("ORDER BY " + self.order(params.order_by))
        return " ".join(clauses)

    @dispatch(WindowTask)  # type: ignore[no-redef]
    def visit(self, task: WindowTask):
        params = task.params
        over = self.over(params)
        function = params.function.value
        if function in ("row_number", "rank", "dense_rank"):
            expression = f"CAST({function.upper()}() OVER ({over}) AS INTEGER)"
        elif function == "cumulative_sum":
            expression = (
                f"SUM({q(params.column)}) OVER ({over} "
                "ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW)"
            )
        elif function in ("lag", "lead"):
            expression = (
                f"{function.upper()}({q(params.column)}, {int(params.lag_offset)}) "
                f"OVER ({over})"
            )
        else:
            aggregate = "SUM" if function == "rolling_sum" else "AVG"
            expression = (
                f"{aggregate}({q(params.column)}) OVER ({over} ROWS BETWEEN "
                f"{int(params.size) - 1} PRECEDING AND CURRENT ROW)"
            )
        self.replace_or_add(task, [(params.output, expression)])

    @dispatch(ExplodeTask)  # type: ignore[no-redef]
    def visit(self, task: ExplodeTask):
        # `string_split` coupe sur un texte LITTÉRAL ; une valeur nulle garde UNE ligne
        # nulle (comme `explode` de Pandas), d'où le `[NULL]`.
        name = task.params.column
        exploded = (
            f"UNNEST(COALESCE(string_split({q(name)}, {ansi_str(task.params.separator)}), "
            f"[NULL::VARCHAR])) AS {q(name)}"
        )
        names = self.input_names(task)
        if names is None:
            columns = f"* EXCLUDE ({q(name)}), {exploded}"
        else:
            columns = ", ".join(exploded if n == name else q(n) for n in names)
        self.view(task, f"SELECT {columns} FROM {self.source(task)}")

    @dispatch(StringTask)  # type: ignore[no-redef]
    def visit(self, task: StringTask):
        params = task.params
        source = q(params.column)
        expression = {
            "upper": f"upper({source})",
            "lower": f"lower({source})",
            # Les espaces seulement, comme `trim` en SQL, Spark et Flink.
            "trim": f"trim({source}, ' ')",
        }[params.operation.value]
        self.replace_or_add(task, [(params.output or params.column, expression)])

    @dispatch(DatePartTask)  # type: ignore[no-redef]
    def visit(self, task: DatePartTask):
        params = task.params
        part = params.part.value
        expression = (
            f"CAST(EXTRACT({part} FROM TRY_CAST({q(params.column)} AS TIMESTAMP)) "
            "AS INTEGER)"
        )
        self.replace_or_add(task, [(params.output, expression)])

    # ── Lot « fonctions » (2026-10-27) ────────────────────────────────────────

    @dispatch(DeduplicateTask)  # type: ignore[no-redef]
    def visit(self, task: DeduplicateTask):
        params = task.params
        keys = ", ".join(q(c) for c in params.keys)
        self.view(
            task,
            f"SELECT * FROM {self.source(task)} QUALIFY ROW_NUMBER() OVER "
            f"(PARTITION BY {keys} ORDER BY {self.order(params.order_by)}) = 1",
        )

    @dispatch(RegexTask)  # type: ignore[no-redef]
    def visit(self, task: RegexTask):
        params = task.params
        source = q(params.column)
        if params.operation.value == "extract":
            # `regexp_extract` rend « » sans correspondance : null, comme Pandas.
            expression = (
                f"CASE WHEN regexp_matches({source}, {ansi_str(params.pattern)}) THEN "
                f"regexp_extract({source}, {ansi_str(params.pattern)}, "
                f"{int(params.group)}) END"
            )
        else:
            expression = (
                f"regexp_replace({source}, {ansi_str(params.pattern)}, "
                f"{ansi_str(params.replacement)}, 'g')"
            )
        self.replace_or_add(task, [(params.output or params.column, expression)])

    @dispatch(DateParseTask)  # type: ignore[no-redef]
    def visit(self, task: DateParseTask):
        params = task.params
        spec = date_spec(params.format)
        source = q(params.column)
        expression = (
            f"CASE WHEN regexp_full_match({source}, {ansi_str(spec.shape)}) THEN "
            f"strftime(try_strptime({source}, {ansi_str(spec.strftime)}), "
            f"{ansi_str(spec.output_strftime)}) END"
        )
        self.replace_or_add(task, [(params.output or params.column, expression)])

    @dispatch(BinTask)  # type: ignore[no-redef]
    def visit(self, task: BinTask):
        source = q(task.params.column)
        cases = " ".join(
            f"WHEN {source} >= {sql_number(low)} AND {source} < {sql_number(high)} "
            f"THEN {ansi_str(label)}"
            for low, high, label in task.params.intervals()
        )
        self.replace_or_add(task, [(task.params.output, f"CASE {cases} END")])
