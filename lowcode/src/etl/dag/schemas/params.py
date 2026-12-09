# SPDX-License-Identifier: Apache-2.0
from typing import Dict, List, Literal, Optional, Union

import pandas as pd
import pyarrow as pa
import pyarrow.parquet as pq
from pydantic import (
    BaseModel,
    ConfigDict,
    Field,
    StrictBool,
    field_validator,
    model_validator,
)

from etl.dag.codegen import (
    UnsafeValueError,
    check_port,
    check_remote_path,
    check_secret_ref,
    check_sql_db,
    check_sql_identifier,
    check_sql_url,
)
from etl.dag.schemas.connectors import (
    AzureConnector,
    DBConnector,
    HdfsConnector,
    LocalConnector,
    S3Connector,
    SftpConnector,
    SQLConnector,
)
from etl.dag.schemas.enums import (
    AggregationType,
    DBConnectionType,
    FileType,
    LoadType,
    ObjectType,
    SasEncoding,
    SaveMode,
    SaveType,
    SslMode,
)
from etl.dag.visitors.interfaces import IntVisited, IntVisitor


class Params(BaseModel):
    pass


class DropParams(Params):
    columns: List[str] = Field(
        description="List of columns to drop.",
        title="Columns to drop.",
    )


class PrintParams(Params):
    number_of_lines: Optional[int] = Field(
        default=None,
        description="Number of lines to show.",
        title="Number of lines to show.",
    )


class JoinParams(Params):
    columns: List[Dict[str, str]] = Field(
        description="""List of dictionaries where the 'left' key represents the
        name of the column in the left DataFrame and the 'right' key represents
        the name of the column to join with the right DataFrame.""",
        title="Columns for join task.",
    )
    join_type: str = Field(
        description="Join two tables (left, right, inner, outer)",
        title="Type of join",
    )


class OrderParams(Params):
    columns: List[Dict[str, str]] = Field(
        description="""List of dictionary. For each element the 'name'
        corresponds to the columns to order and
        the 'direction' the direction for sorting (asc or desc).""",
        title="Option to order a dataset",
    )

    @field_validator("columns")
    @classmethod
    def check_columns(cls, columns: List[Dict[str, str]]) -> List[Dict[str, str]]:
        """`direction` devient un nom de méthode (`col("x").asc()`) : asc ou desc, rien d'autre."""
        for column in columns:
            if "name" not in column:
                raise UnsafeValueError("tri : chaque colonne doit porter un « name »")
            if column.get("direction") not in ("asc", "desc"):
                raise UnsafeValueError(
                    f"tri : direction {column.get('direction')!r} refusée pour la "
                    f"colonne {column['name']!r}, attendu « asc » ou « desc »"
                )
        return columns


class RenameParams(Params):
    old_name: str = Field(
        description="Name of the column to rename.",
        title="Old column name",
    )
    new_name: str = Field(
        description="Replacement name for the column.",
        title="New column name",
    )


class SumParams(BaseModel):
    type: Literal[AggregationType.SUM] = Field(
        default=AggregationType.SUM,
        description="Sum aggregation.",
        title="Aggregation type",
    )
    columns: List[str] = Field(
        description="Columns to sum.",
        title="Sum column(s)",
    )


class MinParams(BaseModel):
    type: Literal[AggregationType.MIN] = Field(
        default=AggregationType.MIN,
        description="Minimum aggregation.",
        title="Aggregation type",
    )
    columns: List[str] = Field(
        description="Column(s) to compute the minimum.",
        title="Minimum column(s)",
    )


class MaxParams(BaseModel):
    type: Literal[AggregationType.MAX] = Field(
        default=AggregationType.MAX,
        description="Maximum aggregation.",
        title="Aggregation type",
    )
    columns: List[str] = Field(
        description="Column(s) to compute the maximum.",
        title="Maximum column(s)",
    )


class MeanParams(BaseModel):
    type: Literal[AggregationType.MEAN] = Field(
        default=AggregationType.MEAN,
        description="Mean aggregation.",
        title="Aggregation type",
    )
    columns: List[str] = Field(
        description="Column(s) to compute the mean.",
        title="Mean column(s)",
    )


