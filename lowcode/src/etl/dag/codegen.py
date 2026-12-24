# SPDX-License-Identifier: Apache-2.0
"""Safe emission of a DAG's values into the generated code.

Workstream C2 (b) of the review of 2026-09-27: the literals and identifiers of a DAG
were interpolated as is into the Pandas, PySpark, Dask, Beam, Java and Flink code.
An apostrophe ("Côte d'Azur") broke the code; a well-chosen filter value
executed `os.system` under the job's identity.

A single rule, applied by the six visitors: **no string coming from the DAG is
interpolated as is into code**. Each string goes through one of these gates:

- Python literal (filter value, path, key, separator, column name passed to an
  API): `py_str`, `py_value`, `py_literal` — `repr` of an exact `str`;
- Java literal: `java_str`, `java_value` — full escaping, including against the
  translation of `\\uXXXX` that javac applies BEFORE lexical analysis;
- variable name derived from a task id (`df_<id>`, `table_<id>`…): `var`, after
  validation by `TASK_ID_PATTERN` (the "-" of the console ids becomes "_");
- SQL identifier (schema, table): `check_sql_identifier`, strict allow list;
- column name inside SQL or DDL text: `sql_quote` (backticks, backtick
  doubled), the whole text then going through `py_str`/`java_str`;
- value written into `flink-conf.yaml`: `conf_value` (no line break, no control
  character, no "#": Flink's reader would cut the line or create another one).

Any violation raises `UnsafeValueError`, a subclass of `ValueError`: raised in a
pydantic validator it becomes a FastAPI 422; raised at emission time, the router
also translates it into a 422, with the same message.
"""

import math
import re
from enum import Enum
from typing import Any, Iterable

# Task ids: what the console produces (`readS3`, `readS3-2`, see
# `web/apps/console/src/features/editor/graph-flow.ts`, `nextNodeId`) and what the reference
# DAGs carry (`task1`, `filter_house_character`). Nothing else: the id ends up
# in a variable name.
TASK_ID_PATTERN = r"[A-Za-z0-9][A-Za-z0-9_-]{0,127}"
# SQL schema and table: unquoted identifier, 63 characters at most (PostgreSQL limit).
SQL_IDENTIFIER_PATTERN = r"[A-Za-z_][A-Za-z0-9_]{0,62}"
PORT_PATTERN = r"[0-9]{1,5}"

_TASK_ID = re.compile(TASK_ID_PATTERN)
_SQL_IDENTIFIER = re.compile(SQL_IDENTIFIER_PATTERN)
_PORT = re.compile(PORT_PATTERN)
_ASCII_INT = re.compile(r"[0-9]+")
_CONF_FORBIDDEN = re.compile(r"[\x00-\x1f\x7f#]")
_CONF_KEY_FORBIDDEN = re.compile(r"[\x00-\x20\x7f#:]")

_INT32_MAX = 2**31 - 1
_INT64_MAX = 2**63 - 1

_JAVA_ESCAPES = {
    "\\": "\\\\",
    '"': '\\"',
    "\n": "\\n",
    "\r": "\\r",
    "\t": "\\t",
    "\b": "\\b",
    "\f": "\\f",
}


class UnsafeValueError(ValueError):
    """A DAG value cannot be emitted safely: the DAG is refused (422)."""


def _text(value: Any) -> str:
    """Returns the content of a string as an exact `str`.

    A `str`-based `Enum` formats as "SaveMode.OVERWRITE" and is represented as
    "<SaveMode.OVERWRITE: 'overwrite'>": we take its value. A subclass of `str`
    may redefine `__repr__`: we go back through `str.__str__`, which returns an exact `str`.
    """
    if isinstance(value, Enum):
        value = value.value
    if not isinstance(value, str):
        raise UnsafeValueError(
            f"value of type {type(value).__name__} where a string is expected"
        )
    return str.__str__(value)


# ── Python ────────────────────────────────────────────────────────────────────


def py_str(value: Any) -> str:
    """Python string literal: `repr` of an exact `str`, hence a single line,
    quotes, backslashes and line breaks escaped."""
    return str.__repr__(_text(value))


