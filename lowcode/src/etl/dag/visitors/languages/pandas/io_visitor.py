# SPDX-License-Identifier: Apache-2.0
import logging

from multipledispatch import dispatch  # type: ignore[import]

from etl.dag import sql_dialects
from etl.dag.codegen import UnsafeValueError, py_literal, py_secret, py_str, var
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
from etl.dag.schemas.enums import ConnectorType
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
from etl.dag.visitors.enums import PandasTypes, dag_type
from etl.dag.visitors.languages.pandas.buffer import Buffer
from etl.dag.visitors.utils import StringBuffer

logger = logging.getLogger(__name__)


def database_url_py(reader) -> str:
    """The SQLAlchemy URL as a Python EXPRESSION, via `URL.create`: the password (read from the
    environment, debt 34) is in no URL string, neither in a query nor in a log (2026-10-02
    review, item 6). Oracle: `db` is the service name (`query={'service_name': …}`)."""
    dialect = sql_dialects.dialect(reader.url)
    if dialect.scheme == "oracle":
        database = f"database=None, query={{'service_name': {py_str(reader.db)}}}"
    else:
        database = f"database={py_str(reader.db)}"
    return (
        "sa.engine.URL.create("
        f"drivername={py_str(dialect.sqlalchemy)}, username={py_str(reader.user)}, "
        f"password={py_secret(reader.password)}, host={py_str(sql_dialects.host(reader.url))}, "
        f"port={sql_dialects.effective_port(reader)}, {database})"
    )


def create_engine_py(reader) -> str:
    """`sa.create_engine(...)`; `ssl_mode` → FIXED `connect_args` (runtime module)."""
    mode = sql_dialects.ssl_value(reader)
    if mode is None:
        return "engine = sa.create_engine(database_url)"
    scheme = sql_dialects.dialect(reader.url).scheme
    if scheme == "sqlserver" and mode != "disable":
        raise UnsafeValueError(
            "sqlserver SQL connector: ssl_mode 'require'/'verify' not available in "
            "Pandas in this version (python-tds requires pyOpenSSL, absent from the image); "
            "PySpark supports it"
        )
    address = ""
    if scheme == "oracle" and mode != "disable":
        address = (
            f", {py_str(sql_dialects.host(reader.url))}, "
            f"{sql_dialects.effective_port(reader)}, {py_str(reader.db)}"
        )
    return (
        "engine = sa.create_engine(database_url, "
        f"connect_args=gr.sql_connect_args({py_str(scheme)}, {py_str(mode)}{address}))"
    )


