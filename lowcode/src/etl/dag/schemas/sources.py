# SPDX-License-Identifier: Apache-2.0
"""Paramètres des sources et destinations non « fichier » du lot L07 (2026-10-10).

- `http` : source API REST (lecture seulement), paginée, authentifiée par référence de secret ;
- `iceberg` : table Iceberg du locataire, lue et écrite par la façade REST de graal-api ;
- `cdc` : flux de réplication logique d'une table PostgreSQL (pgoutput), lu par micro-lots.

Comme ailleurs, aucune chaîne n'est du code : les visiteurs émettent tout par `codegen.py`.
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
            f"{what} refusé : 1 à {_QUERY_PARAM_MAX} caractères, sans contrôle"
        )
    return value


# ── Pagination ────────────────────────────────────────────────────────────────


class NoPagination(BaseModel):
    model_config = ConfigDict(extra="forbid")
    type: Literal["none"] = "none"


class PagePagination(BaseModel):
    """`?<param>=<start>`, `<start+1>`… ; `size_param=size` si donné. Arrêt sur page vide."""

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
    """`?<param>=0&<limit_param>=<limit>`, puis `<param>=limit`… Arrêt sur page vide."""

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
    """Le curseur de la page suivante est lu à `cursor_path` dans la réponse, renvoyé en
    `?<param>=…` ; arrêt quand il manque ou que la page est vide."""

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
    """En-tête `Link: <…>; rel="next"` (RFC 8288) ; même hôte obligatoire, sinon arrêt."""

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
            raise UnsafeValueError("params HTTP refusés : 64 au plus")
        for key, item in value.items():
            _query_param(key, "nom de paramètre HTTP")
            if not isinstance(item, str) or len(item) > 4096:
                raise UnsafeValueError(
                    "valeur de paramètre HTTP refusée : 4096 au plus"
                )
        return value

    @field_validator("records_path")
    @classmethod
    def _records_path(cls, value):
        return None if value is None else check_dotted_path(value, "records_path")


class HttpParams(BaseModel, IntVisited):
    """Source API REST (lecture seulement) : `{type: http, connector, object, structure?}`."""

    type: Literal[ObjectType.HTTP] = Field(default=ObjectType.HTTP)
    connector: HttpConnector
    object: HttpObject
    structure: Optional[List[Dict[str, str]]] = Field(default=None)

    def accept(self, visitor: IntVisitor):
        visitor.visit(self, self.object)

    def http_read_py(self) -> str:
        """L'appel `gr.http_read(...)` : littéraux par `codegen`, secrets lus dans l'environnement."""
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
            "source http : le moteur low-code n'appelle pas l'API (secret de référence "
            "seulement) ; donner la « structure » de la lecture"
        )


# ── Iceberg ───────────────────────────────────────────────────────────────────


class IcebergReader(BaseModel):
    model_config = ConfigDict(extra="forbid")
    type: Literal[ObjectType.ICEBERG] = Field(default=ObjectType.ICEBERG)


class IcebergWriter(BaseModel):
    """`append` (défaut), `overwrite`, ou `merge` : upsert sur `keys` ; une colonne `_op`
    valant `d` supprime les clés concernées (et `t`, une troncature, vide la table)."""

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
                raise UnsafeValueError("clé Iceberg vide refusée")
            if key in seen:
                raise UnsafeValueError(f"clé Iceberg « {key} » en double")
            seen.add(key)
        return value

    @model_validator(mode="after")
    def _keys_and_mode(self):
        if self.mode == IcebergWriteMode.MERGE and not self.keys:
            raise UnsafeValueError(
                "écriture Iceberg « merge » : « keys » est obligatoire"
            )
        if self.mode != IcebergWriteMode.MERGE and self.keys:
            raise UnsafeValueError(
                "écriture Iceberg : « keys » n'a de sens qu'en mode « merge »"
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
            "connecteur iceberg : le moteur low-code n'a pas le jeton du catalogue ; "
            "donner la « structure » de la lecture"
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
    """`{type: cdc, connector: {type: postgresql_cdc, options}, structure?}` (pas d'`object`)."""

    type: Literal[ObjectType.CDC] = Field(default=ObjectType.CDC)
    connector: PostgresCdcConnector
    structure: Optional[List[Dict[str, str]]] = Field(default=None)
    # Pas d'objet : la tâche se visite par son connecteur.
    object: None = None

    def accept(self, visitor: IntVisitor):
        visitor.visit(self, self.connector)

    def get_schema(self):
        raise UnsafeValueError(
            "source cdc : le moteur low-code n'a pas le mot de passe (référence de secret "
            "seulement) ; donner la « structure » de la lecture"
        )
