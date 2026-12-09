# SPDX-License-Identifier: Apache-2.0
import logging

from multipledispatch import dispatch  # type: ignore[import]

from etl.dag import sql_dialects
from etl.dag.codegen import java_secret, java_str, var
from etl.dag.schemas.params import (
    CsvReader,
    CsvWriter,
    ParquetReader,
    ParquetWriter,
    SQLDataReader,
    SQLDataWriter,
)
from etl.dag.visitors.abstract_visitor import AbstractVisitor
from etl.dag.visitors.enums import FlinkTypes, Separator, dag_type
from etl.dag.visitors.languages.flink.buffer import Buffer
from etl.dag.visitors.utils import StringBuffer

logger = logging.getLogger(__name__)


def database_url(reader) -> str:
    """URL JDBC (PostgreSQL seulement en Flink, lot L07) : une seule chaîne, émise par
    `java_str`. `ssl_mode` devient le paramètre `sslmode` de pgjdbc, valeur FIXE."""
    sql_dialects.check_language(reader, "Flink")
    url = sql_dialects.jdbc_url(reader)
    properties = sql_dialects.jdbc_properties(reader)
    if "sslmode" in properties:
        url += "?sslmode=" + properties["sslmode"]
    return url


def dbtable(reader) -> str:
    """`schema.table` ou `table` : identifiants validés par le modèle."""
    return sql_dialects.qualified_table(reader)


