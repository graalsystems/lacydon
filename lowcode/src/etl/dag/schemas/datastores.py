# SPDX-License-Identifier: Apache-2.0
"""Nodes of the non-SQL managed stores (ADR 0120 §4, 2026-11-14): Neo4j, Qdrant, Milvus, OpenSearch.

CLOSED form, like the sources of lot L07:

- the connector only carries the id (UUID) of a connection of the project (`DatastoreConnectorOptions`);
- each name (label, relationship type, property, collection, index, field, column) passes an allow
  list of `codegen.py`; no free Cypher, Milvus expression or OpenSearch DSL;
- a filter is the engine's operator TREE (`operators.union_filter`), emitted as a literal
  (`py_literal`) and translated at run time by the module (`graal_runtime.py`), which escapes its
  values: never interpolated into the generated code;
- Pandas and PySpark (through Pandas on the driver) only: the six other languages refuse BY
  NAMING IT (`FrameworkVisitor.check_io`).

The emitted calls (`gr.neo4j_read(...)`, `gr.qdrant_write(...)`…) are built here, all
values going through `codegen.py` (rule 9 of `lowcode/CLAUDE.md`).
"""

from typing import Dict, List, Literal, Optional

from pydantic import (
    BaseModel,
    ConfigDict,
    Field,
    StrictBool,
    StrictInt,
    field_validator,
    model_validator,
)

from etl.dag.codegen import (
    UnsafeValueError,
    check_datastore_field,
    check_datastore_name,
    check_milvus_collection,
    check_neo4j_database,
    check_opensearch_index,
    check_qdrant_collection,
    py_literal,
    py_str,
)
from etl.dag.schemas.connectors import (
    MilvusConnector,
    Neo4jConnector,
    OpenSearchConnector,
    QdrantConnector,
)
from etl.dag.schemas.enums import (
    MilvusIndex,
    MilvusMetric,
    MilvusWriteMode,
    Neo4jMode,
    ObjectType,
    OpenSearchWriteMode,
    QdrantDistance,
    QdrantWriteMode,
)
from etl.dag.schemas.operators import AndFilter, NotFilter, OrFilter, union_filter
from etl.dag.visitors.interfaces import IntVisited, IntVisitor

DATASTORE_TYPES = (
    ObjectType.NEO4J,
    ObjectType.QDRANT,
    ObjectType.MILVUS,
    ObjectType.OPENSEARCH,
)
MAX_NAMES = 256
MAX_FILTER_NODES = 256
MAX_DIMENSION = 65_536
MAX_BATCH = 10_000
MAX_READ_ROWS = 100_000_000
_CONTROL = {chr(code) for code in range(0x20)} | {"\x7f"}
# The forward references of `union_filter` ("AndFilter"…) are resolved in THIS module.
LOGICAL_FILTERS = (AndFilter, OrFilter, NotFilter)


def _names(values, check, what, empty=True):
    if values is None:
        return None
    if not empty and not values:
        raise UnsafeValueError(f"{what}: empty list refused")
    if len(values) > MAX_NAMES:
        raise UnsafeValueError(f"{what}: {MAX_NAMES} names at most")
    seen = set()
    for value in values:
        check(value, what)
        if value in seen:
            raise UnsafeValueError(f"{what}: '{value}' duplicated")
        seen.add(value)
    return values


def _distinct(*named):
    """Columns that must be different (id, vector, source, target…)."""
    seen = {}
    for role, value in named:
        if value is None:
            continue
        if value in seen:
            raise UnsafeValueError(
                f"“{role}” and “{seen[value]}” designate the same column “{value}”"
            )
        seen[value] = role


# ── Filter: the engine's operator tree ────────────────────────────────────────


def filter_nodes(node) -> List:
    """All the nodes of the tree (relational and logical), depth first."""
    out, stack = [], [node]
    while stack:
        current = stack.pop()
        out.append(current)
        if len(out) > MAX_FILTER_NODES:
            raise UnsafeValueError(f"filter: {MAX_FILTER_NODES} nodes at most")
        condition = getattr(current, "condition", None)
        if condition is not None:
            stack.append(condition)
        stack.extend(getattr(current, "conditions", None) or [])
    return out


