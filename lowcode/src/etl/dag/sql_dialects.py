# SPDX-License-Identifier: Apache-2.0
"""The five DBMSs of a SQL source or destination (lot L07, §1, 2026-10-10).

A single table per DBMS: SQLAlchemy driver (Pandas), `requirements.txt` packages, URL and
class of the JDBC driver (PySpark), CLOSED translation of `ssl_mode` into JDBC properties, default
port and OpenLineage naming. Nothing here comes from the DAG except already validated values
(`check_sql_url`, `check_sql_db`, `check_sql_identifier`, enumerations): no free JDBC option
exists, since an arbitrary pgjdbc option (`socketFactory`…) executes code.

The URLs returned here are DATA: the visitors emit them through `py_str`/`java_str`.
"""

from dataclasses import dataclass
from typing import Dict, Optional, Tuple

from etl.dag.codegen import SQL_DEFAULT_PORTS, UnsafeValueError, sql_url_parts


@dataclass(frozen=True)
class Dialect:
    scheme: str
    sqlalchemy: str
    requirements: Tuple[str, ...]
    jdbc_driver: str
    # OpenLineage dataset name ("naming" spec): URL scheme and default schema.
    lineage_scheme: str
    default_schema: Optional[str]


DIALECTS: Dict[str, Dialect] = {
    # SQLAlchemy 2.x would pick psycopg (v3) for "postgresql"; the images ship
    # psycopg2-binary: the driver is named.
    "postgresql": Dialect(
        "postgresql",
        "postgresql+psycopg2",
        ("psycopg2-binary",),
        "org.postgresql.Driver",
        "postgres",
        "public",
    ),
    "mysql": Dialect(
        "mysql",
        "mysql+pymysql",
        ("pymysql", "cryptography"),
        "org.mariadb.jdbc.Driver",
        "mysql",
        None,
    ),
    "mariadb": Dialect(
        "mariadb",
        "mariadb+pymysql",
        ("pymysql", "cryptography"),
        "org.mariadb.jdbc.Driver",
        "mysql",
        None,
    ),
    "sqlserver": Dialect(
        "sqlserver",
        "mssql+pytds",
        ("python-tds", "sqlalchemy-pytds"),
        "com.microsoft.sqlserver.jdbc.SQLServerDriver",
        "sqlserver",
        "dbo",
    ),
    "oracle": Dialect(
        "oracle",
        "oracle+oracledb",
        ("oracledb",),
        "oracle.jdbc.OracleDriver",
        "oracle",
        None,  # Oracle's default schema is the user
    ),
}

# FIXED JDBC properties per DBMS and per `ssl_mode` (absent: driver default, nothing emitted).
_SPARK_SSL = {
    "postgresql": {
        "disable": {"sslmode": "disable"},
        "require": {"sslmode": "require"},
        "verify": {"sslmode": "verify-full"},
    },
    # Connector/J MariaDB 3.x : `sslMode` = disable | trust | verify-ca | verify-full.
    "mysql": {
        "disable": {"sslMode": "disable"},
        "require": {"sslMode": "trust"},
        "verify": {"sslMode": "verify-full"},
    },
    "mariadb": {
        "disable": {"sslMode": "disable"},
        "require": {"sslMode": "trust"},
        "verify": {"sslMode": "verify-full"},
    },
    "sqlserver": {
        "disable": {"encrypt": "false"},
        "require": {"encrypt": "true", "trustServerCertificate": "true"},
        "verify": {"encrypt": "true", "trustServerCertificate": "false"},
    },
    "oracle": {
        "disable": {},
        "require": {"oracle.net.ssl_server_dn_match": "false"},
        "verify": {"oracle.net.ssl_server_dn_match": "true"},
    },
}


def dialect(url: str) -> Dialect:
    scheme, _ = sql_url_parts(url)
    return DIALECTS[scheme]


def host(url: str) -> str:
    return sql_url_parts(url)[1]


def effective_port(reader) -> int:
    """The DAG's port, or the DBMS default port (5432, 3306, 3306, 1433, 1521)."""
    if reader.port:
        return int(reader.port)
    return SQL_DEFAULT_PORTS[sql_url_parts(reader.url)[0]]


def ssl_value(reader) -> Optional[str]:
    mode = getattr(reader, "ssl_mode", None)
    return None if mode is None else mode.value


def qualified_table(reader) -> str:
    """`schema.table`, or `table` alone (default schema of the session): validated identifiers."""
    if reader.schema_db:
        return f"{reader.schema_db}.{reader.table}"
    return reader.table


def jdbc_url(reader) -> str:
    """The JDBC URL of the DBMS. MySQL AND MariaDB go through MariaDB Connector/J (a single jar, class
    `org.mariadb.jdbc.Driver` named explicitly)."""
    scheme = dialect(reader.url).scheme
    address = f"{host(reader.url)}:{effective_port(reader)}"
    if scheme == "postgresql":
        return f"jdbc:postgresql://{address}/{reader.db}"
    if scheme in ("mysql", "mariadb"):
        # `jdbc:mysql:` (and not `jdbc:mariadb:`): Spark picks its dialect from the URL
        # prefix, and only `jdbc:mysql` has the MySQL dialect (backticks): measured in e2e on
        # 2026-10-10, `jdbc:mariadb:` produced a `CREATE TABLE ("id" …)` that was refused. MariaDB
        # Connector/J 3 only accepts this prefix with `permitMysqlScheme`.
        return f"jdbc:mysql://{address}/{reader.db}?permitMysqlScheme"
    if scheme == "sqlserver":
        return f"jdbc:sqlserver://{address};databaseName={reader.db}"
    # Oracle: `db` is the SERVICE NAME. TLS = tcps protocol (Easy Connect Plus).
    if ssl_value(reader) in ("require", "verify"):
        return f"jdbc:oracle:thin:@tcps://{address}/{reader.db}"
    return f"jdbc:oracle:thin:@//{address}/{reader.db}"


def jdbc_properties(reader) -> Dict[str, str]:
    """`driver` set explicitly + fixed TLS properties (+ what MySQL 8 without TLS requires)."""
    scheme = dialect(reader.url).scheme
    properties = {"driver": DIALECTS[scheme].jdbc_driver}
    mode = ssl_value(reader)
    if mode is not None:
        properties.update(_SPARK_SSL[scheme][mode])
    if scheme == "mysql" and mode != "verify":
        # MySQL 8: `caching_sha2_password` without TLS requires the server's RSA public key.
        # E2E green with this option against mysql:8.4 (2026-10-10); its absence was not
        # tested. Not in `verify`: the channel is then authenticated.
        properties["allowPublicKeyRetrieval"] = "true"
    return properties


def check_language(reader, language: str):
    """Java Spark, Flink: PostgreSQL only (they do not run in v1)."""
    scheme = dialect(reader.url).scheme
    if scheme != "postgresql":
        raise UnsafeValueError(
            f"SQL connector {scheme}: not available in {language} in this version "
            "(PostgreSQL only; Pandas and PySpark support the five DBMSs)"
        )


def lineage_dataset(reader) -> Tuple[str, str]:
    """OpenLineage (namespace, name) of the SQL dataset ("naming" spec)."""
    d = dialect(reader.url)
    namespace = f"{d.lineage_scheme}://{host(reader.url)}:{effective_port(reader)}"
    if d.scheme in ("mysql", "mariadb"):
        return namespace, f"{reader.db}.{reader.table}"
    schema = reader.schema_db or d.default_schema or reader.user.upper()
    return namespace, f"{reader.db}.{schema}.{reader.table}"