class IOVisitor(AbstractVisitor):
    def __init__(self, task):
        self.buffer = Buffer(pom=StringBuffer())
        self.task = task

    @dispatch(CsvWriter)  # type: ignore[no-redef]
    def visit(self, writer: CsvWriter):
        buffer = StringBuffer(separator=Separator.CARRIAGE_DOUBLE_TAB)

        buffer.append("tEnv.createTemporaryTable(").append(
            f"\t{java_str(var('table', self.task.id))},"
        ).append("\tTableDescriptor")

        buffer2 = StringBuffer(separator=Separator.CARRIAGE_DOUBLE_TAB)

        buffer2.append('.forConnector("filesystem")').append(
            f".schema({var('table', self.task.dependency[0])}.getSchema().toSchema())"
        ).append(
            f'.option("path", {java_str(self.task.params.get_file_path(protocol="wasbs"))})'
        ).append('.option("csv.disable-quote-character", "true")').append(
            '.format(FormatDescriptor.forFormat("csv")'
        )

        if writer.delimiter:
            buffer2.append(f'.option("field-delimiter", {java_str(writer.delimiter)})')
        else:
            buffer2.append('.option("field-delimiter", ",")')

        buffer2.append(".build())").append(".build());")

        buffer.append(buffer2.get()).append(
            f"{var('table', self.task.dependency[0])}"
            f".insertInto({java_str(var('table', self.task.id))}).execute().await();"
        )

        self.buffer.logic.append(buffer.get())

        self.buffer.pom.append(
            """
                        <dependency>
                            <groupId>org.apache.flink</groupId>
                            <artifactId>flink-csv</artifactId>
                            <version>${flink.version}</version>
                            <scope>provided</scope>
                        </dependency>"""
        )

    @dispatch(CsvReader)
    def visit(self, reader: CsvReader):
        main_buffer = StringBuffer(separator=Separator.CARRIAGE_DOUBLE_TAB)

        buffer2 = StringBuffer(separator=Separator.CARRIAGE_DOUBLE_TAB)

        schema_buffer = StringBuffer(separator=Separator.CARRIAGE_DOUBLE_TAB)

        if self.task.params.structure:
            schema_buffer.append(
                f"final Schema {var('schema', self.task.id)} = Schema.newBuilder()"
            )

            for column in self.task.params.structure:
                schema_buffer.append(
                    f".column({java_str(column['name'])}, "
                    f"DataTypes.{dag_type(FlinkTypes, column['type'], 'Flink').name}())"
                )

            schema_buffer.append(".build();")
        else:
            raise Exception("No schema provided")

        buffer2.append('.forConnector("filesystem")').append(
            f".schema({var('schema', self.task.id)})"
        ).append(
            f'.option("path", {java_str(self.task.params.get_file_path(protocol="wasbs"))})'
        ).append('.format(FormatDescriptor.forFormat("csv")')

        if reader.delimiter:
            buffer2.append(f'.option("field-delimiter", {java_str(reader.delimiter)})')
        else:
            buffer2.append('.option("field-delimiter", ",")')

        # `null-literal` vide : un champ vide est un null, comme pour Spark et pandas.
        # Sans lui, une colonne texte vide restait "" et `fill_null` ne la voyait pas
        # (constaté le 2026-09-28 en exécutant le code Flink généré).
        buffer2.append('.option("ignore-parse-errors", "true")').append(
            '.option("null-literal", "")'
        ).append(".build())").append(".build());")

        main_buffer.append(schema_buffer.get()).append(
            "tEnv.createTemporaryTable("
        ).append(f"\t{java_str(var('table', self.task.id))},").append(
            "\tTableDescriptor"
        ).append(buffer2.get()).append(
            f"Table {var('table', self.task.id)} = "
            f"tEnv.from({java_str(var('table', self.task.id))})"
            f"{'.offset(1)' if reader.header else ''}"
            ";"
        )

        self.buffer.logic.append(main_buffer.get())

        self.buffer.modules.append("import java.util.function.Function;").append(
            "import java.io.File;"
        )

        self.buffer.pom.append(
            """
                        <dependency>
                            <groupId>org.apache.flink</groupId>
                            <artifactId>flink-csv</artifactId>
                            <version>${flink.version}</version>
                            <scope>provided</scope>
                        </dependency>"""
        )

    @dispatch(ParquetWriter)  # type: ignore[no-redef]
    def visit(self, writer: ParquetWriter):
        buffer = StringBuffer(separator=Separator.CARRIAGE_DOUBLE_TAB)

        buffer.append("tEnv.createTemporaryTable(").append(
            f"\t{java_str(var('table', self.task.id))},"
        ).append("\tTableDescriptor")

        buffer2 = StringBuffer(separator=Separator.CARRIAGE_DOUBLE_TAB)

        buffer2.append('.forConnector("filesystem")').append(
            f".schema({var('table', self.task.dependency[0])}.getSchema().toSchema())"
        ).append(
            f'.option("path", {java_str(self.task.params.get_file_path(protocol="wasbs"))})'
        ).append('.format(FormatDescriptor.forFormat("parquet").build())').append(
            ".build());"
        )

        buffer.append(buffer2.get()).append(
            f"{var('table', self.task.dependency[0])}"
            f".insertInto({java_str(var('table', self.task.id))}).execute().await();"
        )

        self.buffer.logic.append(buffer.get())

        self.buffer.pom.append(
            """
                        <dependency>
                            <groupId>org.apache.flink</groupId>
                            <artifactId>flink-parquet</artifactId>
                            <version>${flink.version}</version>
                            <scope>provided</scope>
                        </dependency>"""
        )

    @dispatch(ParquetReader)  # type: ignore[no-redef]
    def visit(self, reader: ParquetReader):
        main_buffer = StringBuffer(separator=Separator.CARRIAGE_DOUBLE_TAB)

        buffer2 = StringBuffer(separator=Separator.CARRIAGE_DOUBLE_TAB)

        schema_buffer = StringBuffer(separator=Separator.CARRIAGE_DOUBLE_TAB)

        if self.task.params.structure:
            schema_buffer.append(
                f"final Schema {var('schema', self.task.id)} = Schema.newBuilder()"
            )

            # `structure` est une LISTE de {"name": ..., "type": ...} (schéma
            # `ReadFileParams.structure`), pas un dict : `.items()` levait
            # systématiquement AttributeError et rendait un 400 sur tout export
            # Flink d'une lecture parquet. Les deux autres boucles de ce fichier
            # (CSV l.82, JDBC l.237) avaient déjà la bonne forme.
            for column in self.task.params.structure:
                schema_buffer.append(
                    f".column({java_str(column['name'])}, "
                    f"DataTypes.{dag_type(FlinkTypes, column['type'], 'Flink').name}())"
                )

            schema_buffer.append(".build();")
        else:
            raise Exception("No schema provided")

        buffer2.append('.forConnector("filesystem")').append(
            f".schema({var('schema', self.task.id)})"
        ).append(
            f'.option("path", {java_str(self.task.params.get_file_path(protocol="wasbs"))})'
        ).append('.format(FormatDescriptor.forFormat("parquet").build())').append(
            ".build());"
        )

        main_buffer.append(schema_buffer.get()).append(
            "tEnv.createTemporaryTable("
        ).append(f"\t{java_str(var('table', self.task.id))},").append(
            "\tTableDescriptor"
        ).append(buffer2.get()).append(
            f"Table {var('table', self.task.id)} = "
            f"tEnv.from({java_str(var('table', self.task.id))})"
            ";"
        )

        self.buffer.logic.append(main_buffer.get())

        self.buffer.modules.append("import java.util.function.Function;").append(
            "import java.io.File;"
        )

        self.buffer.pom.append(
            """
                        <dependency>
                            <groupId>org.apache.flink</groupId>
                            <artifactId>flink-parquet</artifactId>
                            <version>${flink.version}</version>
                            <scope>provided</scope>
                        </dependency>"""
        )

    @dispatch(SQLDataReader)
    def visit(self, reader: SQLDataReader):
        main_buffer = StringBuffer(separator=Separator.CARRIAGE_DOUBLE_TAB)
        buffer2 = StringBuffer(separator=Separator.CARRIAGE_QUAD_TAB)
        schema_buffer = StringBuffer(separator=Separator.CARRIAGE_DOUBLE_TAB)

        if self.task.params.structure:
            schema_buffer.append(
                f"final Schema {var('schema', self.task.id)} = Schema.newBuilder()"
            )

            for column in self.task.params.structure:
                schema_buffer.append(
                    f".column({java_str(column['name'])}, "
                    f"DataTypes.{dag_type(FlinkTypes, column['type'], 'Flink').name}())"
                )

            schema_buffer.append(".build();")
        else:
            raise Exception("No schema provided")

        buffer2.append("\tTableDescriptor").append('.forConnector("jdbc")').append(
            f".schema({var('schema', self.task.id)})"
        ).append(f'.option("url", {java_str(database_url(reader))})').append(
            f'.option("table-name", {java_str(dbtable(reader))})'
        ).append(f'.option("username", {java_str(reader.user)})').append(
            f'.option("password", {java_secret(reader.password)})'
        ).append(".build()")

        main_buffer.append(schema_buffer.get()).append(
            "tEnv.createTemporaryTable("
        ).append(f"\t{java_str(var('table', self.task.id))},").append(
            buffer2.get()
        ).append("\t);").append(
            f"Table {var('table', self.task.id)} = "
            f"tEnv.from({java_str(var('table', self.task.id))})"
            '.dropColumns($("id"));'
        )

        self.buffer.logic.append(main_buffer.get())

        self.buffer.pom.append(
            """
                        <dependency>
                            <groupId>org.apache.flink</groupId>
                            <artifactId>flink-connector-jdbc</artifactId>
                            <version>${jdbc.version}</version>
                            <scope>provided</scope>
                        </dependency>
                        <!-- https://mvnrepository.com/artifact/org.postgresql/postgresql -->
                        <dependency>
                          <groupId>org.postgresql</groupId>
                          <artifactId>postgresql</artifactId>
                          <version>${postgresql.version}</version>
                          <scope>provided</scope>
                        </dependency>"""
        )

    @dispatch(SQLDataWriter)
    def visit(self, writer: SQLDataWriter):
        main_buffer = StringBuffer(separator=Separator.CARRIAGE_DOUBLE_TAB)
        buffer_descriptor = StringBuffer(separator=Separator.CARRIAGE_QUAD_TAB)

        buffer_descriptor.append("\tTableDescriptor").append(
            '.forConnector("jdbc")'
        ).append(
            f".schema({var('table', self.task.dependency[0])}.getSchema().toSchema())"
        ).append(f'.option("url", {java_str(database_url(writer))})').append(
            f'.option("table-name", {java_str(dbtable(writer))})'
        ).append(f'.option("username", {java_str(writer.user)})').append(
            f'.option("password", {java_secret(writer.password)})'
        ).append(".build()")

        main_buffer.append("tEnv.createTable(").append(
            f"\t{java_str(var('table', self.task.id))},"
        ).append(buffer_descriptor.get()).append("\t);").append(
            f"{var('table', self.task.dependency[0])}"
            f".insertInto({java_str(var('table', self.task.id))}).execute().await();"
        )

        self.buffer.logic.append(main_buffer.get())

        self.buffer.pom.append(
            """
                        <dependency>
                            <groupId>org.apache.flink</groupId>
                            <artifactId>flink-connector-jdbc</artifactId>
                            <version>${jdbc.version}</version>
                            <scope>provided</scope>
                        </dependency>
                        <!-- https://mvnrepository.com/artifact/org.postgresql/postgresql -->
                        <dependency>
                          <groupId>org.postgresql</groupId>
                          <artifactId>postgresql</artifactId>
                          <version>${postgresql.version}</version>
                          <scope>provided</scope>
                        </dependency>"""
        )