class CountParams(BaseModel):
    type: Literal[AggregationType.COUNT] = Field(
        default=AggregationType.COUNT,
        description="Count aggregation.",
        title="Aggregation type",
    )
    columns: List[str] = Field(
        description="Column(s) to count.",
        title="Count column(s)",
    )


class AggParams(BaseModel):
    group_columns: List[str] = Field(
        description="Column(s) to use to group the dataset.",
        title="Group by columns",
    )
    aggregations: List[
        Union[SumParams, MinParams, MaxParams, MeanParams, CountParams]
    ] = Field(
        description="List of aggregations to compute.",
        title="Aggregations",
    )

    def accept(self, visitor: IntVisitor):
        """Visit an aggregation task using a specified visitor.

        Parameters
        ----------
        visitor : IntVisitor
            Visitor used for the given task.

        Returns
        -------
        str
            Returns the code corresponding to the task.
        """
        visitor.visit(self)


class CsvWriter(BaseModel):
    separator: Optional[str] = Field(
        default=None,
        description="Delimiter to use between columns.",
        title="Column separator",
    )
    header: Optional[bool] = Field(
        default=None,
        description="Is the first row the header?",
        title="Header",
    )
    delimiter: Optional[str] = Field(
        default=None,
        description="Alias for separator.",
        title="Delimiter",
    )
    compression: Optional[str] = Field(
        default=None,
        description="Type of on-the-fly decompression to use.",
        title="Type of file compression.",
    )
    index: Optional[bool] = Field(
        default=None,
        description="Is the first column an index?",
        title="Row index",
    )
    path: str = Field(description="Path to CSV file.", title="File path")
    type: Literal[FileType.CSV] = Field(
        default=FileType.CSV,
        description="Define file type for CSV.",
        title="File type",
    )


class CsvReader(BaseModel):
    path: str = Field(
        description="Path to CSV file.",
        title="File path",
    )
    separator: Optional[str] = Field(
        default=None,
        description="Delimiter to use between columns.",
        title="Column separator",
    )
    header: Optional[bool] = Field(
        default=None,
        description="Is the first row the header?",
        title="Header",
    )
    delimiter: Optional[str] = Field(
        default=None,
        description="Alias for separator.",
        title="Delimiter",
    )
    type: Literal[FileType.CSV] = Field(
        default=FileType.CSV,
        description="Define file type for CSV.",
        title="File type",
    )

    def discover_schema(self, path, connector):
        """Get the DataSet of the specified File"""

        if self.header:
            header = 0

        df = pd.read_csv(
            path,
            sep=self.separator,
            header=header,
            nrows=5,
            storage_options=connector.to_dict(),
        )

        schema = pa.Schema.from_pandas(df)

        return schema


class ParquetReader(BaseModel):
    type: Literal[FileType.PARQUET] = Field(
        default=FileType.PARQUET,
        description="Define file type for PARQUET.",
        title="File type",
    )
    path: str = Field(
        description="Path to PARQUET file.",
        title="File path",
    )

    def discover_schema(self, path, connector):
        """Get the DataSet of the specified File"""

        schema = pq.read_schema(path, filesystem=connector.get_filesystem())

        return schema


class ParquetWriter(BaseModel):
    partition_by: Optional[List[str]] = Field(
        default=None,
        description="How to partition the dataset.",
        title="Column partitioning",
    )
    mode: Optional[SaveMode] = Field(
        default=None,
        description="How to write the file (append, overwrite)",
        title="Write mode",
    )
    compression: Optional[str] = Field(
        default=None,
        description="Type of on-the-fly compression to use.",
        title="Type of file compression.",
    )
    type: Literal[FileType.PARQUET] = Field(
        default=FileType.PARQUET,
        description="Define file type for PARQUET.",
        title="File type",
    )
    path: str = Field(
        description="Path to PARQUET file.",
        title="File path",
    )


