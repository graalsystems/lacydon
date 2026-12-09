# SPDX-License-Identifier: Apache-2.0
"""Les cinq SGBD d'une source ou d'une destination SQL (lot L07, §1, 2026-10-10).

Une seule table par SGBD : pilote SQLAlchemy (Pandas), paquets du `requirements.txt`, URL et
classe du pilote JDBC (PySpark), traduction FERMÉE de `ssl_mode` en propriétés JDBC, port par
défaut et nommage OpenLineage. Rien ici ne vient du DAG sinon des valeurs déjà validées
(`check_sql_url`, `check_sql_db`, `check_sql_identifier`, énumérations) : aucune option JDBC
libre n'existe — une option arbitraire de pgjdbc (`socketFactory`…) exécute du code.

Les URL rendues ici sont des DONNÉES : les visiteurs les émettent par `py_str`/`java_str`.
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
    # Nom du jeu de données OpenLineage (spec « naming ») : schéma d'URL et schéma par défaut.
    lineage_scheme: str
    default_schema: Optional[str]


DIALECTS: Dict[str, Dialect] = {
    # SQLAlchemy 2.x choisirait psycopg (v3) pour « postgresql » ; les images portent
    # psycopg2-binary : le pilote est nommé.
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
        None,  # le schéma par défaut d'Oracle est l'utilisateur
    ),
}

# Propriétés JDBC FIXES par SGBD et par `ssl_mode` (absent : défaut du pilote, rien d'émis).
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
    """Le port du DAG, ou le port par défaut du SGBD (5432, 3306, 3306, 1433, 1521)."""
    if reader.port:
        return int(reader.port)
    return SQL_DEFAULT_PORTS[sql_url_parts(reader.url)[0]]


def ssl_value(reader) -> Optional[str]:
    mode = getattr(reader, "ssl_mode", None)
    return None if mode is None else mode.value


def qualified_table(reader) -> str:
    """`schema.table`, ou `table` seule (schéma par défaut de la session) : identifiants validés."""
    if reader.schema_db:
        return f"{reader.schema_db}.{reader.table}"
    return reader.table


def jdbc_url(reader) -> str:
    """L'URL JDBC du SGBD. MySQL ET MariaDB passent par Connector/J MariaDB (un seul jar, classe
    `org.mariadb.jdbc.Driver` nommée explicitement)."""
    scheme = dialect(reader.url).scheme
    address = f"{host(reader.url)}:{effective_port(reader)}"
    if scheme == "postgresql":
        return f"jdbc:postgresql://{address}/{reader.db}"
    if scheme in ("mysql", "mariadb"):
        # `jdbc:mysql:` (et non `jdbc:mariadb:`) : Spark choisit son dialecte par le préfixe de
        # l'URL, et seul `jdbc:mysql` a le dialecte MySQL (backticks) — mesuré en e2e le
        # 2026-10-10, `jdbc:mariadb:` rendait un `CREATE TABLE ("id" …)` refusé. Connector/J
        # MariaDB 3 n'accepte ce préfixe qu'avec `permitMysqlScheme`.
        return f"jdbc:mysql://{address}/{reader.db}?permitMysqlScheme"
    if scheme == "sqlserver":
        return f"jdbc:sqlserver://{address};databaseName={reader.db}"
    # Oracle : `db` est le NOM DE SERVICE. TLS = protocole tcps (Easy Connect Plus).
    if ssl_value(reader) in ("require", "verify"):
        return f"jdbc:oracle:thin:@tcps://{address}/{reader.db}"
    return f"jdbc:oracle:thin:@//{address}/{reader.db}"


def jdbc_properties(reader) -> Dict[str, str]:
    """`driver` explicite + propriétés TLS fixes (+ ce qu'exige MySQL 8 sans TLS)."""
    scheme = dialect(reader.url).scheme
    properties = {"driver": DIALECTS[scheme].jdbc_driver}
    mode = ssl_value(reader)
    if mode is not None:
        properties.update(_SPARK_SSL[scheme][mode])
    if scheme == "mysql" and mode != "verify":
        # MySQL 8 : `caching_sha2_password` sans TLS demande la clé publique RSA du serveur.
        # E2E vert avec cette option contre mysql:8.4 (2026-10-10) ; son absence n'a pas été
        # éprouvée. Pas en `verify` : le canal est alors authentifié.
        properties["allowPublicKeyRetrieval"] = "true"
    return properties


def check_language(reader, language: str):
    """Java Spark, Flink : PostgreSQL seulement (ils ne s'exécutent pas en v1)."""
    scheme = dialect(reader.url).scheme
    if scheme != "postgresql":
        raise UnsafeValueError(
            f"connecteur SQL {scheme} : non disponible en {language} dans cette version "
            "(PostgreSQL seulement ; Pandas et PySpark portent les cinq SGBD)"
        )


def lineage_dataset(reader) -> Tuple[str, str]:
    """(namespace, nom) OpenLineage du jeu SQL (spec « naming »)."""
    d = dialect(reader.url)
    namespace = f"{d.lineage_scheme}://{host(reader.url)}:{effective_port(reader)}"
    if d.scheme in ("mysql", "mariadb"):
        return namespace, f"{reader.db}.{reader.table}"
    schema = reader.schema_db or d.default_schema or reader.user.upper()
    return namespace, f"{reader.db}.{schema}.{reader.table}"