def py_value(value: Any) -> str:
    """Filter value: integer if the string only has ASCII digits, string otherwise.

    Keeps the historical semantics (`v if v.isdecimal() else f"'{v}'"`) without its two
    defects: `isdecimal` accepts non-ASCII digits ("١٢", invalid code), and
    "007" was emitted as is (SyntaxError in Python 3).
    """
    text = _text(value)
    if _ASCII_INT.fullmatch(text):
        return int.__repr__(int(text))
    return py_str(text)


def py_literal(value: Any) -> str:
    """Python literal of a JSON value (None, boolean, number, string, list, dict).

    Builds the literal recursively rather than trusting the `repr` of an arbitrary
    object: only the `repr` of a `str`, an `int` or a finite `float` is guaranteed
    to be a Python literal.
    """
    if value is None or isinstance(value, bool):
        return repr(value)
    if isinstance(value, (str, Enum)):
        return py_str(value)
    if isinstance(value, int):
        return int.__repr__(value)
    if isinstance(value, float):
        if not math.isfinite(value):
            raise UnsafeValueError(
                f"non-finite number ({value!r}): not emitted into the code"
            )
        return float.__repr__(value)
    if isinstance(value, (list, tuple)):
        return "[" + ", ".join(py_literal(item) for item in value) + "]"
    if isinstance(value, dict):
        return (
            "{"
            + ", ".join(f"{py_str(k)}: {py_literal(v)}" for k, v in value.items())
            + "}"
        )
    raise UnsafeValueError(
        f"value of type {type(value).__name__}: not emitted into the code"
    )


def py_list(values: Iterable[Any]) -> str:
    """Python list of literals."""
    return py_literal(list(values))


# ── Java ──────────────────────────────────────────────────────────────────────


def java_str(value: Any) -> str:
    """Java string literal.

    javac translates the `\\uXXXX` of the source BEFORE lexical analysis: a `\\u0022` in a
    string would close the string. Hence three rules:
    - the backslash is doubled, which neutralizes any `\\u` sequence coming from the user
      (a `\\u` preceded by an odd number of backslashes is not a Unicode escape);
    - quote and control characters have a named or octal escape, never `\\u`;
    - every non-ASCII character is emitted as `\\uXXXX` (surrogate pairs beyond the
      basic plane): the source stays ASCII, independent of the compiler's encoding.
    """
    out = []
    for char in _text(value):
        code = ord(char)
        if char in _JAVA_ESCAPES:
            out.append(_JAVA_ESCAPES[char])
        elif code < 0x20 or code == 0x7F:
            out.append(f"\\{code:03o}")
        elif code < 0x80:
            out.append(char)
        else:
            units = char.encode("utf-16-be", "surrogatepass")
            for i in range(0, len(units), 2):
                out.append(f"\\u{int.from_bytes(units[i : i + 2], 'big'):04x}")
    return '"' + "".join(out) + '"'


def java_value(value: Any) -> str:
    """Java filter value: `int` or `long` if ASCII digits within range, string otherwise."""
    text = _text(value)
    if _ASCII_INT.fullmatch(text):
        number = int(text)
        if number <= _INT32_MAX:
            return str(number)
        if number <= _INT64_MAX:
            return f"{number}L"
    return java_str(text)


def java_args(values: Iterable[Any]) -> str:
    """Arguments `String...` Java."""
    return ", ".join(java_str(value) for value in values)


# ── Identifiers ──────────────────────────────────────────────────────────────


def check_task_id(value: Any) -> str:
    """Validates a task id (or a dependency): it will become a variable name."""
    if not isinstance(value, str) or not _TASK_ID.fullmatch(value):
        raise UnsafeValueError(
            f"task id refused: {value!r}. Expected: 1 to 128 characters "
            "among ASCII letters, digits, '_' and '-', the first being a "
            "letter or a digit"
        )
    return value


def var(prefix: str, task_id: Any) -> str:
    """Variable name of the generated code for a task: `var("df", "readS3-2")` → `df_readS3_2`."""
    return f"{prefix}_{check_task_id(task_id).replace('-', '_')}"