class SQLDataObject(BaseModel):
    """Source ou destination SQL (cinq SGBD depuis le lot L07, 2026-10-10).

    `url` a une forme FERMÉE `<postgresql|mysql|mariadb|sqlserver|oracle>://<hôte>` (le secret est
    lié à cet hôte par graal-api) ; `port` absent ⇒ défaut du SGBD ; `schema_db` absent ⇒ aucun
    qualificatif (schéma par défaut de la session) ; pour `oracle`, `db` est le NOM DE SERVICE.
    """

    url: str = Field(
        description="`<postgresql|mysql|mariadb|sqlserver|oracle>://<host>` only.",
        title="SQL server URL",
    )
    port: Optional[str] = Field(
        default=None,
        description="Port of the SQL server (default: 5432, 3306, 3306, 1433, 1521).",
        title="SQL server port",
    )
    db: str = Field(
        description="Name of the database (Oracle: the service name).",
        title="Database",
    )
    schema_db: Optional[str] = Field(
        default=None,
        description="Schema qualifying the table (absent: the session's default schema).",
        title="Logical structure of the database",
    )
    table: str = Field(
        description="Name of the table in the database.",
        title="Table name",
    )
    user: str = Field(
        description="Username to connect to the SQL server.",
        title="Username",
    )
    password: str = Field(
        description=(
            "Reference '${secret:<id>}' to a platform secret holding the password: "
            "never a literal (dette 34)."
        ),
        title="Password",
    )
    ssl_mode: Optional[SslMode] = Field(
        default=None,
        description="TLS: disable | require | verify (absent: the driver's default).",
        title="TLS mode",
    )
    type: Literal[DBConnectionType.JDBC] = Field(
        default=DBConnectionType.JDBC,
        description="Type of database connection",
        title="Database connection type",
    )

    @field_validator("url")
    @classmethod
    def url_is_scheme_and_host(cls, value: str) -> str:
        # Revue du 2026-10-02 (point 2) : le secret est lié à cet hôte ; rien d'autre dans l'URL.
        return check_sql_url(value)

    @field_validator("db")
    @classmethod
    def db_is_a_name(cls, value: str) -> str:
        return check_sql_db(value)

    @field_validator("password")
    @classmethod
    def password_is_a_reference(cls, value: str) -> str:
        # Le message ne cite JAMAIS la valeur reçue : c'est peut-être un vrai mot de passe.
        return check_secret_ref(value, "password")

    @field_validator("schema_db", "table")
    @classmethod
    def validate_identifier(cls, value: Optional[str], info) -> Optional[str]:
        """Schéma et table entrent dans une requête et dans l'option `dbtable` de Spark,
        qui l'insère elle-même dans du SQL."""
        if value is None:
            return None
        return check_sql_identifier(value, f"{info.field_name} SQL")

    @field_validator("port")
    @classmethod
    def validate_port(cls, value: Optional[str]) -> Optional[str]:
        if value is None:
            return None
        check_port(value)
        if not 1 <= int(value) <= 65535:
            raise UnsafeValueError("port refusé : attendu de 1 à 65535")
        return value


class SQLDataReader(SQLDataObject):
    def discover_schema(self):
        """Lire la base depuis le MOTEUR : impossible, et dit.

        Le moteur est sans secret (ADR 0009) : il n'a que la référence `${secret:<id>}`, la
        valeur n'existe que dans le pod du run. L'inférence de schéma d'une source SQL est
        donc refusée (comme pour S3).
        """
        raise UnsafeValueError(
            "connecteur SQL : le moteur low-code n'a pas le mot de passe (référence de secret "
            "seulement) ; il ne peut pas lire cette base"
        )


class SQLDataWriter(SQLDataObject):
    mode: SaveMode = Field(
        default=SaveMode.OVERWRITE,
        description="overwrite (default: the table is replaced) or append.",
        title="Write mode",
    )


