# SPDX-License-Identifier: Apache-2.0
from enum import Enum


class ConnectorType(str, Enum):
    """Map the ConnectorType object to a string object."""

    S3 = "s3"
    SQL = "sql"
    LOCAL = "local"
    DB = "DB"
    AZURE = "azure"
    # Lot L07 (2026-10-10)
    SFTP = "sftp"
    HDFS = "hdfs"
    HTTP = "http"
    ICEBERG = "iceberg"
    POSTGRESQL_CDC = "postgresql_cdc"
    # Non-SQL managed data stores (ADR 0120, 2026-11-14): the id of the project connection only.
    NEO4J = "neo4j"
    QDRANT = "qdrant"
    MILVUS = "milvus"
    OPENSEARCH = "opensearch"


class LanguageType(str, Enum):
    """Map the dag input to LanguageType."""

    PYSPARK = "pyspark"
    PANDAS = "pandas"
    JAVA = "java"
    DASK = "dask"
    BEAM = "beam"
    FLINK = "flink"
    # Exports (2026-10-27): code generated and checked, with no run runtime in v1
    # (graal-api answers 501 `lowcode-mode/<mode>` at launch).
    POLARS = "polars"
    DUCKDB = "duckdb"


class ActionType(str, Enum):
    """Map the ActionType object to a string object."""

    CODE = "code"
    VALIDITY_CHECK = "verify"


class RelationalOperatorType(str, Enum):
    """Map the RelationalOperatorType object to a string object."""

    GREATER_OR_EQUAL = "greater_or_equal"
    LESS_OR_EQUAL = "less_or_equal"
    GREATER_THAN = "greater"
    NOT_EQUAL = "not_equal"
    NOT_NULL = "not_null"
    BETWEEN = "between"
    LESS_THAN = "less"
    EQUAL = "equal"
    LIKE = "like"
    IN = "in"


class LogicalOperatorType(str, Enum):
    """Map the LogicalOperatorType object to a string object."""

    AND = "and"
    NOT = "not"
    OR = "or"


class OrderType(str, Enum):
    """Map the OrderType object to a string object."""

    DESC = "desc"
    ASC = "asc"


class FileType(str, Enum):
    """Map the FileType object to a string object."""

    CSV = "csv"
    PARQUET = "parquet"
    # Lot L07 (2026-10-10): sas7bdat, read only.
    SAS7BDAT = "sas7bdat"
    JSON = "json"


class ObjectType(str, Enum):
    """Map the ObjectType object to a string object."""

    FILE = "file"
    SQL = "sql"
    MODEL = "model"
    # Lot L07 (2026-10-10)
    HTTP = "http"
    ICEBERG = "iceberg"
    CDC = "cdc"
    # Non-SQL managed data stores (ADR 0120, 2026-11-14)
    NEO4J = "neo4j"
    QDRANT = "qdrant"
    MILVUS = "milvus"
    OPENSEARCH = "opensearch"


class SaveType(str, Enum):
    """Map the SAVETYPE object to a string object."""

    PICKLE = "pickle"
    JOBLIB = "joblib"


class LoadType(str, Enum):
    """Map the LOADTYPE object to a string object."""

    PICKLE = "pickle"
    JOBLIB = "joblib"


class SaveMode(str, Enum):
    """Map the SaveMode object to a string object."""

    OVERWRITE = "overwrite"
    APPEND = "append"


class AggregationType(str, Enum):
    """Map the AggregationType object to a string object."""

    COUNT = "count"
    SUM = "sum"
    MIN = "min"
    MAX = "max"
    MEAN = "mean"


class ModelType(str, Enum):
    """Map the ModelType object to a string object."""

    RANDOM_FOREST = "random_forest"


class DBConnectionType(str, Enum):
    """Map the DBConnectionType object to a string object."""

    JDBC = "jdbc"


class TaskType(str, Enum):
    """Map the TaskType object to a string object."""

    FILTER = "filter"
    ORDER = "order"
    WRITE = "write"
    JOIN = "join"
    RENAME = "rename"
    DROP = "drop"
    READ = "read"
    COUNT = "count"
    SUM = "sum"
    MIN = "min"
    MAX = "max"
    MEAN = "mean"
    DISTINCT = "distinct"
    AGG = "aggregation"
    PRINT = "print"
    TRAIN_MODEL = "train_model"
    PREDICT_MODEL = "predict_model"
    # Data preparation (2026-09-28): the blocks expected from an ETL tool.
    SELECT = "select"
    UNION = "union"
    LIMIT = "limit"
    SAMPLE = "sample"
    COMPUTE = "compute"
    CAST = "cast"
    FILL_NULL = "fill_null"
    DROP_NULL = "drop_null"
    PIVOT = "pivot"
    UNPIVOT = "unpivot"
    WINDOW = "window"
    EXPLODE = "explode"
    STRING = "string"
    DATE_PART = "date_part"
    # Lot L07 (2026-10-10): quality checks and per-step preview.
    EXPECT = "expect"
    PREVIEW = "preview"
    # "Functions" lot (2026-10-27): ordered deduplication, regular expressions,
    # date parsing, binning.
    DEDUPLICATE = "deduplicate"
    REGEX = "regex"
    DATE_PARSE = "date_parse"
    BIN = "bin"


