# SPDX-License-Identifier: Apache-2.0
import logging

from multipledispatch import dispatch  # type: ignore[import]

from etl.dag import sql_dialects
from etl.dag.codegen import py_list, py_literal, py_secret, py_str, sql_quote, var
from etl.dag.runtime import RUNTIME_IMPORT
from etl.dag.schemas.connectors import PostgresCdcConnector
from etl.dag.schemas.datastores import (
    MilvusReader,
    MilvusWriter,
    Neo4jReader,
    Neo4jWriter,
    OpenSearchReader,
    OpenSearchWriter,
    QdrantReader,
    QdrantWriter,
)
from etl.dag.schemas.enums import ConnectorType, SaveMode
from etl.dag.schemas.params import (
    CsvReader,
    CsvWriter,
    JoblibReader,
    JoblibWriter,
    JsonReader,
    JsonWriter,
    ParquetReader,
    ParquetWriter,
    PickleReader,
    PickleWriter,
    Sas7bdatReader,
    SQLDataReader,
    SQLDataWriter,
)
from etl.dag.schemas.sources import (
    CDC_COLUMNS,
    HttpObject,
    IcebergReader,
    IcebergWriter,
)
from etl.dag.visitors.abstract_visitor import AbstractVisitor
from etl.dag.visitors.enums import SparkTypes, SQLTypes, dag_type
from etl.dag.visitors.languages.pyspark.buffer import Buffer
from etl.dag.visitors.utils import StringBuffer

logger = logging.getLogger(__name__)


def jdbc_options(reader) -> str:
    """`.option(...)` de connexion JDBC : URL du SGBD, `driver` explicite, propriétés TLS FIXES
    (jamais une option libre : une option arbitraire de pgjdbc exécute du code)."""
    options = [
        f".option('url', {py_str(sql_dialects.jdbc_url(reader))})",
        f".option('user', {py_str(reader.user)})",
        f".option('password', {py_secret(reader.password)})",
    ]
    for key, value in sql_dialects.jdbc_properties(reader).items():
        options.append(f".option({py_str(key)}, {py_str(value)})")
    return "".join(options)


def uses_pandas(task) -> bool:
    """SFTP et sas7bdat passent par Pandas SUR LE DRIVER (volumes modestes, assumé) : Spark n'a
    ni système de fichiers SFTP épinglé ni lecteur sas7bdat."""
    params = task.params
    return params.connector.type == ConnectorType.SFTP or isinstance(
        params.object, Sas7bdatReader
    )