def check_sql_identifier(value: Any, what: str = "SQL identifier") -> str:
    """Validates a SQL schema or table: it goes into a query or a JDBC option."""
    if not isinstance(value, str) or not _SQL_IDENTIFIER.fullmatch(value):
        raise UnsafeValueError(
            f"{what} refused: {value!r}. Expected: an ASCII letter or '_', then at most "
            "62 ASCII letters, digits or '_'"
        )
    return value


def check_port(value: Any) -> str:
    """Validates a port: 1 to 5 ASCII digits."""
    if not isinstance(value, str) or not _PORT.fullmatch(value):
        raise UnsafeValueError(f"port refused: {value!r}. Expected: 1 to 5 digits")
    return value


def sql_quote(name: Any) -> str:
    """Column name in SQL or DDL text (Spark, Flink/Calcite): between backticks,
    backtick doubled. The whole SQL text then goes through `py_str` or `java_str`."""
    return "`" + _text(name).replace("`", "``") + "`"


def conf_value(value: Any, *, key: bool = False) -> str:
    """Value (or key fragment) written into `flink-conf.yaml`.

    Flink's historical reader reads this file line by line, cuts at the first "#"
    and separates key and value at the first ":". A line break would therefore allow adding
    a key (`env.java.opts`, for example): refused, like "#" and control
    characters. In a key, space and ":" are also refused.
    """
    text = _text(value)
    forbidden = _CONF_KEY_FORBIDDEN if key else _CONF_FORBIDDEN
    if forbidden.search(text):
        raise UnsafeValueError(
            "value refused for flink-conf.yaml: no line break, control "
            "character or '#'" + (", no space or ':' in a key" if key else "")
        )
    return text


# ── Gates added with the preparation tasks (2026-09-28) ───────────────────────


def java_number(value: Any) -> str:
    """Java numeric literal: `int`, `long` (`L` suffix) or finite `double`.

    A boolean is not a number (in Python, `True` is an `int`): refused.
    """
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise UnsafeValueError(
            f"value of type {type(value).__name__} where a number is expected"
        )
    if isinstance(value, float):
        if not math.isfinite(value):
            raise UnsafeValueError(
                f"non-finite number ({value!r}): not emitted into the code"
            )
        return float.__repr__(value)
    if -(2**31) <= value <= _INT32_MAX:
        return int.__repr__(value)
    if -(2**63) <= value <= _INT64_MAX:
        return f"{int.__repr__(value)}L"
    raise UnsafeValueError(f"integer outside the range of a Java long: {value!r}")


def java_literal(value: Any) -> str:
    """Java literal of a scalar JSON value: boolean, number or string."""
    if isinstance(value, bool):
        return "true" if value else "false"
    if isinstance(value, (int, float)):
        return java_number(value)
    return java_str(value)


def sql_str(value: Any) -> str:
    """SQL string literal (Flink/Calcite, Spark): between apostrophes, apostrophe doubled.

    Calcite does not know the backslash as an escape: only the apostrophe closes the
    string. The whole SQL text then goes through `java_str` or `py_str`.
    """
    return "'" + _text(value).replace("'", "''") + "'"


def sql_number(value: Any) -> str:
    """SQL numeric literal (DuckDB, Flink/Calcite, Spark): integer or FINITE decimal."""
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise UnsafeValueError(
            f"value of type {type(value).__name__} where a number is expected"
        )
    if isinstance(value, float):
        if not math.isfinite(value):
            raise UnsafeValueError(f"non-finite number ({value!r}): not emitted")
        return float.__repr__(value)
    return int.__repr__(value)


def sql_ident(name: Any) -> str:
    """Standard SQL identifier (DuckDB): between double quotes, quote doubled.

    The NUL character is refused: it would truncate the query in the engine."""
    text = _text(name)
    if "\x00" in text:
        raise UnsafeValueError("SQL identifier: NUL character refused")
    return '"' + text.replace('"', '""') + '"'


