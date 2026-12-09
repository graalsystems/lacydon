# SPDX-License-Identifier: Apache-2.0
import logging

from multipledispatch import dispatch  # type: ignore[import]

from etl.dag.codegen import (
    UnsafeValueError,
    py_literal,
    py_secret,
    py_str,
    sql_url_parts,
    var,
)
from etl.dag.schemas.params import (
    CsvReader,
    CsvWriter,
    ParquetReader,
    ParquetWriter,
    SQLDataReader,
    SQLDataWriter,
)
from etl.dag.visitors.abstract_visitor import AbstractVisitor
from etl.dag.visitors.enums import PandasTypes, dag_type
from etl.dag.visitors.languages.dask.buffer import Buffer
from etl.dag.visitors.utils import StringBuffer

logger = logging.getLogger(__name__)


def database_url_py(reader) -> str:
    """L'URL SQLAlchemy en EXPRESSION Python, par `URL.create` : le mot de passe (lu dans
    l'environnement, dette 34) n'est dans aucune chaîne d'URL — ni requête ni journal (revue du
    2026-10-02, point 6)."""
    scheme, host = sql_url_parts(reader.url)
    # SQLAlchemy 2.x choisit psycopg (v3) pour « postgresql » ; l'image python porte psycopg2-binary
    # (mesuré le 2026-10-02) : le pilote est nommé.
    driver = "postgresql+psycopg2" if scheme == "postgresql" else scheme
    return (
        "sa.engine.URL.create("
        f"drivername={py_str(driver)}, username={py_str(reader.user)}, "
        f"password={py_secret(reader.password)}, host={py_str(host)}, "
        f"port={int(reader.port)}, database={py_str(reader.db)})"
    )


class IOVisitor(AbstractVisitor):
    def __init__(self, task):
        self.buffer = Buffer()
        self.task = task

    def path(self) -> str:
        return py_str(self.task.params.get_file_path(protocol="abfs"))

    def storage_options(self) -> str:
        return self.task.params.connector.storage_options_py()

    @dispatch(ParquetWriter)  # type: ignore[no-redef]
    def visit(self, reader: ParquetWriter):
        self.buffer.logic.append(
            f"dd.to_{self.task.params.object.type.value}"
            f"({var('df', self.task.dependency[0])}, "
            f"{self.path()}, "
            f"write_index=False, "
            f"storage_options={self.storage_options()})"
        )

        self.buffer.modules.append("import dask.dataframe as dd")
        self.buffer.requirements.append("s3fs")

    @dispatch(CsvWriter)  # type: ignore[no-redef]
    def visit(self, reader: CsvWriter):
        buffer = StringBuffer()

        buffer.append(
            f"{var('df', self.task.dependency[0])}"
            f".to_{self.task.params.object.type.value}"
            f"({self.path()}"
        )

        if reader.delimiter:
            buffer.append(f", delimiter={py_str(reader.delimiter)}")

        if reader.separator:
            buffer.append(f", sep={py_str(reader.separator)}")

        if not reader.header:
            buffer.append(", header=False")

        if not reader.index:
            buffer.append(", index=False")

        buffer.append(f", single_file=True, storage_options={self.storage_options()})")

        self.buffer.logic.append(buffer.get())

        self.buffer.modules.append("import dask.dataframe as dd")
        self.buffer.requirements.append("s3fs")

    @dispatch(CsvReader)
    def visit(self, reader: CsvReader):
        buffer = StringBuffer()

        buffer.append(
            f"{var('df', self.task.id)} = "
            f"dd.read_{self.task.params.object.type.value}"
            f"({self.path()}, "
        )

        if reader.delimiter:
            buffer.append(f"delimiter={py_str(reader.delimiter)}, ")

        if reader.separator:
            buffer.append(f"sep={py_str(reader.separator)}, ")

        if reader.header:
            buffer.append("header=0, ")

        if self.task.params.structure:
            dtypes = {
                column["name"]: dag_type(
                    PandasTypes, column["type"], "un schéma de fichier Dask"
                ).name
                for column in self.task.params.structure
            }
            buffer.append(f"dtype={py_literal(dtypes)}, ")

        buffer.append(f"storage_options={self.storage_options()})")

        self.buffer.logic.append(buffer.get())

        self.buffer.modules.append("import dask.dataframe as dd")
        self.buffer.requirements.append("s3fs")

    @dispatch(ParquetReader)  # type: ignore[no-redef]
    def visit(self, reader: ParquetReader):
        self.buffer.logic.append(
            f"{var('df', self.task.id)} = "
            f"dd.read_{self.task.params.object.type.value}"
            f"({self.path()}, "
            f"storage_options={self.storage_options()})"
        )

        self.buffer.modules.append("import dask.dataframe as dd")
        self.buffer.requirements.append("s3fs")

    @dispatch(SQLDataReader)
    def visit(self, reader: SQLDataReader):
        # Revue du 2026-10-02 (11) : dask.read_sql_table / to_sql veulent une CHAÎNE d'URI, gardée
        # dans le graphe de tâches (sérialisée vers les workers, visible dans le tableau de bord) :
        # le mot de passe y reviendrait en clair. Refusé, comme Flink + Azure.
        raise UnsafeValueError(
            "connecteur SQL : non disponible en Dask dans cette version (le mot de passe "
            "serait recopié dans l'URI gardée par le graphe de tâches)"
        )
        self.buffer.logic.append(f"database_url = {database_url_py(reader)}")
        self.buffer.modules.append("import os")
        self.buffer.logic.append("engine = sa.create_engine(database_url)")
        self.buffer.logic.append(
            f"{var('df', self.task.id)} = dd.read_sql_table("
            f"table_name={py_str(reader.table)}, "
            f"con=engine.url.render_as_string(hide_password=False), "
            f'index_col="id"'
            f")"
        )

        self.buffer.modules.append("import dask.dataframe as dd")
        self.buffer.modules.append("import sqlalchemy as sa")
        self.buffer.requirements.append("sqlalchemy==1.4.45")
        self.buffer.requirements.append("psycopg2-binary")

    @dispatch(SQLDataWriter)
    def visit(self, reader: SQLDataWriter):
        # Revue du 2026-10-02 (11) : dask.read_sql_table / to_sql veulent une CHAÎNE d'URI, gardée
        # dans le graphe de tâches (sérialisée vers les workers, visible dans le tableau de bord) :
        # le mot de passe y reviendrait en clair. Refusé, comme Flink + Azure.
        raise UnsafeValueError(
            "connecteur SQL : non disponible en Dask dans cette version (le mot de passe "
            "serait recopié dans l'URI gardée par le graphe de tâches)"
        )
        self.buffer.logic.append(f"database_url = {database_url_py(reader)}")
        self.buffer.modules.append("import os")
        self.buffer.logic.append("engine = sa.create_engine(database_url)")
        self.buffer.logic.append(
            f"{var('df', self.task.dependency[0])}.to_sql("
            f"name={py_str(reader.table)}, "
            f"uri=engine.url.render_as_string(hide_password=False), "
            f'if_exists="replace"'
            f")"
        )

        self.buffer.modules.append("import dask.dataframe as dd")
        self.buffer.modules.append("import sqlalchemy as sa")
        self.buffer.requirements.append("sqlalchemy==1.4.45")
        self.buffer.requirements.append("psycopg2-binary")