class Sas7bdatReader(BaseModel):
    """Fichier SAS `.sas7bdat` (lecture seulement, lot L07 §4)."""

    model_config = ConfigDict(extra="forbid")

    type: Literal[FileType.SAS7BDAT] = Field(default=FileType.SAS7BDAT)
    path: str = Field(description="Path to the sas7bdat file (without extension).")
    encoding: SasEncoding = Field(
        default=SasEncoding.INFER,
        description="infer (default), utf-8, latin-1 or cp1252.",
    )

    def discover_schema(self, path, connector):
        raise UnsafeValueError(
            "inférence de schéma : non disponible pour un fichier sas7bdat (donner la "
            "« structure » de la lecture)"
        )


class JsonReader(BaseModel):
    """JSON : une ligne par enregistrement (`lines`, défaut) ou un tableau d'objets."""

    model_config = ConfigDict(extra="forbid")

    type: Literal[FileType.JSON] = Field(default=FileType.JSON)
    path: str = Field(description="Path to the JSON file (without extension).")
    lines: StrictBool = Field(default=True, description="JSON Lines (default).")

    def discover_schema(self, path, connector):
        df = pd.read_json(
            path, lines=self.lines, nrows=5 if self.lines else None,
            storage_options=connector.to_dict() or None,
        )  # fmt: skip
        return pa.Schema.from_pandas(df)


class JsonWriter(BaseModel):
    model_config = ConfigDict(extra="forbid")

    type: Literal[FileType.JSON] = Field(default=FileType.JSON)
    path: str = Field(description="Path to the JSON file (without extension).")
    lines: StrictBool = Field(
        default=True,
        description="JSON Lines (default). PySpark always writes JSON Lines.",
    )


class FileParams(BaseModel, IntVisited):
    type: Literal[ObjectType.FILE] = Field(
        default=ObjectType.FILE,
        description="Type of object file.",
        title="File type",
    )
    connector: Union[
        S3Connector, AzureConnector, LocalConnector, SftpConnector, HdfsConnector
    ] = Field(
        description="Type of connector (local, S3, Azure, SFTP, HDFS).",
        title="Connector",
        discriminator="type",
    )
    structure: Optional[List[Dict[str, str]]] = Field(
        default=None,
        description="""List of dictionaries representing the columns
        (name and type). For each dictionnary the 'name' represents the column
        name and the 'type' their corresponding type.
        """,
        title="File structure",
    )
    object: None = Field(
        default=None,
        description="""Options for reading or writing a file (header, file path,
        separator, delimiter, ...).""",
        title="Parameters to read or write a file.",
    )

    def accept(self, visitor: IntVisitor):
        """Visit a file I/O task using a specified visitor.

        Parameters
        ----------
        visitor : IntVisitor
            Visitor used for the given task.

        Returns
        -------
        str
            Returns the code corresponding to the task.
        """
        visitor.visit(self, self.object)

    @model_validator(mode="after")
    def _remote_path_is_safe(self):
        """SFTP, HDFS : le chemin entre dans une URL fsspec, WebHDFS ou RPC (lot L07 §3)."""
        if isinstance(self.connector, (SftpConnector, HdfsConnector)) and self.object:
            check_remote_path(self.object.path, f"chemin {self.connector.type.value}")
        return self

    def get_file_path(self, protocol: str):
        return self.connector.get_path(
            file_path=self.object.path,
            file_type=self.object.type.value,
            protocol=protocol,
        )

    def get_schema(self):
        return self.object.discover_schema(
            path=self.get_file_path("abfs"), connector=self.connector
        )


class ReadFileParams(FileParams):
    object: Union[CsvReader, ParquetReader, Sas7bdatReader, JsonReader] = Field(
        description="""Options for reading a file (header, file path, separator,
        delimiter, ...).""",
        title="Parameters to write a file.",
        discriminator="type",
    )


class ModelParams(BaseModel, IntVisited):
    type: Literal[ObjectType.MODEL] = Field(
        default=ObjectType.MODEL,
        description="Type of object model.",
        title="model type",
    )
    connector: Union[S3Connector, LocalConnector] = Field(
        description="Type of connector", title="Connector"
    )
    object: None = Field(
        default=None,
        description="""Options for reading or writing a file (header, file path,
        separator, delimiter, ...).""",
        title="Parameters to read or write a file.",
    )

    def accept(self, visitor: IntVisitor):
        """Visit a file I/O task using a specified visitor.

        Parameters
        ----------
        visitor : IntVisitor
            Visitor used for the given task.

        Returns
        -------
        str
            Returns the code corresponding to the task.
        """
        visitor.visit(self, self.object)

    def get_model_file_path(self):
        return self.connector.get_model_path(
            file_path=self.object.path, file_type=self.object.type.value
        )

    def get_filesystem(self, task_id):
        return self.connector.get_connector_filesystem(task_id=task_id)