def ansi_str(value: Any) -> str:
    """Standard SQL string literal (DuckDB): `sql_str`, without NUL character."""
    text = _text(value)
    if "\x00" in text:
        raise UnsafeValueError("SQL literal: NUL character refused")
    return sql_str(text)


def literal_regex(value: Any) -> str:
    """Regular expression (Java) that recognizes `value` LITERALLY.

    Spark's `split` takes a regular expression: a "." or "|" separator
    would cut everywhere. Every character that is neither a letter nor a digit is preceded by a
    backslash — for `java.util.regex`, a backslash before a non-alphabetic character
    always makes it literal. No `\\Q…\\E`: a "\\E" in the value would close it.
    """
    return "".join(char if char.isalnum() else "\\" + char for char in _text(value))


# ── S3 credentials: environment REFERENCES, never literals ─────────────────────────────
# Fix of 2026-09-29 (fix/lowcode-definition): the S3 keys of a connector were
# copied as literals into the generated code, hence into the archive, the pod and the database. An
# S3 connector now carries only these references, with FIXED names; the generated code reads them
# from the container environment, which graal-api feeds by `secretKeyRef` to the
# Secret of the run (ADR 0025). The engine remains secretless (ADR 0009).
S3_ACCESS_KEY_ENV = "AWS_ACCESS_KEY_ID"
S3_SECRET_KEY_ENV = "AWS_SECRET_ACCESS_KEY"
S3_SESSION_TOKEN_ENV = "AWS_SESSION_TOKEN"
S3_ENDPOINT_ENV = "AWS_ENDPOINT_URL"


def env_ref(name: str) -> str:
    """The form written in the DAG: `${NAME}` (the one the console already emits)."""
    return "${" + name + "}"


def is_env_ref(value: Any, name: str) -> bool:
    """True if `value` is exactly the reference `${name}`."""
    return isinstance(value, str) and value == env_ref(name)


def py_env(name: str) -> str:
    """Python expression that reads the variable (the module must import `os`)."""
    return f"os.environ[{py_str(name)}]"


def java_env(name: str) -> str:
    """Java expression that reads the variable."""
    return f"System.getenv({java_str(name)})"


# --- Secrets of a SQL or Azure connector (debt 34, 2026-10-02) -----------------------------
#
# The `password` of a SQL connector and the `sas_token` of an Azure connector are no longer
# literals: they are `${secret:<id>}` REFERENCES to a platform secret
# (`POST /secrets`, tenant vault, ADR 0015). The generated code reads the
# `LOWCODE_SECRET_<ID>` variable of its environment; graal-api is what sets it there, from this secret,
# if the job's IDENTITY has `/secret/read` on it, through the Secret of the run (ADR 0025). The engine, for
# its part, never sees the value (ADR 0009). A literal is refused (422), without ever being copied.

SECRET_ID_PATTERN = r"[a-z0-9][a-z0-9-]{0,63}"
SECRET_ENV_PREFIX = "LOWCODE_SECRET_"
_SECRET_REF = re.compile(r"\$\{secret:(" + SECRET_ID_PATTERN + r")\}")


def is_secret_ref(value: Any) -> bool:
    """True if `value` is exactly a `${secret:<id>}` reference."""
    return isinstance(value, str) and _SECRET_REF.fullmatch(value) is not None


def check_secret_ref(value: Any, field: str) -> str:
    """The reference itself, or UnsafeValueError — whose message NEVER quotes the value."""
    if not is_secret_ref(value):
        raise UnsafeValueError(
            f"'{field}' must be a reference '${{secret:<id>}}' to a platform "
            "secret; a literal value is refused (it would end up in the generated code, "
            "the run archive and the database)"
        )
    return value


def secret_env(value: Any) -> str:
    """The name of the environment variable of a reference: `LOWCODE_SECRET_<ID>`.

    Same rule as graal-api (`LowCodeCredentials.secretEnv`): the id in uppercase, `-` → `_`.
    """
    match = _SECRET_REF.fullmatch(value) if isinstance(value, str) else None
    if match is None:
        raise UnsafeValueError("invalid secret reference")
    return SECRET_ENV_PREFIX + match.group(1).upper().replace("-", "_")