def check_filter(tree, check_field, what: str, check_value=None):
    """Validates the fields (`left`) of the tree — and its values if the engine requires it."""
    if tree is None:
        return None
    for node in filter_nodes(tree):
        left = getattr(node, "left", None)
        if left is None:
            continue
        check_field(left, f"{what} filter field")
        if check_value is not None:
            for value in node.values():
                check_value(node, value)
    return tree


def filter_py(tree) -> str:
    return "None" if tree is None else py_literal(tree.model_dump(mode="json"))


def _milvus_value(node, value):
    """A Milvus expression is TEXT (built by the module, values escaped): no
    control character, no wildcard in a `like` (Milvus has no documented escape for
    "%" and "_")."""
    if any(char in _CONTROL for char in value):
        raise UnsafeValueError(
            "Milvus filter value refused: control character"
        )
    if node.type.value == "like" and ("%" in value or "_" in value):
        raise UnsafeValueError(
            "Milvus 'like' filter value refused: neither '%' nor '_' (Milvus wildcards, "
            "no documented escaping)"
        )


# ── Base commune ──────────────────────────────────────────────────────────────


class DatastoreParams(BaseModel, IntVisited):
    """`{type, connector: {type, options: {connection}}, object, structure?}`."""

    structure: Optional[List[Dict[str, str]]] = Field(default=None)

    def accept(self, visitor: IntVisitor):
        visitor.visit(self, self.object)

    def get_schema(self):
        raise UnsafeValueError(
            f"{self.type.value} data store: the low-code engine has neither the address nor the secret of the "
            "connection (graal-api puts them in the run pod); provide the 'structure' of the "
            "read"
        )

    def required_columns(self) -> List[str]:
        """Columns that the write reads from the upstream frame (checked if the schema is known)."""
        return []

    def vector_column(self) -> Optional[str]:
        """The `vector` type column that the write requires, if there is one."""
        return None

    def dataset_name(self) -> str:
        raise NotImplementedError

    def lineage_dataset(self) -> dict:
        """OpenLineage dataset: the host is only known at run time (binding variables), resolved by
        the runtime module (`_dataset`)."""
        return {
            "datastore": {
                "engine": self.type.value,
                "connection": self.connector.options.connection,
                "prefix": self.connector.env_prefix,
                "name": self.dataset_name(),
            }
        }

    def _call(self, function: str, frame: Optional[str], arguments: Dict) -> str:
        head = [self.connector.connection_py()]
        if frame is not None:
            head.append(frame)
        rendered = ", ".join(
            head + [f"{key}={value}" for key, value in arguments.items()]
        )
        return f"gr.{function}({rendered})"


# ── Neo4j ─────────────────────────────────────────────────────────────────────


def _neo4j_name(value, what):
    return check_datastore_name(value, what)


