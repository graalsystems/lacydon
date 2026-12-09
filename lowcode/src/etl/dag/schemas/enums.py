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
    # Magasins gérés non SQL (ADR 0120, 2026-11-14) : l'id de la connexion du projet seulement.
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
    # Exports (2026-10-27) : code généré et vérifié, sans runtime de run en v1
    # (graal-api répond 501 `lowcode-mode/<mode>` au lancement).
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
    # Lot L07 (2026-10-10) : sas7bdat en lecture seulement.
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
    # Magasins gérés non SQL (ADR 0120, 2026-11-14)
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
    # Préparation de données (2026-09-28) : les boîtes attendues d'un outil ETL.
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
    # Lot L07 (2026-10-10) : contrôles qualité et aperçu par étape.
    EXPECT = "expect"
    PREVIEW = "preview"
    # Lot « fonctions » (2026-10-27) : dédoublonnage ordonné, expressions régulières,
    # lecture de dates, discrétisation.
    DEDUPLICATE = "deduplicate"
    REGEX = "regex"
    DATE_PARSE = "date_parse"
    BIN = "bin"


class ColumnType(str, Enum):
    """Types de colonne d'un schéma de DAG : les valeurs de `SparkTypes`/`PandasTypes`."""

    INT32 = "int32"
    INT64 = "int64"
    STR = "str"
    BOOL = "bool"
    DOUBLE = "double"
    # ADR 0120 (2026-11-14) : liste de float32 de dimension fixe (Pandas et PySpark seulement).
    VECTOR = "vector"


class NullHandling(str, Enum):
    """`drop_null` : supprimer la ligne si UNE colonne est nulle, ou si TOUTES le sont."""

    ANY = "any"
    ALL = "all"


class PivotAggregation(str, Enum):
    """Agrégation d'un pivot (une seule par pivot)."""

    SUM = "sum"
    MEAN = "mean"
    MIN = "min"
    MAX = "max"
    COUNT = "count"


class WindowFunction(str, Enum):
    """Fonctions de fenêtre."""

    ROW_NUMBER = "row_number"
    RANK = "rank"
    DENSE_RANK = "dense_rank"
    CUMULATIVE_SUM = "cumulative_sum"
    # 2026-10-27 : décalages et fenêtres glissantes (en LIGNES, cadre `size` lignes
    # jusqu'à la ligne courante, fenêtre partielle en tête de partition).
    LAG = "lag"
    LEAD = "lead"
    ROLLING_SUM = "rolling_sum"
    ROLLING_MEAN = "rolling_mean"


class StringOperation(str, Enum):
    """Opérations sur une colonne texte. `trim` retire les ESPACES (comme SQL TRIM)."""

    UPPER = "upper"
    LOWER = "lower"
    TRIM = "trim"


class DatePart(str, Enum):
    """Partie extraite d'une date (texte ISO `AAAA-MM-JJ[ HH:MM:SS]`)."""

    YEAR = "year"
    QUARTER = "quarter"
    MONTH = "month"
    DAY = "day"


class RegexOperation(str, Enum):
    """`extract` : le groupe demandé de la PREMIÈRE correspondance (null sinon) ;
    `replace` : toutes les correspondances remplacées par un texte LITTÉRAL."""

    EXTRACT = "extract"
    REPLACE = "replace"


class DateFormat(str, Enum):
    """Formats de date lus par `date_parse` : liste FERMÉE, traduite par moteur.

    Jour, mois et heures sur DEUX chiffres, année sur quatre : chaque moteur vérifie
    d'abord la forme (expression régulière), puis la date ; une date impossible
    (31/02) ou mal formée donne un null partout.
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
    """TLS d'une connexion SQL (§1 du lot L07). Absent : le défaut du pilote.

    Traduit par pilote en options FIXES (jamais une option libre) : voir
    `etl.dag.sql_dialects`.
    """

    DISABLE = "disable"
    REQUIRE = "require"
    VERIFY = "verify"


class IcebergWriteMode(str, Enum):
    """Écriture Iceberg : ajout, remplacement, ou fusion (upsert sur `keys`)."""

    APPEND = "append"
    OVERWRITE = "overwrite"
    MERGE = "merge"


class CheckSeverity(str, Enum):
    """Un contrôle `error` en échec fait échouer le run ; `warning` le laisse passer."""

    ERROR = "error"
    WARNING = "warning"


class SasEncoding(str, Enum):
    """Encodages acceptés pour un fichier sas7bdat."""

    INFER = "infer"
    UTF8 = "utf-8"
    LATIN1 = "latin-1"
    CP1252 = "cp1252"


# ── Magasins gérés non SQL (ADR 0120, 2026-11-14) ─────────────────────────────


class Neo4jMode(str, Enum):
    """Ce qu'une tâche Neo4j lit ou écrit : des nœuds d'un label, ou des relations d'un type."""

    NODES = "nodes"
    RELATIONSHIPS = "relationships"


class QdrantDistance(str, Enum):
    COSINE = "Cosine"
    EUCLID = "Euclid"
    DOT = "Dot"


class QdrantWriteMode(str, Enum):
    """`upsert` (défaut) : collection créée si absente ; `overwrite` : supprimée puis recréée."""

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
    """Action `_bulk` : `index` (remplace le document), `create` (échoue s'il existe),
    `upsert` (`update` + `doc_as_upsert`, `id_column` obligatoire)."""

    INDEX = "index"
    CREATE = "create"
    UPSERT = "upsert"