def py_secret(value: Any) -> str:
    """Python expression that reads the referenced secret (the module must import `os`)."""
    return py_env(secret_env(value))


def java_secret(value: Any) -> str:
    """Java expression that reads the referenced secret."""
    return java_env(secret_env(value))


# --- Destination of a SQL or Azure source (security review of 2026-10-02, point 2) -----------
#
# A connector's secret is TIED to its host (`lowcode-host` label of the secret, immutable, compared
# by graal-api): the DAG must not be able to hijack the address — `storage_name =
# "evil.example/x?"`, a URL with path, query or credentials. Same rules as graal-api
# (`LowCodeCredentials`); the messages never quote the value.

SQL_URL_PATTERN = r"(postgresql|mysql|mariadb|sqlserver|oracle)://([A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?)"
SQL_DB_PATTERN = r"[A-Za-z0-9_][A-Za-z0-9_-]{0,62}"
AZURE_STORAGE_PATTERN = r"[a-z0-9]{3,24}"
AZURE_CONTAINER_PATTERN = r"[a-z0-9](?:[a-z0-9]|-(?=[a-z0-9])){2,62}"
_SQL_URL = re.compile(SQL_URL_PATTERN)
_SQL_DB = re.compile(SQL_DB_PATTERN)
_AZURE_STORAGE = re.compile(AZURE_STORAGE_PATTERN)
_AZURE_CONTAINER = re.compile(AZURE_CONTAINER_PATTERN)


def _checked(value: Any, pattern, what: str) -> str:
    if not isinstance(value, str) or not pattern.fullmatch(value):
        raise UnsafeValueError(f"{what} refused: expected {pattern.pattern}")
    return value


def check_sql_url(value: Any) -> str:
    """`<schema>://<host>`, without port, path, query or credentials (the port has its own field)."""
    return _checked(value, _SQL_URL, "url SQL")


def sql_url_parts(value: str) -> tuple:
    """(scheme, host) of an already validated URL."""
    match = _SQL_URL.fullmatch(check_sql_url(value))
    return match.group(1), match.group(2)


def check_sql_db(value: Any) -> str:
    return _checked(value, _SQL_DB, "base SQL")


def check_azure_storage(value: Any) -> str:
    return _checked(value, _AZURE_STORAGE, "Azure storage account")


def check_azure_container(value: Any) -> str:
    return _checked(value, _AZURE_CONTAINER, "Azure container")


# --- Connectors of lot L07 (2026-10-10): SFTP, HDFS, REST API, Iceberg, CDC ------------------
#
# Same rules as for SQL: the destination has a CLOSED form (the secret is tied to its host
# by graal-api), and the messages never quote the received value when it may be a secret.

HOST_PATTERN = r"[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?"
SSH_FINGERPRINT_PATTERN = r"SHA256:[A-Za-z0-9+/]{43}"
HTTP_BASE_URL_PATTERN = r"(https?)://(" + HOST_PATTERN + r")(?::([0-9]{1,5}))?"
HTTP_PATH_PATTERN = r"/[A-Za-z0-9._~%/+,;=@:!$*'()-]{0,1023}"
HTTP_HEADER_PATTERN = r"[A-Za-z0-9-]{1,64}"
DOTTED_PATH_PATTERN = r"[A-Za-z0-9_-]{1,128}(?:\.[A-Za-z0-9_-]{1,128}){0,15}"
_HOST = re.compile(HOST_PATTERN)
_SSH_FINGERPRINT = re.compile(SSH_FINGERPRINT_PATTERN)
_HTTP_BASE_URL = re.compile(HTTP_BASE_URL_PATTERN)
_HTTP_PATH = re.compile(HTTP_PATH_PATTERN)
_HTTP_HEADER = re.compile(HTTP_HEADER_PATTERN)
_DOTTED_PATH = re.compile(DOTTED_PATH_PATTERN)
_PATH_FORBIDDEN = re.compile(r"[\x00-\x1f\x7f?#\\]")
# Headers that a "header" authentication cannot carry: they change the transport.
FORBIDDEN_HEADERS = frozenset(
    {"host", "content-length", "transfer-encoding", "connection", "cookie", "te"}
)