class Neo4jObject(BaseModel):
    model_config = ConfigDict(extra="forbid")
    type: Literal[ObjectType.NEO4J] = Field(default=ObjectType.NEO4J)
    database: str = Field(default="neo4j", description="Database (default 'neo4j').")
    mode: Neo4jMode = Field(default=Neo4jMode.NODES)
    label: Optional[str] = Field(default=None, description="Node label (mode nodes).")
    relationship: Optional[str] = Field(
        default=None, description="Relationship type (mode relationships)."
    )
    from_label: Optional[str] = None
    from_key: Optional[str] = Field(
        default=None, description="Property identifying the start node."
    )
    to_label: Optional[str] = None
    to_key: Optional[str] = Field(
        default=None, description="Property identifying the end node."
    )
    properties: Optional[List[str]] = Field(
        default=None, description="Properties read or written (default: all)."
    )

    @field_validator("database")
    @classmethod
    def _database(cls, value):
        return check_neo4j_database(value)

    @field_validator(
        "label", "relationship", "from_label", "from_key", "to_label", "to_key"
    )
    @classmethod
    def _identifier(cls, value, info):
        return None if value is None else _neo4j_name(value, f"Neo4j {info.field_name}")

    @field_validator("properties")
    @classmethod
    def _properties(cls, value):
        return _names(value, _neo4j_name, "Neo4j properties")

    def _require(self, mode_fields, other_fields):
        mode = self.mode.value
        for name in mode_fields:
            if getattr(self, name) is None:
                raise UnsafeValueError(
                    f"Neo4j mode '{mode}': '{name}' is required"
                )
        for name in other_fields:
            if getattr(self, name) is not None:
                raise UnsafeValueError(
                    f"Neo4j mode '{mode}': '{name}' makes no sense here"
                )

    def check_mode(self, node_fields, relationship_fields):
        if self.mode == Neo4jMode.NODES:
            self._require(node_fields, relationship_fields)
        else:
            self._require(relationship_fields, node_fields)

    def dataset_name(self) -> str:
        if self.mode == Neo4jMode.NODES:
            return f"{self.database}.{self.label}"
        return f"{self.database}.{self.from_label}-{self.relationship}->{self.to_label}"


class Neo4jReader(Neo4jObject):
    """In `nodes` mode: `MATCH (n:Label)`; `relationships` mode:
    `MATCH (a:From)-[r:TYPE]->(b:To)`, columns `source` (= `a.from_key`), `target` (= `b.to_key`)
    then the properties of the relationship."""

    limit: Optional[StrictInt] = Field(default=None, ge=1, le=MAX_READ_ROWS)

    @model_validator(mode="after")
    def _mode(self):
        self.check_mode(
            ("label",), ("relationship", "from_label", "from_key", "to_label", "to_key")
        )
        if self.mode == Neo4jMode.RELATIONSHIPS:
            for reserved in ("source", "target"):
                if reserved in (self.properties or []):
                    raise UnsafeValueError(
                        f"Neo4j relationship read: '{reserved}' is the column of the "
                        "endpoint, not a property"
                    )
        return self


class Neo4jWriter(Neo4jObject):
    """In `nodes` mode: `UNWIND $rows AS r MERGE (n:Label {key: r.key}) SET n += r.props`;
    `relationships` mode: `MATCH` of both ends (by `from_key` = column
    `source_column`, `to_key` = column `target_column`), then `MERGE` of the relationship. Parameterized:
    the values are never in the Cypher."""

    key: Optional[str] = Field(
        default=None, description="Merge key (property and column), mode nodes."
    )
    source_column: Optional[str] = Field(
        default=None, description="Column of the start node key (default 'source')."
    )
    target_column: Optional[str] = Field(
        default=None, description="Column of the end node key (default 'target')."
    )
    batch_size: StrictInt = Field(default=1000, ge=1, le=MAX_BATCH)
    create_constraint: StrictBool = Field(
        default=False,
        description="Create the uniqueness constraint(s) on the merge key(s) if missing.",
    )

    @field_validator("key", "source_column", "target_column")
    @classmethod
    def _columns(cls, value, info):
        return None if value is None else _neo4j_name(value, f"Neo4j {info.field_name}")

    @model_validator(mode="after")
    def _mode(self):
        relationship_fields = (
            "relationship",
            "from_label",
            "from_key",
            "to_label",
            "to_key",
        )
        self.check_mode(("label", "key"), relationship_fields)
        if self.mode == Neo4jMode.NODES:
            for name in ("source_column", "target_column"):
                if getattr(self, name) is not None:
                    raise UnsafeValueError(
                        f"Neo4j mode 'nodes': '{name}' makes no sense here"
                    )
            if self.key in (self.properties or []):
                raise UnsafeValueError(
                    "Neo4j: the key 'key' is not a property to set"
                )
        else:
            if self.source_column is None:
                self.source_column = "source"
            if self.target_column is None:
                self.target_column = "target"
            _distinct(
                ("source_column", self.source_column),
                ("target_column", self.target_column),
            )
            for column in (self.source_column, self.target_column):
                if column in (self.properties or []):
                    raise UnsafeValueError(
                        f"Neo4j: '{column}' is an endpoint, not a property"
                    )
        return self

    def columns(self) -> List[str]:
        keys = (
            [self.key]
            if self.mode == Neo4jMode.NODES
            else [self.source_column, self.target_column]
        )
        return keys + list(self.properties or [])


