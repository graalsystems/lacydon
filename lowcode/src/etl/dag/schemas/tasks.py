# SPDX-License-Identifier: Apache-2.0
from typing import List, Literal, Optional, Union

from pydantic import BaseModel, Field, conlist, field_validator

from etl.dag.codegen import check_task_id
from etl.dag.schemas.datastores import (
    MilvusReadParams,
    MilvusWriteParams,
    Neo4jReadParams,
    Neo4jWriteParams,
    OpenSearchReadParams,
    OpenSearchWriteParams,
    QdrantReadParams,
    QdrantWriteParams,
)
from etl.dag.schemas.enums import TaskType
from etl.dag.schemas.models import RandomForest
from etl.dag.schemas.operators import (
    AndFilter,
    BetweenFilter,
    EqualFilter,
    GreaterOrEqualThanFilter,
    GreaterThanFilter,
    InFilter,
    LessOrEqualThanFilter,
    LessThanFilter,
    LikeFilter,
    NotEqualFilter,
    NotFilter,
    NotNullFilter,
    OrFilter,
)
from etl.dag.schemas.params import (
    AggParams,
    DistinctParams,
    DropParams,
    JoinParams,
    LoadModelParams,
    OrderParams,
    Params,
    PredictModelParams,
    PrintParams,
    ReadFileParams,
    ReadSQLParams,
    RenameParams,
    SaveModelParams,
    WriteFileParams,
    WriteSQLParams,
)
from etl.dag.schemas.quality import ExpectParams, PreviewParams
from etl.dag.schemas.sources import (
    CdcParams,
    HttpParams,
    ReadIcebergParams,
    WriteIcebergParams,
)
from etl.dag.schemas.transforms import (
    BinParams,
    CastParams,
    ComputeParams,
    DateParseParams,
    DatePartParams,
    DeduplicateParams,
    DropNullParams,
    ExplodeParams,
    FillNullParams,
    LimitParams,
    PivotParams,
    RegexParams,
    SampleParams,
    SelectParams,
    StringParams,
    UnionParams,
    UnpivotParams,
    WindowParams,
)
from etl.dag.visitors.interfaces import IntVisited, IntVisitor


