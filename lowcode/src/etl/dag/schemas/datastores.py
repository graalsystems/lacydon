# SPDX-License-Identifier: Apache-2.0
"""Nœuds des magasins gérés non SQL (ADR 0120 §4, 2026-11-14) : Neo4j, Qdrant, Milvus, OpenSearch.

Forme FERMÉE, comme les sources du lot L07 :

- le connecteur ne porte que l'id (UUID) d'une connexion du projet (`DatastoreConnectorOptions`) ;
- chaque nom (label, type de relation, propriété, collection, index, champ, colonne) passe une liste
  blanche de `codegen.py` ; aucun Cypher, aucune expression Milvus, aucun DSL OpenSearch libre ;
- un filtre est l'ARBRE d'opérateurs du moteur (`operators.union_filter`), émis comme littéral
  (`py_literal`) et traduit à l'exécution par le module (`graal_runtime.py`), qui échappe ses
  valeurs : jamais interpolé dans le code généré ;
- Pandas et PySpark (par Pandas sur le driver) seulement : les six autres langages refusent EN LE
  NOMMANT (`FrameworkVisitor.check_io`).

Les appels émis (`gr.neo4j_read(...)`, `gr.qdrant_write(...)`…) sont construits ici, toutes les
valeurs passant par `codegen.py` (règle 9 de `lowcode/CLAUDE.md`).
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
# Les références avant de `union_filter` (« AndFilter »…) se résolvent dans CE module.
LOGICAL_FILTERS = (AndFilter, OrFilter, NotFilter)


def _names(values, check, what, empty=True):
    if values is None:
        return None
    if not empty and not values:
        raise UnsafeValueError(f"{what} : liste vide refusée")
    if len(values) > MAX_NAMES:
        raise UnsafeValueError(f"{what} : {MAX_NAMES} noms au plus")
    seen = set()
    for value in values:
        check(value, what)
        if value in seen:
            raise UnsafeValueError(f"{what} : « {value} » en double")
        seen.add(value)
    return values


def _distinct(*named):
    """Colonnes qui doivent être différentes (id, vecteur, source, cible…)."""
    seen = {}
    for role, value in named:
        if value is None:
            continue
        if value in seen:
            raise UnsafeValueError(
                f"« {role} » et « {seen[value]} » désignent la même colonne « {value} »"
            )
        seen[value] = role


# ── Filtre : l'arbre d'opérateurs du moteur ───────────────────────────────────


def filter_nodes(node) -> List:
    """Tous les nœuds de l'arbre (relationnels et logiques), en profondeur."""
    out, stack = [], [node]
    while stack:
        current = stack.pop()
        out.append(current)
        if len(out) > MAX_FILTER_NODES:
            raise UnsafeValueError(f"filtre : {MAX_FILTER_NODES} nœuds au plus")
        condition = getattr(current, "condition", None)
        if condition is not None:
            stack.append(condition)
        stack.extend(getattr(current, "conditions", None) or [])
    return out


def check_filter(tree, check_field, what: str, check_value=None):
    """Valide les champs (`left`) de l'arbre — et ses valeurs si le moteur l'exige."""
    if tree is None:
        return None
    for node in filter_nodes(tree):
        left = getattr(node, "left", None)
        if left is None:
            continue
        check_field(left, f"champ de filtre {what}")
        if check_value is not None:
            for value in node.values():
                check_value(node, value)
    return tree


def filter_py(tree) -> str:
    return "None" if tree is None else py_literal(tree.model_dump(mode="json"))


def _milvus_value(node, value):
    """Une expression Milvus est un TEXTE (construit par le module, valeurs échappées) : ni
    caractère de contrôle, ni joker dans un `like` (Milvus n'a pas d'échappement documenté pour
    « % » et « _ »)."""
    if any(char in _CONTROL for char in value):
        raise UnsafeValueError(
            "valeur de filtre Milvus refusée : caractère de contrôle"
        )
    if node.type.value == "like" and ("%" in value or "_" in value):
        raise UnsafeValueError(
            "valeur de filtre Milvus « like » refusée : ni « % » ni « _ » (jokers de Milvus, "
            "sans échappement documenté)"
        )


# ── Base commune ──────────────────────────────────────────────────────────────