def _neo4j_shape(obj) -> Dict[str, str]:
    """Common arguments (all emitted, `None` included: constant AST shape)."""
    return {
        "database": py_str(obj.database),
        "mode": py_str(obj.mode.value),
        "label": py_literal(obj.label),
        "relationship": py_literal(obj.relationship),
        "from_label": py_literal(obj.from_label),
        "from_key": py_literal(obj.from_key),
        "to_label": py_literal(obj.to_label),
        "to_key": py_literal(obj.to_key),
        "properties": py_literal(obj.properties),
    }


class Neo4jParams(DatastoreParams):
    type: Literal[ObjectType.NEO4J] = Field(default=ObjectType.NEO4J)
    connector: Neo4jConnector

    def dataset_name(self) -> str:
        return self.object.dataset_name()


class Neo4jReadParams(Neo4jParams):
    object: Neo4jReader

    def read_py(self) -> str:
        arguments = _neo4j_shape(self.object)
        arguments["limit"] = py_literal(self.object.limit)
        return self._call("neo4j_read", None, arguments)


class Neo4jWriteParams(Neo4jParams):
    object: Neo4jWriter

    def required_columns(self) -> List[str]:
        return self.object.columns()

    def write_py(self, frame: str) -> str:
        obj = self.object
        arguments = _neo4j_shape(obj)
        arguments.update(
            key=py_literal(obj.key),
            source_column=py_literal(obj.source_column),
            target_column=py_literal(obj.target_column),
            batch_size=str(int(obj.batch_size)),
            create_constraint=py_literal(obj.create_constraint),
        )
        return self._call("neo4j_write", frame, arguments)


# ── Qdrant ────────────────────────────────────────────────────────────────────


class QdrantReader(BaseModel):
    """`POST /collections/{collection}/points/scroll`, page after page (`next_page_offset`)."""

    model_config = ConfigDict(extra="forbid")
    type: Literal[ObjectType.QDRANT] = Field(default=ObjectType.QDRANT)
    collection: str
    with_vectors: StrictBool = Field(default=False)
    fields: Optional[List[str]] = Field(
        default=None, description="Payload fields read (default: all)."
    )
    filter: Optional[union_filter] = Field(
        default=None, description="Filter tree (the engine's operators)."
    )
    limit: Optional[StrictInt] = Field(default=None, ge=1, le=MAX_READ_ROWS)
    id_column: str = Field(default="id", description="Column receiving the point id.")
    vector_column: str = Field(
        default="vector", description="Column receiving the vector (with_vectors)."
    )

    @field_validator("collection")
    @classmethod
    def _collection(cls, value):
        return check_qdrant_collection(value)

    @field_validator("fields")
    @classmethod
    def _fields(cls, value):
        return _names(value, check_datastore_field, "fields Qdrant")

    @field_validator("id_column", "vector_column")
    @classmethod
    def _columns(cls, value, info):
        return check_datastore_name(value, f"Qdrant {info.field_name}")

    @field_validator("filter")
    @classmethod
    def _filter(cls, value):
        return check_filter(value, check_datastore_field, "Qdrant")

    @model_validator(mode="after")
    def _distinct_columns(self):
        _distinct(("id_column", self.id_column), ("vector_column", self.vector_column))
        return self