class ColumnType(str, Enum):
    """Column types of a DAG schema: the values of `SparkTypes`/`PandasTypes`."""

    INT32 = "int32"
    INT64 = "int64"
    STR = "str"
    BOOL = "bool"
    DOUBLE = "double"
    # ADR 0120 (2026-11-14): list of float32 of fixed dimension (Pandas and PySpark only).
    VECTOR = "vector"


class NullHandling(str, Enum):
    """`drop_null`: drop the row if ONE column is null, or if ALL are."""

    ANY = "any"
    ALL = "all"


class PivotAggregation(str, Enum):
    """Aggregation of a pivot (only one per pivot)."""

    SUM = "sum"
    MEAN = "mean"
    MIN = "min"
    MAX = "max"
    COUNT = "count"


class WindowFunction(str, Enum):
    """Window functions."""

    ROW_NUMBER = "row_number"
    RANK = "rank"
    DENSE_RANK = "dense_rank"
    CUMULATIVE_SUM = "cumulative_sum"
    # 2026-10-27: shifts and rolling windows (in ROWS, a frame of `size` rows
    # up to the current row, partial window at the start of the partition).
    LAG = "lag"
    LEAD = "lead"
    ROLLING_SUM = "rolling_sum"
    ROLLING_MEAN = "rolling_mean"


class StringOperation(str, Enum):
    """Operations on a text column. `trim` removes SPACES (like SQL TRIM)."""

    UPPER = "upper"
    LOWER = "lower"
    TRIM = "trim"


class DatePart(str, Enum):
    """Part extracted from a date (ISO text `AAAA-MM-JJ[ HH:MM:SS]`)."""

    YEAR = "year"
    QUARTER = "quarter"
    MONTH = "month"
    DAY = "day"


class RegexOperation(str, Enum):
    """`extract`: the requested group of the FIRST match (null otherwise);
    `replace`: every match replaced with a LITERAL text."""

    EXTRACT = "extract"
    REPLACE = "replace"


class DateFormat(str, Enum):
    """Date formats read by `date_parse`: a CLOSED list, translated per engine.

    Day, month and hours on TWO digits, year on four: each engine first checks
    the shape (regular expression), then the date; an impossible date
    (31/02) or a malformed one gives null everywhere.
    """

    DD_MM_YYYY = "DD/MM/YYYY"
    DD_MM_YYYY_DASH = "DD-MM-YYYY"
    DD_MM_YYYY_DOT = "DD.MM.YYYY"
    MM_DD_YYYY = "MM/DD/YYYY"
    YYYY_MM_DD = "YYYY-MM-DD"
    YYYYMMDD = "YYYYMMDD"
    DD_MM_YYYY_TIME = "DD/MM/YYYY HH:MM:SS"
    YYYY_MM_DD_TIME = "YYYY-MM-DD HH:MM:SS"
    YYYY_MM_DD_T_TIME = "YYYY-MM-DDTHH:MM:SS"


class SslMode(str, Enum):
    """TLS of a SQL connection (§1 of lot L07). Absent: the driver default.

    Translated per driver into FIXED options (never a free option): see
    `etl.dag.sql_dialects`.
    """

    DISABLE = "disable"
    REQUIRE = "require"
    VERIFY = "verify"


class IcebergWriteMode(str, Enum):
    """Iceberg write: append, overwrite, or merge (upsert on `keys`)."""

    APPEND = "append"
    OVERWRITE = "overwrite"
    MERGE = "merge"


class CheckSeverity(str, Enum):
    """A failing `error` check makes the run fail; `warning` lets it through."""

    ERROR = "error"
    WARNING = "warning"


class SasEncoding(str, Enum):
    """Accepted encodings for a sas7bdat file."""

    INFER = "infer"
    UTF8 = "utf-8"
    LATIN1 = "latin-1"
    CP1252 = "cp1252"


# ── Non-SQL managed data stores (ADR 0120, 2026-11-14) ────────────────────────


class Neo4jMode(str, Enum):
    """What a Neo4j task reads or writes: the nodes of a label, or the relationships of a type."""

    NODES = "nodes"
    RELATIONSHIPS = "relationships"


class QdrantDistance(str, Enum):
    COSINE = "Cosine"
    EUCLID = "Euclid"
    DOT = "Dot"


class QdrantWriteMode(str, Enum):
    """`upsert` (default): collection created if missing; `overwrite`: dropped then recreated."""

    UPSERT = "upsert"
    OVERWRITE = "overwrite"


class MilvusMetric(str, Enum):
    COSINE = "COSINE"
    L2 = "L2"
    IP = "IP"


class MilvusIndex(str, Enum):
    AUTOINDEX = "AUTOINDEX"
    HNSW = "HNSW"


class MilvusWriteMode(str, Enum):
    UPSERT = "upsert"
    INSERT = "insert"
    OVERWRITE = "overwrite"


class OpenSearchWriteMode(str, Enum):
    """Action `_bulk`: `index` (replaces the document), `create` (fails if it exists),
    `upsert` (`update` + `doc_as_upsert`, `id_column` required)."""

    INDEX = "index"
    CREATE = "create"
    UPSERT = "upsert"
