# SPDX-License-Identifier: Apache-2.0
"""Parameters of the non-"file" sources and destinations of lot L07 (2026-10-10).

- `http`: REST API source (read only), paginated, authenticated by secret reference;
- `iceberg`: the tenant's Iceberg table, read and written through graal-api's REST facade;
- `cdc`: logical replication stream of a PostgreSQL table (pgoutput), read in micro-batches.

As elsewhere, no string is code: the visitors emit everything through `codegen.py`.
"""

from typing import Annotated, Dict, List, Literal, Optional, Union

from pydantic import (
    BaseModel,
    ConfigDict,
    Field,
    StrictInt,
    field_validator,
    model_validator,
)

from etl.dag.codegen import (
    UnsafeValueError,
    check_dotted_path,
    check_http_path,
    py_literal,
    py_str,
)
from etl.dag.schemas.connectors import (
    HttpConnector,
    IcebergConnector,
    PostgresCdcConnector,
)
from etl.dag.schemas.enums import IcebergWriteMode, ObjectType
from etl.dag.visitors.interfaces import IntVisited, IntVisitor

MAX_HTTP_PAGES = 10_000
_QUERY_PARAM_MAX = 256


def _query_param(value, what):
    if (
        not isinstance(value, str)
        or not 1 <= len(value) <= _QUERY_PARAM_MAX
        or any(ord(char) < 0x20 or ord(char) == 0x7F for char in value)
    ):
        raise UnsafeValueError(
            f"{what} refused: 1 to {_QUERY_PARAM_MAX} characters, no control characters"
        )
    return value


# ── Pagination ────────────────────────────────────────────────────────────────


class NoPagination(BaseModel):
    model_config = ConfigDict(extra="forbid")
    type: Literal["none"] = "none"


class PagePagination(BaseModel):
    """`?<param>=<start>`, `<start+1>`…; `size_param=size` if given. Stops on an empty page."""

    model_config = ConfigDict(extra="forbid")
    type: Literal["page"] = "page"
    param: str
    start: StrictInt = Field(default=1, ge=0, le=10**9)
    size_param: Optional[str] = None
    size: Optional[StrictInt] = Field(default=None, ge=1, le=100_000)

    @field_validator("param", "size_param")
    @classmethod
    def _names(cls, value, info):
        return None if value is None else _query_param(value, info.field_name)


class OffsetPagination(BaseModel):
    """`?<param>=0&<limit_param>=<limit>`, then `<param>=limit`… Stops on an empty page."""

    model_config = ConfigDict(extra="forbid")
    type: Literal["offset"] = "offset"
    param: str
    limit_param: str
    limit: StrictInt = Field(ge=1, le=100_000)

    @field_validator("param", "limit_param")
    @classmethod
    def _names(cls, value, info):
        return _query_param(value, info.field_name)


class CursorPagination(BaseModel):
    """The cursor of the next page is read at `cursor_path` in the response, sent back as
    `?<param>=…`; stops when it is missing or the page is empty."""

    model_config = ConfigDict(extra="forbid")
    type: Literal["cursor"] = "cursor"
    param: str
    cursor_path: str

    @field_validator("param")
    @classmethod
    def _param(cls, value):
        return _query_param(value, "param")

    @field_validator("cursor_path")
    @classmethod
    def _path(cls, value):
        return check_dotted_path(value, "cursor_path")


class LinkPagination(BaseModel):
    """Header `Link: <…>; rel="next"` (RFC 8288); same host required, otherwise stops."""

    model_config = ConfigDict(extra="forbid")
    type: Literal["link"] = "link"


Pagination = Annotated[
    Union[
        NoPagination, PagePagination, OffsetPagination, CursorPagination, LinkPagination
    ],
    Field(discriminator="type"),
]


class HttpObject(BaseModel):
    model_config = ConfigDict(extra="forbid")

    path: str = Field(description="API path, starting with '/'.")
    params: Dict[str, str] = Field(
        default_factory=dict, description="Query parameters (literals)."
    )
    records_path: Optional[str] = Field(
        default=None,
        description="Dotted path 'a.b.c' to the list of records in each response.",
    )
    pagination: Pagination = Field(default_factory=NoPagination)
    max_pages: StrictInt = Field(default=100, ge=1, le=MAX_HTTP_PAGES)

    @field_validator("path")
    @classmethod
    def _path(cls, value):
        return check_http_path(value)

    @field_validator("params")
    @classmethod
    def _params(cls, value):
        if len(value) > 64:
            raise UnsafeValueError("HTTP params refused: 64 at most")
        for key, item in value.items():
            _query_param(key, "HTTP parameter name")
            if not isinstance(item, str) or len(item) > 4096:
                raise UnsafeValueError(
                    "HTTP parameter value refused: 4096 at most"
                )
        return value

    @field_validator("records_path")
    @classmethod
    def _records_path(cls, value):
        return None if value is None else check_dotted_path(value, "records_path")