class Task(BaseModel, IntVisited):
    """Defines a task in a DAG.

    Attributes
    ----------
    id : str
        Identifier of a task.
    params : Params
        Parameters of a task.

    Methods
    -------
    accept(visitor)
        Visit a task using a specified visitor.
    to_node()
        Returns the information about the task (id and parameters).
    to_edge()
        Gets all the dependencies of the task.
    """

    id: str = Field(
        description="Identifier of the task.",
        title="Task identifier",
    )
    params: Params = Field(
        description="Parameters of the task.",
        title="Task parameters",
    )

    @field_validator("id")
    @classmethod
    def check_id(cls, value: str) -> str:
        """L'id devient un nom de variable du code généré (`df_<id>`) : liste blanche."""
        return check_task_id(value)

    @field_validator("dependency", check_fields=False)
    @classmethod
    def check_dependency(cls, value):
        """Les dépendances désignent des ids de tâche : même liste blanche."""
        for task_id in value or []:
            check_task_id(task_id)
        return value

    def accept(self, visitor: IntVisitor):
        """Visit a task using a specified visitor.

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

    def to_node(self):
        """Return the information about the task (id and parameters).

        Returns
        -------
        str
            Identifier of the task.
        dict
            Parameters/information of the task.
        """
        return self.id, dict(obj=self)

    def to_edge(self):
        """Get all the dependencies of the task.

        Returns
        -------
        list
            Returns a list of tuples with all dependencies of the task.
        """
        return [(dep, self.id) for dep in getattr(self, "dependency", [])]


class DropTask(Task):
    dependency: List[str] = Field(
        description="List of all dependencies of the task.",
        title="Dependency list",
    )
    params: DropParams = Field(
        description="Parameters of the drop task.",
        title="Drop task parameters",
    )
    type: Literal[TaskType.DROP] = Field(
        default=TaskType.DROP,
        description="Type of the drop task.",
        title="Drop task type",
    )


class FilterTask(Task):
    dependency: List[str] = Field(
        description="List of all dependencies of the task.",
        title="Dependency list",
    )
    params: Union[
        GreaterOrEqualThanFilter,
        LessOrEqualThanFilter,
        GreaterThanFilter,
        NotEqualFilter,
        LessThanFilter,
        NotNullFilter,
        BetweenFilter,
        EqualFilter,
        LikeFilter,
        NotFilter,
        AndFilter,
        InFilter,
        OrFilter,
    ] = Field(
        description="Parameters of the filter task.",
        title="Filter task parameters",
    )
    type: Literal[TaskType.FILTER] = Field(
        default=TaskType.FILTER,
        description="Type of the filter task.",
        title="Filter task type",
    )


class JoinTask(Task):
    params: JoinParams = Field(
        description="Parameters of the join task.",
        title="Join task parameters",
    )
    dependency: conlist(str, min_length=2, max_length=2) = Field(
        description="List of all dependencies of the task.",
        title="Dependency list",
    )
    type: Literal[TaskType.JOIN] = Field(
        default=TaskType.JOIN,
        description="Type of the join task.",
        title="Join task type",
    )


class OrderTask(Task):
    dependency: List[str] = Field(
        description="List of all dependencies of the task.",
        title="Dependency list",
    )
    params: OrderParams = Field(
        description="Parameters of the order task.",
        title="Order task parameters",
    )
    type: Literal[TaskType.ORDER] = Field(
        default=TaskType.ORDER,
        description="Type of the order task.",
        title="Order task type",
    )


class RenameTask(Task):
    dependency: List[str] = Field(
        description="List of all dependencies of the task.",
        title="Dependency list",
    )
    params: RenameParams = Field(
        description="Parameters of the rename task.",
        title="Rename task parameters",
    )
    type: Literal[TaskType.RENAME] = Field(
        default=TaskType.RENAME,
        description="Type of the rename task.",
        title="Rename task type",
    )


class DistinctTask(Task):
    dependency: List[str] = Field(
        description="List of all dependencies of the task.",
        title="Dependency list",
    )
    params: DistinctParams = Field(
        description="Parameters of the distinct task.",
        title="Distinct task parameters",
    )
    type: Literal[TaskType.DISTINCT] = Field(
        default=TaskType.DISTINCT,
        description="Type of the distinct task.",
        title="Distinct task type",
    )


class WriteTask(Task):
    id: str
    dependency: List[str] = Field(
        description="List of all dependencies of the task.",
        title="Dependency list",
    )
    type: Literal[TaskType.WRITE] = Field(
        default=TaskType.WRITE,
        description="Type of the write task.",
        title="Write task type",
    )
    params: Union[
        WriteFileParams,
        WriteSQLParams,
        SaveModelParams,
        WriteIcebergParams,
        Neo4jWriteParams,
        QdrantWriteParams,
        MilvusWriteParams,
        OpenSearchWriteParams,
    ] = Field(
        description="Parameters of the write task.",
        title="Write task parameters",
        discriminator="type",
    )


class ReadTask(Task):
    id: str
    type: Literal[TaskType.READ] = Field(
        default=TaskType.READ,
        description="Type of the read task.",
        title="Read task type",
    )
    dependency: Optional[List[str]] = Field(
        default=[],
        description="List of all dependencies of the task (optional).",
        title="Dependency list",
    )
    params: Union[
        ReadFileParams,
        ReadSQLParams,
        LoadModelParams,
        HttpParams,
        ReadIcebergParams,
        CdcParams,
        Neo4jReadParams,
        QdrantReadParams,
        MilvusReadParams,
        OpenSearchReadParams,
    ] = Field(
        description="Parameters of the read task.",
        title="Read task parameters",
        discriminator="type",
    )


class AggTask(Task):
    dependency: List[str] = Field(
        description="List of all dependencies of the task.",
        title="Dependency list",
    )
    type: Literal[TaskType.AGG] = Field(
        default=TaskType.AGG,
        description="Type of the aggregation task.",
        title="Aggregation task type",
    )
    params: AggParams = Field(
        description="Parameters of the aggregation task.",
        title="Aggregation task parameters",
    )


class PrintTask(Task):
    dependency: List[str] = Field(
        description="List of all dependencies of the task.", title="Dependency list"
    )
    type: Literal[TaskType.PRINT] = Field(
        default=TaskType.PRINT,
        description="Type of the printtask.",
        title="Print task type",
    )
    params: Optional[PrintParams] = Field(
        default=None,
        description="Parameters of the print task.",
        title="Print task parameters",
    )


class TrainModelTask(Task):
    dependency: List[str] = Field(
        description="List of all dependencies of the task.",
        title="Dependency list",
    )
    params: Union[RandomForest,] = Field(
        description="List of model to compute.",
        title="Models",
    )
    type: Literal[TaskType.TRAIN_MODEL] = Field(
        default=TaskType.TRAIN_MODEL,
        description="Type of the train model task.",
        title="Train model task type",
    )


class PredictModelTask(Task):
    dependency: List[str] = Field(
        description="List of all dependencies of the task.",
        title="Dependency list",
    )
    params: PredictModelParams = Field(
        description="Parameters for the model prediction.",
        title="Model prediction parameters",
    )
    type: Literal[TaskType.PREDICT_MODEL] = Field(
        default=TaskType.PREDICT_MODEL,
        description="Type of the predict model task.",
        title="Predict model task type",
    )


# ── Préparation de données (2026-09-28) ───────────────────────────────────────
# Une entrée (`dependency` de longueur 1), sauf l'union (2 à 16 entrées).


class SelectTask(Task):
    dependency: conlist(str, min_length=1, max_length=1) = Field(
        description="La tâche d'entrée.",
        title="Dependency list",
    )
    params: SelectParams = Field(
        description="Paramètres de la tâche « sélection de colonnes ».",
        title="SelectTask parameters",
    )
    type: Literal[TaskType.SELECT] = Field(
        default=TaskType.SELECT,
        description="Type de la tâche « sélection de colonnes ».",
        title="SelectTask type",
    )


class UnionTask(Task):
    dependency: conlist(str, min_length=2, max_length=16) = Field(
        description="Tables réunies, par nom de colonne (2 à 16).",
        title="Dependency list",
    )
    params: UnionParams = Field(
        description="Paramètres de la tâche « union ».",
        title="UnionTask parameters",
    )
    type: Literal[TaskType.UNION] = Field(
        default=TaskType.UNION,
        description="Type de la tâche « union ».",
        title="UnionTask type",
    )


class LimitTask(Task):
    dependency: conlist(str, min_length=1, max_length=1) = Field(
        description="La tâche d'entrée.",
        title="Dependency list",
    )
    params: LimitParams = Field(
        description="Paramètres de la tâche « limite ».",
        title="LimitTask parameters",
    )
    type: Literal[TaskType.LIMIT] = Field(
        default=TaskType.LIMIT,
        description="Type de la tâche « limite ».",
        title="LimitTask type",
    )


class SampleTask(Task):
    dependency: conlist(str, min_length=1, max_length=1) = Field(
        description="La tâche d'entrée.",
        title="Dependency list",
    )
    params: SampleParams = Field(
        description="Paramètres de la tâche « échantillon ».",
        title="SampleTask parameters",
    )
    type: Literal[TaskType.SAMPLE] = Field(
        default=TaskType.SAMPLE,
        description="Type de la tâche « échantillon ».",
        title="SampleTask type",
    )


class ComputeTask(Task):
    dependency: conlist(str, min_length=1, max_length=1) = Field(
        description="La tâche d'entrée.",
        title="Dependency list",
    )
    params: ComputeParams = Field(
        description="Paramètres de la tâche « colonne calculée ».",
        title="ComputeTask parameters",
    )
    type: Literal[TaskType.COMPUTE] = Field(
        default=TaskType.COMPUTE,
        description="Type de la tâche « colonne calculée ».",
        title="ComputeTask type",
    )


class CastTask(Task):
    dependency: conlist(str, min_length=1, max_length=1) = Field(
        description="La tâche d'entrée.",
        title="Dependency list",
    )
    params: CastParams = Field(
        description="Paramètres de la tâche « conversion de type ».",
        title="CastTask parameters",
    )
    type: Literal[TaskType.CAST] = Field(
        default=TaskType.CAST,
        description="Type de la tâche « conversion de type ».",
        title="CastTask type",
    )


class FillNullTask(Task):
    dependency: conlist(str, min_length=1, max_length=1) = Field(
        description="La tâche d'entrée.",
        title="Dependency list",
    )
    params: FillNullParams = Field(
        description="Paramètres de la tâche « remplacement des nulls ».",
        title="FillNullTask parameters",
    )
    type: Literal[TaskType.FILL_NULL] = Field(
        default=TaskType.FILL_NULL,
        description="Type de la tâche « remplacement des nulls ».",
        title="FillNullTask type",
    )


class DropNullTask(Task):
    dependency: conlist(str, min_length=1, max_length=1) = Field(
        description="La tâche d'entrée.",
        title="Dependency list",
    )
    params: DropNullParams = Field(
        description="Paramètres de la tâche « suppression des nulls ».",
        title="DropNullTask parameters",
    )
    type: Literal[TaskType.DROP_NULL] = Field(
        default=TaskType.DROP_NULL,
        description="Type de la tâche « suppression des nulls ».",
        title="DropNullTask type",
    )


class PivotTask(Task):
    dependency: conlist(str, min_length=1, max_length=1) = Field(
        description="La tâche d'entrée.",
        title="Dependency list",
    )
    params: PivotParams = Field(
        description="Paramètres de la tâche « pivot ».",
        title="PivotTask parameters",
    )
    type: Literal[TaskType.PIVOT] = Field(
        default=TaskType.PIVOT,
        description="Type de la tâche « pivot ».",
        title="PivotTask type",
    )


class UnpivotTask(Task):
    dependency: conlist(str, min_length=1, max_length=1) = Field(
        description="La tâche d'entrée.",
        title="Dependency list",
    )
    params: UnpivotParams = Field(
        description="Paramètres de la tâche « dépivot ».",
        title="UnpivotTask parameters",
    )
    type: Literal[TaskType.UNPIVOT] = Field(
        default=TaskType.UNPIVOT,
        description="Type de la tâche « dépivot ».",
        title="UnpivotTask type",
    )


class WindowTask(Task):
    dependency: conlist(str, min_length=1, max_length=1) = Field(
        description="La tâche d'entrée.",
        title="Dependency list",
    )
    params: WindowParams = Field(
        description="Paramètres de la tâche « fenêtre ».",
        title="WindowTask parameters",
    )
    type: Literal[TaskType.WINDOW] = Field(
        default=TaskType.WINDOW,
        description="Type de la tâche « fenêtre ».",
        title="WindowTask type",
    )


class ExplodeTask(Task):
    dependency: conlist(str, min_length=1, max_length=1) = Field(
        description="La tâche d'entrée.",
        title="Dependency list",
    )
    params: ExplodeParams = Field(
        description="Paramètres de la tâche « explosion ».",
        title="ExplodeTask parameters",
    )
    type: Literal[TaskType.EXPLODE] = Field(
        default=TaskType.EXPLODE,
        description="Type de la tâche « explosion ».",
        title="ExplodeTask type",
    )


class StringTask(Task):
    dependency: conlist(str, min_length=1, max_length=1) = Field(
        description="La tâche d'entrée.",
        title="Dependency list",
    )
    params: StringParams = Field(
        description="Paramètres de la tâche « opération sur le texte ».",
        title="StringTask parameters",
    )
    type: Literal[TaskType.STRING] = Field(
        default=TaskType.STRING,
        description="Type de la tâche « opération sur le texte ».",
        title="StringTask type",
    )


class DatePartTask(Task):
    dependency: conlist(str, min_length=1, max_length=1) = Field(
        description="La tâche d'entrée.",
        title="Dependency list",
    )
    params: DatePartParams = Field(
        description="Paramètres de la tâche « extraction de date ».",
        title="DatePartTask parameters",
    )
    type: Literal[TaskType.DATE_PART] = Field(
        default=TaskType.DATE_PART,
        description="Type de la tâche « extraction de date ».",
        title="DatePartTask type",
    )


# ── Lot L07 (2026-10-10) : contrôles qualité et aperçu ─────────────────────────


class ExpectTask(Task):
    """Contrôles qualité : passe-plat (la sortie est l'entrée, inchangée)."""

    dependency: conlist(str, min_length=1, max_length=1) = Field(
        description="La tâche d'entrée.",
        title="Dependency list",
    )
    params: ExpectParams = Field(
        description="Contrôles évalués à l'exécution.",
        title="ExpectTask parameters",
    )
    type: Literal[TaskType.EXPECT] = Field(
        default=TaskType.EXPECT,
        description="Type de la tâche « contrôles qualité ».",
        title="ExpectTask type",
    )


class PreviewTask(Task):
    """Aperçu des premières lignes de l'entrée (ligne `GRAAL_PREVIEW`) : passe-plat."""

    dependency: conlist(str, min_length=1, max_length=1) = Field(
        description="La tâche dont on veut l'aperçu.",
        title="Dependency list",
    )
    params: PreviewParams = Field(
        default_factory=PreviewParams,
        description="Nombre de lignes (1 à 500, défaut 100).",
        title="PreviewTask parameters",
    )
    type: Literal[TaskType.PREVIEW] = Field(
        default=TaskType.PREVIEW,
        description="Type de la tâche « aperçu ».",
        title="PreviewTask type",
    )


# ── Lot « fonctions » (2026-10-27) ────────────────────────────────────────────


class DeduplicateTask(Task):
    dependency: conlist(str, min_length=1, max_length=1) = Field(
        description="La tâche d'entrée.",
        title="Dependency list",
    )
    params: DeduplicateParams = Field(
        description="Paramètres de la tâche « dédoublonnage ordonné ».",
        title="DeduplicateTask parameters",
    )
    type: Literal[TaskType.DEDUPLICATE] = Field(
        default=TaskType.DEDUPLICATE,
        description="Type de la tâche « dédoublonnage ordonné ».",
        title="DeduplicateTask type",
    )


class RegexTask(Task):
    dependency: conlist(str, min_length=1, max_length=1) = Field(
        description="La tâche d'entrée.",
        title="Dependency list",
    )
    params: RegexParams = Field(
        description="Paramètres de la tâche « expression régulière ».",
        title="RegexTask parameters",
    )
    type: Literal[TaskType.REGEX] = Field(
        default=TaskType.REGEX,
        description="Type de la tâche « expression régulière ».",
        title="RegexTask type",
    )


class DateParseTask(Task):
    dependency: conlist(str, min_length=1, max_length=1) = Field(
        description="La tâche d'entrée.",
        title="Dependency list",
    )
    params: DateParseParams = Field(
        description="Paramètres de la tâche « lecture de date ».",
        title="DateParseTask parameters",
    )
    type: Literal[TaskType.DATE_PARSE] = Field(
        default=TaskType.DATE_PARSE,
        description="Type de la tâche « lecture de date ».",
        title="DateParseTask type",
    )


class BinTask(Task):
    dependency: conlist(str, min_length=1, max_length=1) = Field(
        description="La tâche d'entrée.",
        title="Dependency list",
    )
    params: BinParams = Field(
        description="Paramètres de la tâche « discrétisation ».",
        title="BinTask parameters",
    )
    type: Literal[TaskType.BIN] = Field(
        default=TaskType.BIN,
        description="Type de la tâche « discrétisation ».",
        title="BinTask type",
    )