class QdrantWriter(BaseModel):
    """Collection created if absent (`vectors.size` = `dimension`, `distance`); points written in
    batches with `PUT /collections/{collection}/points?wait=true`. API key: `api-key` header."""

    model_config = ConfigDict(extra="forbid")
    type: Literal[ObjectType.QDRANT] = Field(default=ObjectType.QDRANT)
    collection: str
    id_column: str = Field(description="Point id column: unsigned integer or UUID.")
    vector_column: str = Field(description="Vector column (type 'vector').")
    dimension: StrictInt = Field(ge=1, le=MAX_DIMENSION)
    distance: QdrantDistance = Field(default=QdrantDistance.COSINE)
    replication_factor: Optional[StrictInt] = Field(
        default=None,
        ge=1,
        le=16,
        description="Copies of each shard at creation (default: the store's).",
    )
    mode: QdrantWriteMode = Field(default=QdrantWriteMode.UPSERT)
    payload: Optional[List[str]] = Field(
        default=None, description="Columns stored as payload (default: all others)."
    )
    batch_size: StrictInt = Field(default=256, ge=1, le=MAX_BATCH)

    @field_validator("collection")
    @classmethod
    def _collection(cls, value):
        return check_qdrant_collection(value)

    @field_validator("id_column", "vector_column")
    @classmethod
    def _columns(cls, value, info):
        return check_datastore_name(value, f"Qdrant {info.field_name}")

    @field_validator("payload")
    @classmethod
    def _payload(cls, value):
        return _names(value, check_datastore_name, "Qdrant payload")

    @model_validator(mode="after")
    def _distinct_columns(self):
        _distinct(("id_column", self.id_column), ("vector_column", self.vector_column))
        for column in (self.id_column, self.vector_column):
            if column in (self.payload or []):
                raise UnsafeValueError(
                    f"Qdrant: '{column}' does not go into the payload"
                )
        return self


class QdrantParams(DatastoreParams):
    type: Literal[ObjectType.QDRANT] = Field(default=ObjectType.QDRANT)
    connector: QdrantConnector

    def dataset_name(self) -> str:
        return self.object.collection


class QdrantReadParams(QdrantParams):
    object: QdrantReader

    def read_py(self) -> str:
        obj = self.object
        return self._call(
            "qdrant_read",
            None,
            {
                "collection": py_str(obj.collection),
                "with_vectors": py_literal(obj.with_vectors),
                "fields": py_literal(obj.fields),
                "filter": filter_py(obj.filter),
                "limit": py_literal(obj.limit),
                "id_column": py_str(obj.id_column),
                "vector_column": py_str(obj.vector_column),
            },
        )


class QdrantWriteParams(QdrantParams):
    object: QdrantWriter

    def required_columns(self) -> List[str]:
        obj = self.object
        return [obj.id_column, obj.vector_column, *(obj.payload or [])]

    def vector_column(self) -> Optional[str]:
        return self.object.vector_column

    def write_py(self, frame: str) -> str:
        obj = self.object
        return self._call(
            "qdrant_write",
            frame,
            {
                "collection": py_str(obj.collection),
                "id_column": py_str(obj.id_column),
                "vector_column": py_str(obj.vector_column),
                "dimension": str(int(obj.dimension)),
                "distance": py_str(obj.distance.value),
                "replication_factor": py_literal(obj.replication_factor),
                "mode": py_str(obj.mode.value),
                "payload": py_literal(obj.payload),
                "batch_size": str(int(obj.batch_size)),
            },
        )


# ── Milvus ────────────────────────────────────────────────────────────────────


class MilvusReader(BaseModel):
    """`POST /v2/vectordb/entities/query`, paginated on the primary key (`key > last seen`): the
    Milvus `offset + limit` ≤ 16,384 window does not bound the read."""

    model_config = ConfigDict(extra="forbid")
    type: Literal[ObjectType.MILVUS] = Field(default=ObjectType.MILVUS)
    collection: str
    output_fields: Optional[List[str]] = Field(
        default=None, description="Fields read (default: all, '*')."
    )
    filter: Optional[union_filter] = Field(
        default=None,
        description="Filter tree, turned into an escaped Milvus expression at run time.",
    )
    limit: StrictInt = Field(default=10_000, ge=1, le=MAX_READ_ROWS)

    @field_validator("collection")
    @classmethod
    def _collection(cls, value):
        return check_milvus_collection(value)

    @field_validator("output_fields")
    @classmethod
    def _fields(cls, value):
        return _names(value, check_datastore_name, "fields Milvus")

    @field_validator("filter")
    @classmethod
    def _filter(cls, value):
        return check_filter(value, check_datastore_name, "Milvus", _milvus_value)