class IOVisitor(AbstractVisitor):
    """Visitor for Input/Output (IO) operations with the pandas visitor."""

    def __init__(self, task, frame: str = "df"):
        """Initialize IOVisitor.

        `frame`: prefix of the frame variables. PySpark reuses this visitor to read and
        write THROUGH PANDAS on the driver (SFTP, sas7bdat) with `frame="pdf"`.
        """
        self.buffer = Buffer()
        self.task = task
        self.frame = frame

    def frame_of(self, task_id) -> str:
        return var(self.frame, task_id)

    def runtime(self):
        self.buffer.modules.append(RUNTIME_IMPORT)

    def conform(self, extra=()):
        """With a `structure`: declared columns and types (tolerant conversion)."""
        structure = self.task.params.structure
        if not structure:
            return
        columns = list(structure) + [{"name": n, "type": t} for n, t in extra]
        out = self.frame_of(self.task.id)
        self.runtime()
        self.buffer.logic.append(f"{out} = gr.conform({out}, {py_literal(columns)})")

    def remote(self) -> bool:
        return self.task.params.connector.type in (
            ConnectorType.SFTP,
            ConnectorType.HDFS,
        )

    @dispatch(ParquetWriter)  # type: ignore[no-redef]
    def visit(self, reader: ParquetWriter):
        """Code for writing parquet files.

        Parameters
        ----------
        reader : ParquetWriter
            Task for writing parquet files.
        """
        if self.remote():
            # SFTP (pinned file system) and HDFS (WebHDFS): through fsspec.
            self.buffer.logic.append(
                f"{self.frame_of(self.task.dependency[0])}.to_parquet("
                f"{py_str(self.task.params.get_file_path(protocol='abfs'))}, index=False, "
                f"storage_options={self.task.params.connector.storage_options_py()})"
            )
            self.buffer.modules.append("import pandas as pd")
            self.buffer.requirements.append("pyarrow")
            return
        # connection to Azure Blob File System
        if self.task.params.connector.type == ConnectorType.AZURE:
            con_str = self.task.params.connector.options.connection_string_py()
            account_name = self.task.params.connector.options.storage_name
            self.buffer.logic.append(
                f"{var('fs', self.task.id)} = adlfs.AzureBlobFileSystem("
                f"account_name={py_str(account_name)}, "
                f"connection_string={con_str}"
                f")"
            )
            self.buffer.modules.append("import os")
            self.buffer.requirements.append("adlfs")
            self.buffer.modules.append("import adlfs")
        # connection to S3 File System
        elif self.task.params.connector.type == ConnectorType.S3:
            self.buffer.logic.append(
                self.task.params.connector.get_connector_filesystem(self.task.id)
            )
            self.buffer.requirements.append("s3fs")
            self.buffer.modules.append("import s3fs")
        else:
            # no filesystem
            self.buffer.logic.append(f"{var('fs', self.task.id)} = None")

        dependency = self.task.dependency[0]
        self.buffer.logic.append(
            f"{var('table', dependency)} = "
            f"pa.Table.from_pandas({self.frame_of(dependency)}, "
            f"preserve_index=False)"
        ).append(
            f"pq.write_table("
            f"table={var('table', dependency)}, "
            f"where={py_str(self.task.params.get_file_path(protocol='abfs'))}, "
            f"filesystem={var('fs', self.task.id)})"
        )

        self.buffer.modules.append("import pandas as pd")
        self.buffer.modules.append("import pyarrow as pa")
        self.buffer.modules.append("import pyarrow.parquet as pq")
        # pyarrow only: the code writes through pyarrow.parquet and never imports fastparquet.
        # Requiring it sent pip out to the network on every run (graal-run has none: ~400 s
        # lost, measured on dev on 2026-10-01).
        self.buffer.requirements.append("pyarrow")

    @dispatch(CsvWriter)  # type: ignore[no-redef]
    def visit(self, reader: CsvWriter):
        """Code for writing CSV files.

        Parameters
        ----------
        reader : CsvWriter
            Task for writing CSV files.
        """
        buffer = StringBuffer()

        buffer.append(
            f"{self.frame_of(self.task.dependency[0])}"
            f".to_{self.task.params.object.type.value}"
            f"({py_str(self.task.params.get_file_path(protocol='abfs'))}"
        )

        if reader.delimiter:
            buffer.append(f", delimiter={py_str(reader.delimiter)}")

        if reader.separator:
            buffer.append(f", sep={py_str(reader.separator)}")

        if not reader.header:
            buffer.append(", header=False")

        if not reader.index:
            buffer.append(", index=False")

        buffer.append(
            f", storage_options={self.task.params.connector.storage_options_py()})"
        )

        self.buffer.logic.append(buffer.get())
        self.buffer.modules.append("import pandas as pd")

    @dispatch(CsvReader)
    def visit(self, reader: CsvReader):
        """Code for reading CSV files.

        Parameters
        ----------
        reader : CsvReader
            Task for reading CSV files.
        """
        buffer = StringBuffer()

        buffer.append(
            f"{self.frame_of(self.task.id)} = "
            f"pd.read_{self.task.params.object.type.value}"
            f"({py_str(self.task.params.get_file_path(protocol='abfs'))}, "
        )

        if reader.delimiter:
            buffer.append(f"delimiter={py_str(reader.delimiter)}, ")

        if reader.separator:
            buffer.append(f"sep={py_str(reader.separator)}, ")

        if reader.header:
            buffer.append("header=0, ")

        if self.task.params.structure:
            structure = self.task.params.structure
            names = [col_dict["name"] for col_dict in structure]
            dtypes = {
                col_dict["name"]: dag_type(
                    PandasTypes, col_dict["type"], "a CSV file schema"
                ).name
                for col_dict in structure
            }

            buffer.append(f"names={py_literal(names)}, dtype={py_literal(dtypes)}, ")

        buffer.append(
            f"storage_options={self.task.params.connector.storage_options_py()})"
        )

        self.buffer.logic.append(buffer.get())

        self.buffer.modules.append("import pandas as pd")

    @dispatch(ParquetReader)  # type: ignore[no-redef]
    def visit(self, reader: ParquetReader):
        """Code for reading parquet files.

        Parameters
        ----------
        reader : ParquetReader
            Task for reading parquet files.
        """
        self.buffer.logic.append(
            f"{self.frame_of(self.task.id)} = "
            f"pd.read_{self.task.params.object.type.value}"
            f"({py_str(self.task.params.get_file_path(protocol='abfs'))}, "
            f"storage_options={self.task.params.connector.storage_options_py()})"
        )

        self.buffer.modules.append("import pandas as pd")
        self.buffer.requirements.append("s3fs")

    def sql_engine(self, reader):
        self.buffer.logic.append(f"database_url = {database_url_py(reader)}")
        self.buffer.logic.append(create_engine_py(reader))
        if sql_dialects.ssl_value(reader) is not None:
            self.runtime()
        self.buffer.modules.append("import os")
        self.buffer.modules.append("import pandas as pd")
        self.buffer.modules.append("import sqlalchemy as sa")
        self.buffer.requirements.append("sqlalchemy")
        for requirement in sql_dialects.dialect(reader.url).requirements:
            self.buffer.requirements.append(requirement)

    @dispatch(SQLDataReader)
    def visit(self, reader: SQLDataReader):
        """SQL read: `read_sql_table` (no more `index_col="id"`: a table without an `id`
        column broke), schema and table validated (SQL identifiers)."""
        self.sql_engine(reader)
        self.buffer.logic.append(
            f"with engine.begin() as conn:\n"
            f"\t{self.frame_of(self.task.id)} = pd.read_sql_table("
            f"{py_str(reader.table)}, conn, schema={py_literal(reader.schema_db)})"
        )
        self.conform()

    @dispatch(SQLDataWriter)
    def visit(self, reader: SQLDataWriter):
        """SQL write: `to_sql`, `overwrite` (replaces the table) or `append`, without index."""
        self.sql_engine(reader)
        if_exists = "append" if reader.mode.value == "append" else "replace"
        frame = self.frame_of(self.task.dependency[0])
        dtype = ""
        if sql_dialects.dialect(reader.url).scheme == "oracle":
            self.runtime()
            dtype = f", dtype=gr.sql_dtypes('oracle', {frame})"
        self.buffer.logic.append(
            f"{frame}.to_sql({py_str(reader.table)}, "
            f"engine, schema={py_literal(reader.schema_db)}, "
            f"if_exists={py_str(if_exists)}, index=False{dtype})"
        )

    # ── Lot L07 (2026-10-10) : sas7bdat, JSON, API REST, Iceberg, CDC ─────────

    @dispatch(Sas7bdatReader)
    def visit(self, reader: Sas7bdatReader):
        self.runtime()
        self.buffer.logic.append(
            f"{self.frame_of(self.task.id)} = gr.read_sas("
            f"{py_str(self.task.params.get_file_path(protocol='abfs'))}, "
            f"{self.task.params.connector.storage_options_py()}, "
            f"encoding={py_str(reader.encoding.value)})"
        )
        self.buffer.modules.append("import pandas as pd")
        self.buffer.requirements.append("fsspec")
        self.conform()

    @dispatch(JsonReader)
    def visit(self, reader: JsonReader):
        self.buffer.logic.append(
            f"{self.frame_of(self.task.id)} = pd.read_json("
            f"{py_str(self.task.params.get_file_path(protocol='abfs'))}, "
            f"lines={py_literal(reader.lines)}, "
            f"storage_options={self.task.params.connector.storage_options_py()})"
        )
        self.buffer.modules.append("import pandas as pd")
        self.conform()

    @dispatch(JsonWriter)
    def visit(self, writer: JsonWriter):
        self.buffer.logic.append(
            f"{self.frame_of(self.task.dependency[0])}.to_json("
            f"{py_str(self.task.params.get_file_path(protocol='abfs'))}, "
            f"orient='records', lines={py_literal(writer.lines)}, force_ascii=False, "
            f"storage_options={self.task.params.connector.storage_options_py()})"
        )
        self.buffer.modules.append("import pandas as pd")

    @dispatch(HttpObject)
    def visit(self, obj: HttpObject):
        self.runtime()
        self.buffer.logic.append(
            f"{self.frame_of(self.task.id)} = "
            f"pd.json_normalize({self.task.params.http_read_py()})"
        )
        self.buffer.modules.append("import os")
        self.buffer.modules.append("import pandas as pd")
        self.buffer.requirements.append("requests")
        self.conform()

    @dispatch(IcebergReader)
    def visit(self, reader: IcebergReader):
        self.runtime()
        self.buffer.logic.append(
            f"{self.frame_of(self.task.id)} = "
            f"gr.iceberg_read({self.task.params.table_py()})"
        )
        self.buffer.modules.append("import pandas as pd")
        self.buffer.requirements.append("pyiceberg")
        self.buffer.requirements.append("pyarrow")
        self.conform()

    @dispatch(IcebergWriter)
    def visit(self, writer: IcebergWriter):
        self.runtime()
        self.buffer.logic.append(
            f"gr.iceberg_write({self.frame_of(self.task.dependency[0])}, "
            f"{self.task.params.table_py()}, mode={py_str(writer.mode.value)}, "
            f"keys={py_literal(writer.keys)})"
        )
        self.buffer.requirements.append("pyiceberg")
        self.buffer.requirements.append("pyarrow")

    @dispatch(PostgresCdcConnector)
    def visit(self, connector: PostgresCdcConnector):
        options = connector.options
        self.runtime()
        self.buffer.logic.append(
            f"{self.frame_of(self.task.id)} = gr.cdc_read("
            f"host={py_str(options.host)}, port={int(options.effective_port)}, "
            f"db={py_str(options.db)}, user={py_str(options.user)}, "
            f"password={py_secret(options.password)}, slot={py_str(options.slot)}, "
            f"publication={py_str(options.publication)}, "
            f"schema={py_str(options.schema_name)}, table={py_str(options.table_name)}, "
            f"create={py_literal(options.create)})"
        )
        self.buffer.modules.append("import os")
        self.buffer.modules.append("import pandas as pd")
        self.buffer.requirements.append("psycopg2-binary")
        self.conform(extra=CDC_COLUMNS)

    # ── Non-SQL managed data stores (ADR 0120, 2026-11-14): REST via the runtime module ──

    def datastore_read(self):
        """`df = gr.<engine>_read(gr.connection(...), ...)` then the `structure` if given."""
        self.runtime()
        self.buffer.logic.append(
            f"{self.frame_of(self.task.id)} = {self.task.params.read_py()}"
        )
        self.buffer.modules.append("import pandas as pd")
        self.buffer.requirements.append("requests")
        self.conform()

    def datastore_write(self):
        self.runtime()
        self.buffer.logic.append(
            self.task.params.write_py(self.frame_of(self.task.dependency[0]))
        )
        self.buffer.requirements.append("requests")

    @dispatch(Neo4jReader)
    def visit(self, reader: Neo4jReader):
        self.datastore_read()

    @dispatch(QdrantReader)
    def visit(self, reader: QdrantReader):
        self.datastore_read()

    @dispatch(MilvusReader)
    def visit(self, reader: MilvusReader):
        self.datastore_read()

    @dispatch(OpenSearchReader)
    def visit(self, reader: OpenSearchReader):
        self.datastore_read()

    @dispatch(Neo4jWriter)
    def visit(self, writer: Neo4jWriter):
        self.datastore_write()

    @dispatch(QdrantWriter)
    def visit(self, writer: QdrantWriter):
        self.datastore_write()

    @dispatch(MilvusWriter)
    def visit(self, writer: MilvusWriter):
        self.datastore_write()

    @dispatch(OpenSearchWriter)
    def visit(self, writer: OpenSearchWriter):
        self.datastore_write()

    @dispatch(PickleReader)
    def visit(self, reader: PickleReader):
        """Code for reading Pickle models.

        Parameters
        ----------
        reader : PickleReader
            Task for reading Pickle models.
        """
        self.buffer.modules.append("import s3fs")
        self.buffer.modules.append("import pickle")

        self.buffer.logic.append(self.task.params.get_filesystem(self.task.id))

        self.buffer.logic.append(
            f"{var('model', self.task.id)} = pickle.load({var('fs', self.task.id)}"
            f".open({py_str(self.task.params.get_model_file_path())}, 'rb'))"
        )

    @dispatch(PickleWriter)
    def visit(self, reader: PickleWriter):
        """Code for writing Pickle models.

        Parameters
        ----------
        reader : PickleWriter
            Task for writing Pickle models.
        """
        self.buffer.modules.append("import s3fs")
        self.buffer.modules.append("import pickle")

        self.buffer.logic.append(self.task.params.get_filesystem(self.task.id))

        self.buffer.logic.append(
            f"pickle.dump({var('model', self.task.dependency[0])}, {var('fs', self.task.id)}"
            f".open({py_str(self.task.params.get_model_file_path())}, 'wb'))"
        )

    @dispatch(JoblibReader)
    def visit(self, reader: JoblibReader):
        """Code for reading Joblib models.

        Parameters
        ----------
        reader : JoblibReader
            Task for reading Joblib models.
        """
        self.buffer.modules.append("import s3fs")
        self.buffer.modules.append("import joblib")

        self.buffer.logic.append(self.task.params.get_filesystem(self.task.id))

        self.buffer.logic.append(
            f"{var('model', self.task.id)} = joblib.load({var('fs', self.task.id)}"
            f".open({py_str(self.task.params.get_model_file_path())}, 'rb'))"
        )

    @dispatch(JoblibWriter)
    def visit(self, reader: JoblibWriter):
        """Code for writing Joblib models.

        Parameters
        ----------
        reader : JoblibWriter
            Task for writing Joblib models.
        """
        self.buffer.modules.append("import s3fs")
        self.buffer.modules.append("import joblib")

        self.buffer.logic.append(self.task.params.get_filesystem(self.task.id))

        self.buffer.logic.append(
            f"joblib.dump({var('model', self.task.dependency[0])}, {var('fs', self.task.id)}"
            f".open({py_str(self.task.params.get_model_file_path())}, 'wb'))"
        )