# Default ports of the DBMSs (§1): an absent `port` takes them.
SQL_DEFAULT_PORTS = {
    "postgresql": 5432,
    "mysql": 3306,
    "mariadb": 3306,
    "sqlserver": 1433,
    "oracle": 1521,
}


def check_host(value: Any, what: str = "host") -> str:
    """Host name or IPv4 address: same allow list as the host of a SQL URL."""
    return _checked(value, _HOST, what)


def check_port_number(value: Any, what: str = "port") -> int:
    """Integer port 1..65535 (a boolean is not a port)."""
    if isinstance(value, bool) or not isinstance(value, int) or not 1 <= value <= 65535:
        raise UnsafeValueError(f"{what} refused: expected an integer from 1 to 65535")
    return value


def check_ssh_fingerprint(value: Any) -> str:
    """Fingerprint of an SSH host key in OpenSSH format: `SHA256:<43 base64 characters>`."""
    return _checked(value, _SSH_FINGERPRINT, "SSH host key fingerprint")


def check_http_base_url(value: Any) -> str:
    """`http(s)://<host>(:<port>)?`: no path, query or credentials."""
    value = _checked(value, _HTTP_BASE_URL, "base_url HTTP")
    port = _HTTP_BASE_URL.fullmatch(value).group(3)
    if port is not None and not 1 <= int(port) <= 65535:
        raise UnsafeValueError("HTTP base_url refused: port outside 1..65535")
    return value


def http_base_url_parts(value: str) -> tuple:
    """(scheme, host, port) of an already validated base_url; default port 443 / 80."""
    match = _HTTP_BASE_URL.fullmatch(check_http_base_url(value))
    scheme, host, port = match.group(1), match.group(2), match.group(3)
    return scheme, host, int(port) if port else (443 if scheme == "https" else 80)


def check_http_path(value: Any) -> str:
    """API path: starts with "/", safe characters, no ".." and no "//"."""
    value = _checked(value, _HTTP_PATH, "HTTP path")
    if ".." in value.split("/") or "//" in value or "://" in value:
        raise UnsafeValueError("HTTP path refused: no '..', no '//', no scheme")
    return value


def check_http_header(value: Any) -> str:
    value = _checked(value, _HTTP_HEADER, "HTTP header name")
    if value.lower() in FORBIDDEN_HEADERS:
        raise UnsafeValueError("HTTP header name refused: transport header")
    return value


def check_dotted_path(value: Any, what: str = "dotted path") -> str:
    """Dotted path `a.b.c` in a JSON response (safe identifiers)."""
    return _checked(value, _DOTTED_PATH, what)


def check_remote_path(value: Any, what: str = "path") -> str:
    """Path of a remote file (SFTP, HDFS): no "..", scheme, "?", "#",
    backslash or control character (they would change the fsspec or WebHDFS URL)."""
    text = _text(value)
    if (
        not text
        or len(text) > 1024
        or _PATH_FORBIDDEN.search(text)
        or "://" in text
        or ".." in text.split("/")
    ):
        raise UnsafeValueError(
            f"{what} refused: no '..', scheme, '?', '#', backslash or "
            "control character (1 to 1024 characters)"
        )
    return text


# --- Non-SQL managed stores (ADR 0120, 2026-11-14): Neo4j, Qdrant, Milvus, OpenSearch --------
#
# The DAG only carries the id (UUID) of a CONNECTION of the project: no host, port, user, or
# secret. graal-api binds each cited connection to the job (implicit binding, ADR 0109) and sets in the
# pod the variables `<PREFIX>_BASE_URL`, `_HOST`, `_PORT`, `_USER`, `_PASSWORD`, `_SSLROOTCERT`, where
# `<PREFIX>` = `connection_env_prefix(id)`. The names (labels, collections, indexes, fields) have a
# CLOSED form: they go into a URL, a Cypher or a Milvus expression built by the
# runtime module, which revalidates them.