class HttpParams(BaseModel, IntVisited):
    """REST API source (read only): `{type: http, connector, object, structure?}`."""

    type: Literal[ObjectType.HTTP] = Field(default=ObjectType.HTTP)
    connector: HttpConnector
    object: HttpObject
    structure: Optional[List[Dict[str, str]]] = Field(default=None)

    def accept(self, visitor: IntVisitor):
        visitor.visit(self, self.object)

    def http_read_py(self) -> str:
        """The `gr.http_read(...)` call: literals through `codegen`, secrets read from the environment."""
        obj = self.object
        return (
            "gr.http_read("
            f"base_url={py_str(self.connector.options.base_url)}, "
            f"path={py_str(obj.path)}, "
            f"params={py_literal(dict(obj.params))}, "
            f"auth={self.connector.options.auth.py()}, "
            f"records_path={py_literal(obj.records_path)}, "
            f"pagination={py_literal(obj.pagination.model_dump(mode='json'))}, "
            f"max_pages={int(obj.max_pages)})"
        )

    def get_schema(self):
        raise UnsafeValueError(
            "http source: the low-code engine does not call the API (reference secret "
            "only); provide the 'structure' of the read"
        )


# ── Iceberg ───────────────────────────────────────────────────────────────────


class IcebergReader(BaseModel):
    model_config = ConfigDict(extra="forbid")
    type: Literal[ObjectType.ICEBERG] = Field(default=ObjectType.ICEBERG)


class IcebergWriter(BaseModel):
    """`append` (default), `overwrite`, or `merge`: upsert on `keys`; an `_op` column
    equal to `d` deletes the matching keys (and `t`, a truncation, empties the table)."""

    model_config = ConfigDict(extra="forbid")
    type: Literal[ObjectType.ICEBERG] = Field(default=ObjectType.ICEBERG)
    mode: IcebergWriteMode = Field(default=IcebergWriteMode.APPEND)
    keys: Optional[List[str]] = Field(default=None, max_length=16)

    @field_validator("keys")
    @classmethod
    def _keys(cls, value):
        if value is None:
            return None
        seen = set()
        for key in value:
            if not isinstance(key, str) or not key:
                raise UnsafeValueError("empty Iceberg key refused")
            if key in seen:
                raise UnsafeValueError(f"duplicate Iceberg key '{key}'")
            seen.add(key)
        return value

    @model_validator(mode="after")
    def _keys_and_mode(self):
        if self.mode == IcebergWriteMode.MERGE and not self.keys:
            raise UnsafeValueError(
                "Iceberg 'merge' write: 'keys' is required"
            )
        if self.mode != IcebergWriteMode.MERGE and self.keys:
            raise UnsafeValueError(
                "Iceberg write: 'keys' only makes sense in 'merge' mode"
            )
        return self


class IcebergParams(BaseModel, IntVisited):
    type: Literal[ObjectType.ICEBERG] = Field(default=ObjectType.ICEBERG)
    connector: IcebergConnector
    structure: Optional[List[Dict[str, str]]] = Field(default=None)

    def accept(self, visitor: IntVisitor):
        visitor.visit(self, self.object)

    def table_py(self) -> str:
        options = self.connector.options
        return (
            f"namespace={py_literal(options.namespace)}, table={py_str(options.table)}"
        )

    def get_schema(self):
        raise UnsafeValueError(
            "iceberg connector: the low-code engine does not have the catalog token; "
            "provide the 'structure' of the read"
        )


class ReadIcebergParams(IcebergParams):
    object: IcebergReader = Field(default_factory=IcebergReader)


class WriteIcebergParams(IcebergParams):
    object: IcebergWriter = Field(default_factory=IcebergWriter)


# ── CDC PostgreSQL ────────────────────────────────────────────────────────────

CDC_COLUMNS = (
    ("_op", "str"),
    ("_lsn", "str"),
    ("_commit_ts", "str"),
    ("_table", "str"),
)


class CdcParams(BaseModel, IntVisited):
    """`{type: cdc, connector: {type: postgresql_cdc, options}, structure?}` (no `object`)."""

    type: Literal[ObjectType.CDC] = Field(default=ObjectType.CDC)
    connector: PostgresCdcConnector
    structure: Optional[List[Dict[str, str]]] = Field(default=None)
    # No object: the task is visited through its connector.
    object: None = None

    def accept(self, visitor: IntVisitor):
        visitor.visit(self, self.connector)

    def get_schema(self):
        raise UnsafeValueError(
            "cdc source: the low-code engine does not have the password (secret reference "
            "only); provide the 'structure' of the read"
        )