class DatastoreParams(BaseModel, IntVisited):
    """`{type, connector: {type, options: {connection}}, object, structure?}`."""

    structure: Optional[List[Dict[str, str]]] = Field(default=None)

    def accept(self, visitor: IntVisitor):
        visitor.visit(self, self.object)

    def get_schema(self):
        raise UnsafeValueError(
            f"magasin {self.type.value} : le moteur low-code n'a ni l'adresse ni le secret de la "
            "connexion (graal-api les pose dans le pod du run) ; donner la « structure » de la "
            "lecture"
        )

    def required_columns(self) -> List[str]:
        """Colonnes que l'écriture lit dans la trame amont (vérifiées si le schéma est connu)."""
        return []

    def vector_column(self) -> Optional[str]:
        """La colonne de type `vector` qu'exige l'écriture, s'il y en a une."""
        return None

    def dataset_name(self) -> str:
        raise NotImplementedError

    def lineage_dataset(self) -> dict:
        """Jeu OpenLineage : l'hôte n'est connu qu'au run (variables de la liaison), résolu par
        le module d'exécution (`_dataset`)."""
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
        return _names(value, _neo4j_name, "propriétés Neo4j")

    def _require(self, mode_fields, other_fields):
        mode = self.mode.value
        for name in mode_fields:
            if getattr(self, name) is None:
                raise UnsafeValueError(
                    f"Neo4j mode « {mode} » : « {name} » est obligatoire"
                )
        for name in other_fields:
            if getattr(self, name) is not None:
                raise UnsafeValueError(
                    f"Neo4j mode « {mode} » : « {name} » n'a pas de sens ici"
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
    """Mode `nodes` : `MATCH (n:Label)` ; mode `relationships` :
    `MATCH (a:From)-[r:TYPE]->(b:To)`, colonnes `source` (= `a.from_key`), `target` (= `b.to_key`)
    puis les propriétés de la relation."""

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
                        f"lecture Neo4j de relations : « {reserved} » est la colonne de "
                        "l'extrémité, pas une propriété"
                    )
        return self


class Neo4jWriter(Neo4jObject):
    """Mode `nodes` : `UNWIND $rows AS r MERGE (n:Label {key: r.key}) SET n += r.props` ;
    mode `relationships` : `MATCH` des deux extrémités (par `from_key` = colonne
    `source_column`, `to_key` = colonne `target_column`), puis `MERGE` de la relation. Paramétré :
    les valeurs ne sont jamais dans le Cypher."""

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
                        f"Neo4j mode « nodes » : « {name} » n'a pas de sens ici"
                    )
            if self.key in (self.properties or []):
                raise UnsafeValueError(
                    "Neo4j : la clé « key » n'est pas une propriété à poser"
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
                        f"Neo4j : « {column} » est une extrémité, pas une propriété"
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
    """Arguments communs (tous émis, `None` compris : forme d'AST constante)."""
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
    """`POST /collections/{collection}/points/scroll`, page après page (`next_page_offset`)."""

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
        return _names(value, check_datastore_field, "champs Qdrant")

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
    """Collection créée si absente (`vectors.size` = `dimension`, `distance`) ; points écrits par
    lots `PUT /collections/{collection}/points?wait=true`. Clé d'API : en-tête `api-key`."""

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
        return _names(value, check_datastore_name, "charge utile Qdrant")

    @model_validator(mode="after")
    def _distinct_columns(self):
        _distinct(("id_column", self.id_column), ("vector_column", self.vector_column))
        for column in (self.id_column, self.vector_column):
            if column in (self.payload or []):
                raise UnsafeValueError(
                    f"Qdrant : « {column} » ne va pas dans la charge utile"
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
    """`POST /v2/vectordb/entities/query`, paginé sur la clé primaire (`clé > dernière vue`) : la
    fenêtre `offset + limit` ≤ 16 384 de Milvus ne borne pas la lecture."""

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
        return _names(value, check_datastore_name, "champs Milvus")

    @field_validator("filter")
    @classmethod
    def _filter(cls, value):
        return check_filter(value, check_datastore_name, "Milvus", _milvus_value)


class MilvusWriter(BaseModel):
    """Collection créée si absente : clé primaire `id_column` (Int64 si les ids sont entiers,
    VarChar sinon), vecteur `vector_column` (FloatVector de `dimension`), champ dynamique pour les
    autres colonnes, index `index` en métrique `metric`, puis chargée."""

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
    """`POST /{index}/_search`, tri `_id`, pages enchaînées par `search_after`. Filtre traduit en
    requête `bool` (égalité = `term` : exacte, voir l'écriture)."""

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
        return _names(value, check_datastore_field, "champs OpenSearch")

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
    """`POST /_bulk` par lots, puis `_refresh`. Index créé si absent : chaînes en `keyword`
    (sous-champ `<champ>.text` en `text`), et `knn_vector` de `dimension` sur `vector_column`."""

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
                "écriture OpenSearch : « vector_column » et « dimension » vont ensemble"
            )
        if self.mode == OpenSearchWriteMode.UPSERT and self.id_column is None:
            raise UnsafeValueError(
                "écriture OpenSearch « upsert » : « id_column » est obligatoire"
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