CONNECTION_ID_PATTERN = (
    r"[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"
)
CONNECTION_ENV_PREFIX = "LOWCODE_CONN_"
# Same constraint as graal-api on a binding prefix (ADR 0109).
CONNECTION_ENV_PATTERN = r"[A-Z][A-Z0-9_]{0,47}"
# Neo4j labels, relationship types and properties; Milvus fields; id and vector columns.
DATASTORE_NAME_PATTERN = r"[A-Za-z_][A-Za-z0-9_]{0,127}"
# Qdrant payload field or OpenSearch document field: dotted path of simple names.
DATASTORE_FIELD_PATH_PATTERN = (
    r"[A-Za-z_][A-Za-z0-9_]{0,127}(?:\.[A-Za-z_][A-Za-z0-9_]{0,127}){0,7}"
)
NEO4J_DATABASE_PATTERN = r"[a-z][a-z0-9.-]{2,62}"
QDRANT_COLLECTION_PATTERN = r"[A-Za-z0-9_][A-Za-z0-9_-]{0,254}"
MILVUS_COLLECTION_PATTERN = r"[A-Za-z_][A-Za-z0-9_]{0,254}"
# OpenSearch index: lowercase, no leading "_", "-" or "+", no wildcard or comma.
OPENSEARCH_INDEX_PATTERN = r"[a-z0-9][a-z0-9_-]{0,254}"
_CONNECTION_ID = re.compile(CONNECTION_ID_PATTERN)
_CONNECTION_ENV = re.compile(CONNECTION_ENV_PATTERN)
_DATASTORE_NAME = re.compile(DATASTORE_NAME_PATTERN)
_DATASTORE_FIELD_PATH = re.compile(DATASTORE_FIELD_PATH_PATTERN)
_NEO4J_DATABASE = re.compile(NEO4J_DATABASE_PATTERN)
_QDRANT_COLLECTION = re.compile(QDRANT_COLLECTION_PATTERN)
_MILVUS_COLLECTION = re.compile(MILVUS_COLLECTION_PATTERN)
_OPENSEARCH_INDEX = re.compile(OPENSEARCH_INDEX_PATTERN)


def check_connection_id(value: Any) -> str:
    """The id of a connection of the project: a canonical UUID (8-4-4-4-12), returned in lowercase."""
    return _checked(value, _CONNECTION_ID, "connection id (UUID)").lower()


def connection_env_prefix(connection_id: Any) -> str:
    """Prefix of the variables of a connection bound to the job: `LOWCODE_CONN_<ID>`.

    `<ID>` = the UUID in UPPERCASE, WITHOUT hyphens (32 hexadecimal characters), i.e. 45 characters.
    Contract with graal-api (`ConnectionBindings`, ADR 0109 and 0120): the Java function that sets the
    variables must return the same string for the same UUID — parity test:
    `00000000-0000-4000-8000-00000000abcd` → `LOWCODE_CONN_0000000000004000800000000000ABCD`.
    """
    prefix = (
        CONNECTION_ENV_PREFIX
        + check_connection_id(connection_id).replace("-", "").upper()
    )
    return _checked(prefix, _CONNECTION_ENV, "connection prefix")


def check_datastore_name(value: Any, what: str = "name") -> str:
    """Neo4j label, relationship type or property; Milvus field; id or vector column."""
    return _checked(value, _DATASTORE_NAME, what)


def check_datastore_field(value: Any, what: str = "field") -> str:
    """Qdrant or OpenSearch field: simple name or dotted path of simple names."""
    return _checked(value, _DATASTORE_FIELD_PATH, what)


def check_neo4j_database(value: Any) -> str:
    return _checked(value, _NEO4J_DATABASE, "base Neo4j")


def check_qdrant_collection(value: Any) -> str:
    return _checked(value, _QDRANT_COLLECTION, "collection Qdrant")


def check_milvus_collection(value: Any) -> str:
    return _checked(value, _MILVUS_COLLECTION, "collection Milvus")


def check_opensearch_index(value: Any) -> str:
    return _checked(value, _OPENSEARCH_INDEX, "index OpenSearch")
