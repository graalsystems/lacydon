# SPDX-License-Identifier: Apache-2.0
import logging

from multipledispatch import dispatch  # type: ignore[import]

from etl.dag import sql_dialects
from etl.dag.codegen import java_args, java_secret, java_str, sql_quote, var
from etl.dag.schemas.params import (
    CsvReader,
    CsvWriter,
    ParquetReader,
    ParquetWriter,
    SQLDataReader,
    SQLDataWriter,
)
from etl.dag.visitors.abstract_visitor import AbstractVisitor
from etl.dag.visitors.enums import SparkTypes, SQLTypes, dag_type
from etl.dag.visitors.languages.java.buffer import Buffer
from etl.dag.visitors.utils import StringBuffer

logger = logging.getLogger(__name__)


def database_url(reader) -> str:
    """URL JDBC (PostgreSQL seulement en Java Spark, lot L07) : une seule chaîne, émise par
    `java_str`. `ssl_mode` devient le paramètre `sslmode` de pgjdbc, valeur FIXE."""
    sql_dialects.check_language(reader, "Java Spark")
    url = sql_dialects.jdbc_url(reader)
    properties = sql_dialects.jdbc_properties(reader)
    if "sslmode" in properties:
        url += "?sslmode=" + properties["sslmode"]
    return url


def dbtable(reader) -> str:
    """`schema.table` ou `table` : identifiants validés par le modèle."""
    return sql_dialects.qualified_table(reader)