class MilvusWriter(BaseModel):
    """Collection created if absent: primary key `id_column` (Int64 if the ids are integers,
    VarChar otherwise), vector `vector_column` (FloatVector of `dimension`), dynamic field for the
    other columns, index `index` with metric `metric`, then loaded."""

    model_config = ConfigDict(extra="forbid")
    type: Literal[ObjectType.MILVUS] = Field(default=ObjectType.MILVUS)
    collection: str
    id_column: str
    vector_column: str
    dimension: StrictInt = Field(ge=1, le=32_768)
    metric: MilvusMetric = Field(default=MilvusMetric.COSINE)
    index: MilvusIndex = Field(default=MilvusIndex.AUTOINDEX)
    mode: MilvusWriteMode = Field(default=MilvusWriteMode.UPSERT)
    batch_size: StrictInt = Field(default=500, ge=1, le=MAX_BATCH)

    @field_validator("collection")
    @classmethod
    def _collection(cls, value):
        return check_milvus_collection(value)

    @field_validator("id_column", "vector_column")
    @classmethod
    def _columns(cls, value, info):
        return check_datastore_name(value, f"Milvus {info.field_name}")

    @model_validator(mode="after")
    def _distinct_columns(self):
        _distinct(("id_column", self.id_column), ("vector_column", self.vector_column))
        return self


class MilvusParams(DatastoreParams):
    type: Literal[ObjectType.MILVUS] = Field(default=ObjectType.MILVUS)
    connector: MilvusConnector

    def dataset_name(self) -> str:
        return self.object.collection


class MilvusReadParams(MilvusParams):
    object: MilvusReader

    def read_py(self) -> str:
        obj = self.object
        return self._call(
            "milvus_read",
            None,
            {
                "collection": py_str(obj.collection),
                "output_fields": py_literal(obj.output_fields),
                "filter": filter_py(obj.filter),
                "limit": str(int(obj.limit)),
            },
        )


class MilvusWriteParams(MilvusParams):
    object: MilvusWriter

    def required_columns(self) -> List[str]:
        return [self.object.id_column, self.object.vector_column]

    def vector_column(self) -> Optional[str]:
        return self.object.vector_column

    def write_py(self, frame: str) -> str:
        obj = self.object
        return self._call(
            "milvus_write",
            frame,
            {
                "collection": py_str(obj.collection),
                "id_column": py_str(obj.id_column),
                "vector_column": py_str(obj.vector_column),
                "dimension": str(int(obj.dimension)),
                "metric": py_str(obj.metric.value),
                "index": py_str(obj.index.value),
                "mode": py_str(obj.mode.value),
                "batch_size": str(int(obj.batch_size)),
            },
        )


# ── OpenSearch ────────────────────────────────────────────────────────────────


class OpenSearchReader(BaseModel):
    """`POST /{index}/_search`, sorted on `_id`, pages chained with `search_after`. Filter translated into
    a `bool` query (equality = `term`: exact, see the write)."""

    model_config = ConfigDict(extra="forbid")
    type: Literal[ObjectType.OPENSEARCH] = Field(default=ObjectType.OPENSEARCH)
    index: str
    fields: Optional[List[str]] = Field(
        default=None, description="Source fields read (default: all)."
    )
    filter: Optional[union_filter] = Field(default=None)
    limit: Optional[StrictInt] = Field(default=None, ge=1, le=MAX_READ_ROWS)
    id_column: Optional[str] = Field(
        default=None, description="Column receiving the document '_id' (optional)."
    )

    @field_validator("index")
    @classmethod
    def _index(cls, value):
        return check_opensearch_index(value)

    @field_validator("fields")
    @classmethod
    def _fields(cls, value):
        return _names(value, check_datastore_field, "fields OpenSearch")

    @field_validator("id_column")
    @classmethod
    def _id_column(cls, value):
        return (
            None
            if value is None
            else check_datastore_name(value, "OpenSearch id_column")
        )

    @field_validator("filter")
    @classmethod
    def _filter(cls, value):
        return check_filter(value, check_datastore_field, "OpenSearch")