class PickleReader(BaseModel):
    path: str = Field(description="Name of the path.", title="Model path")
    type: Literal[LoadType.PICKLE] = Field(
        default=LoadType.PICKLE,
        description="Define file type for Pickle.",
        title="File type",
    )


class JoblibReader(BaseModel):
    path: str = Field(description="Name of the path.", title="Model path")
    type: Literal[LoadType.JOBLIB] = Field(
        default=LoadType.JOBLIB,
        description="Define file type for Joblib.",
        title="File type",
    )


class LoadModelParams(ModelParams):
    object: Union[PickleReader, JoblibReader] = Field(
        description="""Options for reading a file (header, file path, separator,
        delimiter, ...).""",
        title="Parameters to write a file.",
    )


class PickleWriter(BaseModel):
    path: str = Field(description="Name of the path.", title="Model path")
    type: Literal[SaveType.PICKLE] = Field(
        default=SaveType.PICKLE,
        description="Define file type for Pickle.",
        title="File type",
    )


class JoblibWriter(BaseModel):
    path: str = Field(description="Name of the path.", title="Model path")
    type: Literal[SaveType.JOBLIB] = Field(
        default=SaveType.JOBLIB,
        description="Define file type for Joblib.",
        title="File type",
    )


class SaveModelParams(ModelParams):
    object: Union[PickleWriter, JoblibWriter] = Field(
        description="""Options for reading a file (header, file path, separator,
        delimiter, ...).""",
        title="Parameters to write a file.",
    )


class WriteFileParams(FileParams):
    object: Union[CsvWriter, ParquetWriter, JsonWriter] = Field(
        description="""Options for writing a file (header, file path, separator,
        delimiter, ...).""",
        title="Parameters to write a file.",
        discriminator="type",
    )


class SQLParams(BaseModel):
    type: Literal[ObjectType.SQL] = Field(
        default=ObjectType.SQL,
        description="Type SQL server.",
        title="Object type",
    )
    object: None = Field(
        default=None,
        description="""Options for reading or writing a file (header, file path,
        separator, delimiter, ...).""",
        title="Parameters to read or write a file.",
    )
    structure: Optional[List[Dict[str, str]]] = Field(
        default=None,
        description="""List of dictionaries representing the columns (name and type). For each dictionnary the
        'name' represents the column name and the 'type' their corresponding type.
        """,
        title="File structure",
    )
    connector: Union[SQLConnector, DBConnector] = Field(
        description="Type of connector (SQL or database connector)",
        title="Database connector",
        discriminator="type",
    )

    def accept(self, visitor: IntVisitor):
        """Visit a file SQL task using a specified visitor.

        Parameters
        ----------
        visitor : IntVisitor
            Visitor used for the given task.

        Returns
        -------
        str
            Returns the code corresponding to the task.
        """
        visitor.visit(self, self.object)

    def get_schema(self):
        return self.object.discover_schema()


class ReadSQLParams(SQLParams):
    object: SQLDataReader = Field(
        description="""Define parameters to read from a SQL server (URL,
                database, table, port, user, password).""",
        title="Read SQL parameters",
    )


class WriteSQLParams(SQLParams):
    object: SQLDataWriter = Field(
        description="""Define parameters to write to a SQL server (URL,
                database, table, port, user, password).""",
        title="Write SQL parameters",
    )


class DistinctParams(Params):
    columns: Optional[List[str]] = Field(
        default=None,
        description="""Return dataframe with duplicate rows removed. Certain
                columns can be used for identifying duplicates, by default use
                all of the columns.""",
        title="Distinct columns",
    )


class PredictModelParams(Params):
    pass