class IOVisitor(AbstractVisitor):
    """IO visitor.

    Chemins, séparateurs, noms de colonne, URL et identifiants de connexion passent
    tous par `java_str` (C2 b, revue du 2026-09-27).
    """

    def __init__(self, task):
        self.buffer = Buffer(pom=StringBuffer())
        self.task = task

    def path(self) -> str:
        return java_str(self.task.params.get_file_path(protocol="wasbs"))

    def struct_schema(self):
        """`StructType CustomSchema_<id> = DataTypes.createStructType(...)`."""
        buffer = StringBuffer()

        buffer.append(
            f"StructType {var('CustomSchema', self.task.id)} = "
            "DataTypes.createStructType( new StructField[] {"
        )

        for column in self.task.params.structure:
            buffer.append(
                f"DataTypes.createStructField({java_str(column['name'])}, "
                f"DataTypes.{dag_type(SparkTypes, column['type'], 'Java Spark').name}, true), "
            )

        buffer.append("});")

        self.buffer.logic.append(buffer.get())
        self.buffer.modules.append(
            "import org.apache.spark.sql.types.DataTypes;"
        ).append("import org.apache.spark.sql.types.StructType;").append(
            "import org.apache.spark.sql.types.StructField;"
        )

    @dispatch(ParquetWriter)  # type: ignore[no-redef]
    def visit(self, reader: ParquetWriter):
        """Parquet writer"""
        buffer = StringBuffer()

        buffer.append(
            f"{var('df', self.task.dependency[0])}.write()"
            f".format({java_str(reader.type.value)})"
        )

        if reader.mode:
            # Chaîne Java et `.value` : `.mode('SaveMode.OVERWRITE')` ne compilait pas.
            buffer.append(f".mode({java_str(reader.mode.value)})")

        if reader.partition_by:
            buffer.append(f".partitionBy({java_args(reader.partition_by)})")

        buffer.append(f".save({self.path()});")

        self.buffer.logic.append(buffer.get())

        self.buffer.modules.append("import org.apache.spark.sql.SparkSession;")

    @dispatch(CsvWriter)  # type: ignore[no-redef]
    def visit(self, reader: CsvWriter):
        buffer = StringBuffer()

        buffer.append(
            f"{var('df', self.task.dependency[0])}.write()"
            f".format({java_str(reader.type.value)})"
        )

        if reader.separator:
            buffer.append(f'.option("sep", {java_str(reader.separator)})')

        if reader.header:
            buffer.append('.option("header", true)')

        if reader.delimiter:
            buffer.append(f'.option("delimiter", {java_str(reader.delimiter)})')

        buffer.append(f".save({self.path()});")

        self.buffer.logic.append(buffer.get())

        self.buffer.modules.append("import org.apache.spark.sql.SparkSession;")

    @dispatch(CsvReader)
    def visit(self, reader: CsvReader):
        if self.task.params.structure:
            self.struct_schema()

        buffer = StringBuffer()

        buffer.append(
            f"Dataset<Row> {var('df', self.task.id)} = spark.read()"
            f".format({java_str(reader.type.value)})"
        )

        if reader.separator:
            buffer.append(f'.option("sep", {java_str(reader.separator)})')

        if reader.header:
            buffer.append('.option("header", true)')

        if reader.delimiter:
            buffer.append(f'.option("delimiter", {java_str(reader.delimiter)})')

        if self.task.params.structure:
            buffer.append(f".schema({var('CustomSchema', self.task.id)})")

        buffer.append(f".load({self.path()});")

        self.buffer.logic.append(buffer.get())

        self.buffer.modules.append("import org.apache.spark.sql.Row;").append(
            "import org.apache.spark.sql.Dataset;"
        )

    @dispatch(ParquetReader)  # type: ignore[no-redef]
    def visit(self, reader: ParquetReader):
        if self.task.params.structure:
            self.struct_schema()

        buffer = StringBuffer()

        buffer.append(
            f"Dataset<Row> {var('df', self.task.id)} = spark.read()"
            f".format({java_str(reader.type.value)})"
        )

        if self.task.params.structure:
            buffer.append(f".schema({var('CustomSchema', self.task.id)})")

        buffer.append(f".load({self.path()});")

        self.buffer.logic.append(buffer.get())

        self.buffer.modules.append("import org.apache.spark.sql.Row;").append(
            "import org.apache.spark.sql.Dataset;"
        )

    @dispatch(SQLDataReader)
    def visit(self, reader: SQLDataReader):
        if self.task.params.structure:
            # Option `customSchema` : un DDL Spark. Chaque nom de colonne y est
            # quoté par backticks, puis le DDL entier est un littéral Java.
            schema = ", ".join(
                f"{sql_quote(column['name'])} {dag_type(SQLTypes, column['type'], 'un schéma JDBC').spark_ddl}"
                for column in self.task.params.structure
            )
            self.buffer.logic.append(
                f"String {var('CustomSchema', self.task.id)} = {java_str(schema)};"
            )

        buffer = StringBuffer()
        url = var("url_recomposed", self.task.id)

        buffer.append(f"String {url} = {java_str(database_url(reader))};\n")
        buffer.append(
            f"\t\tDataset<Row> {var('df', self.task.id)} = spark.read()"
            f".format({java_str(reader.type.value)})"
            f'.option("url", {url})'
            f'.option("dbtable", {java_str(dbtable(reader))})'
            f'.option("user", {java_str(reader.user)})'
            f'.option("password", {java_secret(reader.password)})'
        )

        if self.task.params.structure:
            buffer.append(
                f'.option("customSchema", {var("CustomSchema", self.task.id)})'
            )
        buffer.append(".load();")

        self.buffer.logic.append(buffer.get())
        df = var("df", self.task.id)
        self.buffer.logic.append(f'{df} = {df}.drop("id");')
        self.buffer.modules.append("import org.apache.spark.sql.Row;").append(
            "import org.apache.spark.sql.Dataset;"
        ).append("import org.apache.spark.sql.SparkSession;")

    @dispatch(SQLDataWriter)
    def visit(self, reader: SQLDataWriter):
        buffer = StringBuffer()
        url = var("url_recomposed", self.task.id)

        buffer.append(f"String {url} = {java_str(database_url(reader))};\n")
        buffer.append(
            f"\t\t{var('df', self.task.dependency[0])}.write()"
            f".format({java_str(reader.type.value)})"
            f'.option("url", {url})'
            f'.option("dbtable", {java_str(dbtable(reader))})'
            f'.option("user", {java_str(reader.user)})'
            f'.option("password", {java_secret(reader.password)})'
            f".mode({java_str(reader.mode.value)}).save();"
        )

        self.buffer.logic.append(buffer.get())
        self.buffer.modules.append("import org.apache.spark.sql.Row;").append(
            "import org.apache.spark.sql.Dataset;"
        )