class OpenSearchWriter(BaseModel):
    """`POST /_bulk` in batches, then `_refresh`. Index created if missing: strings as `keyword`
    (`<field>.text` sub-field as `text`), and a `knn_vector` of `dimension` on `vector_column`."""

    model_config = ConfigDict(extra="forbid")
    type: Literal[ObjectType.OPENSEARCH] = Field(default=ObjectType.OPENSEARCH)
    index: str
    id_column: Optional[str] = Field(
        default=None, description="Column giving the document '_id' (optional)."
    )
    mode: OpenSearchWriteMode = Field(default=OpenSearchWriteMode.INDEX)
    vector_column: Optional[str] = Field(
        default=None, description="Vector column mapped as knn_vector (optional)."
    )
    dimension: Optional[StrictInt] = Field(default=None, ge=1, le=16_000)
    batch_size: StrictInt = Field(default=500, ge=1, le=MAX_BATCH)

    @field_validator("index")
    @classmethod
    def _index(cls, value):
        return check_opensearch_index(value)

    @field_validator("id_column", "vector_column")
    @classmethod
    def _columns(cls, value, info):
        return (
            None
            if value is None
            else check_datastore_name(value, f"OpenSearch {info.field_name}")
        )

    @model_validator(mode="after")
    def _consistency(self):
        if (self.vector_column is None) != (self.dimension is None):
            raise UnsafeValueError(
                "OpenSearch write: 'vector_column' and 'dimension' go together"
            )
        if self.mode == OpenSearchWriteMode.UPSERT and self.id_column is None:
            raise UnsafeValueError(
                "OpenSearch 'upsert' write: 'id_column' is required"
            )
        _distinct(("id_column", self.id_column), ("vector_column", self.vector_column))
        return self


class OpenSearchParams(DatastoreParams):
    type: Literal[ObjectType.OPENSEARCH] = Field(default=ObjectType.OPENSEARCH)
    connector: OpenSearchConnector

    def dataset_name(self) -> str:
        return self.object.index


class OpenSearchReadParams(OpenSearchParams):
    object: OpenSearchReader

    def read_py(self) -> str:
        obj = self.object
        return self._call(
            "opensearch_read",
            None,
            {
                "index": py_str(obj.index),
                "fields": py_literal(obj.fields),
                "filter": filter_py(obj.filter),
                "limit": py_literal(obj.limit),
                "id_column": py_literal(obj.id_column),
            },
        )


class OpenSearchWriteParams(OpenSearchParams):
    object: OpenSearchWriter

    def required_columns(self) -> List[str]:
        obj = self.object
        return [c for c in (obj.id_column, obj.vector_column) if c is not None]

    def vector_column(self) -> Optional[str]:
        return self.object.vector_column

    def write_py(self, frame: str) -> str:
        obj = self.object
        return self._call(
            "opensearch_write",
            frame,
            {
                "index": py_str(obj.index),
                "id_column": py_literal(obj.id_column),
                "mode": py_str(obj.mode.value),
                "vector_column": py_literal(obj.vector_column),
                "dimension": py_literal(obj.dimension),
                "batch_size": str(int(obj.batch_size)),
            },
        )


READERS = (Neo4jReader, QdrantReader, MilvusReader, OpenSearchReader)
WRITERS = (Neo4jWriter, QdrantWriter, MilvusWriter, OpenSearchWriter)