class IOVisitor(AbstractVisitor):
    """Lectures et écritures PySpark.

    Chemins, séparateurs, noms de colonne, URL et identifiants de connexion passent
    tous par `etl.dag.codegen` (C2 b, revue du 2026-09-27).
    """

    def __init__(self, task):
        self.buffer = Buffer()
        self.task = task

    def runtime(self):
        self.buffer.modules.append(RUNTIME_IMPORT)

    def structure_py(self, extra=()) -> str:
        structure = self.task.params.structure
        if not structure:
            return "None"
        return py_literal(list(structure) + [{"name": n, "type": t} for n, t in extra])

    def from_pandas(self, expression: str, extra=()):
        """`df = gr.spark_from_pandas(spark, <trame Pandas>, structure)` (schéma explicite)."""
        self.runtime()
        self.buffer.modules.append("import pandas as pd")
        self.buffer.logic.append(
            f"{var('df', self.task.id)} = gr.spark_from_pandas(spark, {expression}, "
            f"{self.structure_py(extra)})"
        )

    def pandas_route(self, target):
        """Lecture ou écriture par le visiteur Pandas, sur le driver (`pdf_<id>`)."""
        from etl.dag.visitors.languages.pandas.io_visitor import IOVisitor as PandasIO

        reading = self.task.type.value == "read"
        if not reading:
            dependency = self.task.dependency[0]
            self.runtime()
            self.buffer.logic.append(
                f"{var('pdf', dependency)} = gr.spark_to_pandas({var('df', dependency)})"
            )
        visitor = PandasIO(task=self.task, frame="pdf")
        visitor.visit(target)
        self.buffer.logic.extend(visitor.buffer.logic)
        self.buffer.modules.extend(visitor.buffer.modules)
        self.buffer.requirements.extend(visitor.buffer.requirements)
        if reading:
            self.from_pandas(var("pdf", self.task.id))

    def path(self) -> str:
        return py_str(self.task.params.get_file_path(protocol="wasbs"))

    def struct_schema(self):
        """`CustomSchema = stype.StructType([...])` à partir de `structure`."""
        buffer = StringBuffer()

        buffer.append("""CustomSchema = stype.StructType([""")

        for column in self.task.params.structure:
            buffer.append(
                f"stype.StructField({py_str(column['name'])}, "
                f"stype.{dag_type(SparkTypes, column['type'], 'un schéma de fichier Spark').name}(), True), "
            )

        buffer.append("])")

        self.buffer.logic.append(buffer.get())
        self.buffer.modules.append("import pyspark.sql.types as stype")

    @dispatch(ParquetWriter)  # type: ignore[no-redef]
    def visit(self, reader: ParquetWriter):
        if uses_pandas(self.task):
            return self.pandas_route(reader)
        buffer = StringBuffer()

        buffer.append(
            f"{var('df', self.task.dependency[0])}.write"
            f".format({py_str(reader.type.value)})"
        )

        # `.value` : le format d'un Enum à base str rend « SaveMode.OVERWRITE ». Sans mode, Spark
        # REFUSE un chemin existant (`errorifexists`) : le second run d'un même job échouait
        # (mesuré sur k3d le 2026-10-11) là où Pandas réécrit. Défaut aligné : `overwrite`.
        buffer.append(f".mode({py_str((reader.mode or SaveMode.OVERWRITE).value)})")

        if reader.partition_by:
            buffer.append(f".partitionBy({py_list(reader.partition_by)})")

        buffer.append(f".save({self.path()})")

        self.buffer.logic.append(buffer.get())

    @dispatch(CsvWriter)  # type: ignore[no-redef]
    def visit(self, reader: CsvWriter):
        if uses_pandas(self.task):
            return self.pandas_route(reader)
        buffer = StringBuffer()

        buffer.append(
            f"{var('df', self.task.dependency[0])}.write"
            f".format({py_str(reader.type.value)})"
        )

        if reader.index:
            buffer.append(f'.option("index", {py_str(str(reader.index))})')

        if reader.separator:
            buffer.append(f'.option("sep", {py_str(reader.separator)})')

        if reader.header:
            buffer.append(f'.option("header", {py_literal(reader.header)})')

        if reader.delimiter:
            buffer.append(f'.option("delimiter", {py_str(reader.delimiter)})')

        buffer.append(".mode('overwrite')")  # comme Pandas : un second run réécrit
        buffer.append(f".save({self.path()})")

        self.buffer.logic.append(buffer.get())

    @dispatch(CsvReader)
    def visit(self, reader: CsvReader):
        if uses_pandas(self.task):
            return self.pandas_route(reader)
        if self.task.params.structure:
            self.struct_schema()

        buffer = StringBuffer()

        buffer.append(
            f"{var('df', self.task.id)} = spark.read"
            f".format({py_str(reader.type.value)})"
        )

        if reader.separator:
            buffer.append(f'.option("sep", {py_str(reader.separator)})')

        if reader.header:
            buffer.append(f'.option("header", {py_literal(reader.header)})')

        if reader.delimiter:
            buffer.append(f'.option("delimiter", {py_str(reader.delimiter)})')

        if self.task.params.structure:
            buffer.append(".schema(CustomSchema)")

        buffer.append(f".load({self.path()})")

        self.buffer.logic.append(buffer.get())

    @dispatch(ParquetReader)  # type: ignore[no-redef]
    def visit(self, reader: ParquetReader):
        if uses_pandas(self.task):
            return self.pandas_route(reader)
        if self.task.params.structure:
            self.struct_schema()

        buffer = StringBuffer()

        buffer.append(
            f"{var('df', self.task.id)} = spark"
            f".read.format({py_str(reader.type.value)})"
        )

        if self.task.params.structure:
            buffer.append(".schema(CustomSchema)")

        buffer.append(f".load({self.path()})")

        self.buffer.logic.append(buffer.get())

    @dispatch(SQLDataReader)
    def visit(self, reader: SQLDataReader):
        if self.task.params.structure:
            # Option `customSchema` : un DDL Spark. Chaque nom de colonne y est
            # quoté par backticks, puis le DDL entier est un littéral Python.
            schema = ", ".join(
                f"{sql_quote(column['name'])} {dag_type(SQLTypes, column['type'], 'un schéma JDBC').spark_ddl}"
                for column in self.task.params.structure
            )
            self.buffer.logic.append(f"CustomSchema = {py_str(schema)}")

        buffer = StringBuffer()
        self.buffer.modules.append("import os")
        buffer.append(
            f"{var('df', self.task.id)} = spark.read.format('jdbc')"
            f"{jdbc_options(reader)}"
            f".option('dbtable', {py_str(sql_dialects.qualified_table(reader))})"
        )
        if self.task.params.structure:
            buffer.append('.option("customSchema", CustomSchema)')
        # Plus de `.drop("id")` ni de `.show()` codés en dur (lot L07) : une table sans
        # colonne `id` cassait, et `.show()` lançait un job pour rien.
        buffer.append(".load()")
        self.buffer.logic.append(buffer.get())

    @dispatch(SQLDataWriter)
    def visit(self, reader: SQLDataWriter):
        df = var("df", self.task.dependency[0])
        self.buffer.modules.append("import os")
        self.buffer.logic.append(
            f"{df}.write.format('jdbc'){jdbc_options(reader)}"
            f".option('dbtable', {py_str(sql_dialects.qualified_table(reader))})"
            f".mode({py_str(reader.mode.value)}).save()"
        )

    # ── Lot L07 (2026-10-10) : sas7bdat, JSON, API REST, Iceberg, CDC ─────────

    @dispatch(Sas7bdatReader)
    def visit(self, reader: Sas7bdatReader):
        self.pandas_route(reader)

    @dispatch(JsonReader)
    def visit(self, reader: JsonReader):
        if uses_pandas(self.task):
            return self.pandas_route(reader)
        if self.task.params.structure:
            self.struct_schema()
        buffer = StringBuffer()
        buffer.append(f"{var('df', self.task.id)} = spark.read.format('json')")
        if not reader.lines:
            buffer.append(".option('multiLine', True)")
        if self.task.params.structure:
            buffer.append(".schema(CustomSchema)")
        buffer.append(f".load({self.path()})")
        self.buffer.logic.append(buffer.get())

    @dispatch(JsonWriter)
    def visit(self, writer: JsonWriter):
        if uses_pandas(self.task):
            return self.pandas_route(writer)
        # Spark écrit toujours du JSON Lines (un dossier de fichiers `part-*`).
        self.buffer.logic.append(
            f"{var('df', self.task.dependency[0])}.write.format('json').mode('overwrite')"
            f".save({self.path()})"
        )

    @dispatch(HttpObject)
    def visit(self, obj: HttpObject):
        self.buffer.modules.append("import os")
        self.buffer.requirements.append("requests")
        self.from_pandas(f"pd.json_normalize({self.task.params.http_read_py()})")

    @dispatch(IcebergReader)
    def visit(self, reader: IcebergReader):
        # Par pyiceberg sur le driver : la façade signe les requêtes S3 à distance, ce que le
        # runtime Iceberg de l'image (sans iceberg-aws) ne sait pas faire (lot L07, §14).
        self.buffer.requirements.append("pyiceberg")
        self.from_pandas(f"gr.iceberg_read({self.task.params.table_py()})")

    @dispatch(IcebergWriter)
    def visit(self, writer: IcebergWriter):
        self.runtime()
        self.buffer.requirements.append("pyiceberg")
        self.buffer.logic.append(
            f"gr.iceberg_write(gr.spark_to_pandas({var('df', self.task.dependency[0])}), "
            f"{self.task.params.table_py()}, mode={py_str(writer.mode.value)}, "
            f"keys={py_literal(writer.keys)})"
        )

    @dispatch(PostgresCdcConnector)
    def visit(self, connector: PostgresCdcConnector):
        options = connector.options
        self.buffer.modules.append("import os")
        self.buffer.requirements.append("psycopg2-binary")
        self.from_pandas(
            "gr.cdc_read("
            f"host={py_str(options.host)}, port={int(options.effective_port)}, "
            f"db={py_str(options.db)}, user={py_str(options.user)}, "
            f"password={py_secret(options.password)}, slot={py_str(options.slot)}, "
            f"publication={py_str(options.publication)}, "
            f"schema={py_str(options.schema_name)}, table={py_str(options.table_name)}, "
            f"create={py_literal(options.create)})",
            extra=CDC_COLUMNS,
        )

    # ── Magasins gérés non SQL (ADR 0120, 2026-11-14) : par Pandas sur le driver ──
    # Le module d'exécution parle REST (`requests`) ; Spark n'a pas de connecteur commun aux
    # quatre moteurs dans l'image spark-py. Volumes modestes, assumé comme SFTP et l'API REST.

    @dispatch(Neo4jReader)
    def visit(self, reader: Neo4jReader):
        self.pandas_route(reader)

    @dispatch(QdrantReader)
    def visit(self, reader: QdrantReader):
        self.pandas_route(reader)

    @dispatch(MilvusReader)
    def visit(self, reader: MilvusReader):
        self.pandas_route(reader)

    @dispatch(OpenSearchReader)
    def visit(self, reader: OpenSearchReader):
        self.pandas_route(reader)

    @dispatch(Neo4jWriter)
    def visit(self, writer: Neo4jWriter):
        self.pandas_route(writer)

    @dispatch(QdrantWriter)
    def visit(self, writer: QdrantWriter):
        self.pandas_route(writer)

    @dispatch(MilvusWriter)
    def visit(self, writer: MilvusWriter):
        self.pandas_route(writer)

    @dispatch(OpenSearchWriter)
    def visit(self, writer: OpenSearchWriter):
        self.pandas_route(writer)

    def load_model(self):
        self.buffer.modules.append(
            "from pyspark.ml.classification import RandomForestClassificationModel"
        )
        self.buffer.logic.append(
            f"{var('model', self.task.id)} = RandomForestClassificationModel"
            f".load({py_str(self.task.params.get_model_file_path())})"
        )

    def save_model(self):
        self.buffer.logic.append(
            f"{var('model', self.task.dependency[0])}"
            f".save({py_str(self.task.params.get_model_file_path())})"
        )

    @dispatch(PickleReader)
    def visit(self, reader: PickleReader):
        self.load_model()

    @dispatch(PickleWriter)
    def visit(self, reader: PickleWriter):
        self.save_model()

    @dispatch(JoblibReader)
    def visit(self, reader: JoblibReader):
        self.load_model()

    @dispatch(JoblibWriter)
    def visit(self, reader: JoblibWriter):
        self.save_model()
