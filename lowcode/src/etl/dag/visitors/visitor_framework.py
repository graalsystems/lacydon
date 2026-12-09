# SPDX-License-Identifier: Apache-2.0
import logging
from typing import List

from multipledispatch import dispatch  # type: ignore[import]

from etl.custom_exceptions import InternalError, UnsupportedTaskError
from etl.dag import sql_dialects
from etl.dag.schemas.datastores import DATASTORE_TYPES
from etl.dag.schemas.enums import (
    ColumnType,
    ConnectorType,
    FileType,
    LanguageType,
    ObjectType,
)
from etl.dag.schemas.tasks import (
    AggTask,
    BinTask,
    CastTask,
    ComputeTask,
    DateParseTask,
    DatePartTask,
    DeduplicateTask,
    DistinctTask,
    DropNullTask,
    DropTask,
    ExpectTask,
    ExplodeTask,
    FillNullTask,
    FilterTask,
    JoinTask,
    LimitTask,
    OrderTask,
    PivotTask,
    PredictModelTask,
    PreviewTask,
    PrintTask,
    ReadTask,
    RegexTask,
    RenameTask,
    SampleTask,
    SelectTask,
    StringTask,
    TrainModelTask,
    UnionTask,
    UnpivotTask,
    WindowTask,
    WriteTask,
)
from etl.dag.visitors.interfaces import IntVisitor

logger = logging.getLogger(__name__)
ok_status_code = 200
ko_status_code = 422


class FrameworkVisitor(IntVisitor):
    def __init__(self, language: LanguageType = None):
        logger.info("Initializing the framework/task compatibility verification")
        self.frameworks_list: List = [
            "flink",
            "java",
            "pyspark",
            "pandas",
            "dask",
            "beam",
            # Exports (2026-10-27) : générés et vérifiés, pas de runtime de run en v1.
            "polars",
            "duckdb",
        ]
        self.language = language

    @dispatch(ReadTask)
    def visit(self, task: ReadTask):
        """Verify the compatible frameworks with the read task.

        Parameters
        ----------
        task : ReadTask
            Task to visit.

        Raises
        ------
        InternalError
            If we use flink with an azure connector.
        """
        self.check_io(task)
        if task.params.connector.type == "azure":
            if self.language == "flink":
                raise InternalError(
                    status_code=ko_status_code,
                    message="It is not possible for Flink to read a file from "
                    "Azure Blob Storage.",
                    task_id=task.id,
                )
            elif "flink" in self.frameworks_list:
                self.frameworks_list.remove("flink")
        elif task.params.connector.type == "sql":
            if self.language == "beam":
                raise InternalError(
                    status_code=ko_status_code,
                    message="It is not possible for Apache Beam to read an Sql"
                    " Database.",
                    task_id=task.id,
                )
            elif "beam" in self.frameworks_list:
                self.frameworks_list.remove("beam")

    @dispatch(TrainModelTask)
    def visit(self, task: TrainModelTask):
        """Verify the compatible frameworks with the train model task.

        Only Pandas and PySpark are available for performing a training task.

        Parameters
        ----------
        task : TrainModelTask
            Task to check.
        """
        if self.language not in [LanguageType.PANDAS, LanguageType.PYSPARK, None]:
            raise InternalError(
                status_code=ko_status_code,
                message=f"Model training only possible with following "
                f"languages: '{LanguageType.PANDAS.value}' and "
                f"'{LanguageType.PYSPARK.value}'.",
                task_id=task.id,
            )
        self.frameworks_list: List = ["pyspark", "pandas"]

    @dispatch(PredictModelTask)
    def visit(self, task: PredictModelTask):
        """Verify the compatible frameworks with the pe model task.

        Only Pandas and PySpark are available for performing a predict task.

        Parameters
        ----------
        task : TrainModelTask
            Task to check.
        """
        if self.language not in [LanguageType.PANDAS, LanguageType.PYSPARK, None]:
            raise InternalError(
                status_code=ko_status_code,
                message=f"Model prediction only possible with following "
                f"languages: '{LanguageType.PANDAS.value}' and "
                f"'{LanguageType.PYSPARK.value}'.",
                task_id=task.id,
            )
        self.frameworks_list: List = ["pyspark", "pandas"]

    @dispatch(FilterTask)
    def visit(self, task: FilterTask):
        """Verify the compatible frameworks with the filter task.

        Parameters
        ----------
        task : FilterTask
            Task to check.
        """
        pass

    @dispatch(PrintTask)
    def visit(self, task: PrintTask):
        """Verify the compatible frameworks with the print task.

        Parameters
        ----------
        task : PrintTask
            Task to check.
        """
        pass

    @dispatch(RenameTask)
    def visit(self, task: RenameTask):
        """Verify the compatible frameworks with the rename task.

        Parameters
        ----------
        task : RenameTask
            Task to check.
        """
        pass

    @dispatch(JoinTask)
    def visit(self, task: JoinTask):
        """Verify the compatible frameworks with the join task.

        Parameters
        ----------
        task : JoinTask
            Task to check.
        """
        pass

    @dispatch(DropTask)
    def visit(self, task: DropTask):
        """Verify the compatible frameworks with the drop task.

        Parameters
        ----------
        task : DropTask
            Task to check.
        """
        pass

    @dispatch(DistinctTask)
    def visit(self, task: DistinctTask):
        """Verify the compatible frameworks with the distinct task.

        Parameters
        ----------
        task : DistinctTask
            Task to check.
        """
        pass

    @dispatch(AggTask)
    def visit(self, task: AggTask):
        """Verify the compatible frameworks with the aggregation task.

        Parameters
        ----------
        task : AggTask
            Task to visit.
        """
        pass

    @dispatch(OrderTask)
    def visit(self, task: OrderTask):
        """Verify the compatible frameworks with the order task.

        Parameters
        ----------
        task : OrderTask
            Task to visit.

        Raises
        ------
        InternalError
            If we use apache_beam with order task.
        """
        if self.language == "beam":
            raise InternalError(
                status_code=ko_status_code,
                message="""Task OrderBy not compatible with Apache_Beam""",
                task_id=task.id,
            )
        elif "beam" in self.frameworks_list:
            self.frameworks_list.remove("beam")

    @dispatch(WriteTask)
    def visit(self, task: WriteTask):
        """Verify the compatible frameworks with the write task.

        Parameters
        ----------
        task : WriteTask
            Task to visit.

        Raises
        ------
        InternalError
            If we use flink with an azure connector.
            If we use flink to write a csv file with a header.
        """
        self.check_io(task)
        if (task.params.object.type == "csv") and task.params.object.header:
            if self.language == "flink":
                raise InternalError(
                    status_code=ko_status_code,
                    message="It is not possible for Flink to write a csv with "
                    "a header.",
                    task_id=task.id,
                )
            elif "flink" in self.frameworks_list:
                self.frameworks_list.remove("flink")
        if task.params.connector.type == "azure" and self.language == "flink":
            raise InternalError(
                status_code=ko_status_code,
                message="It is not possible for flink to write a file into "
                "Azure Blob Storage.",
                task_id=task.id,
            )

    # ── Lot L07 (2026-10-10) : connecteurs, formats, contrôles, aperçu ───────────
    # Pandas et PySpark seulement : les quatre autres langages refusent EN LE NOMMANT.

    OTHERS = ("dask", "beam", "java", "flink", "polars", "duckdb")
    # Exports Polars et DuckDB (2026-10-27) : fichiers CSV et Parquet, en local ou sur S3.
    EXPORTS = ("polars", "duckdb")

    def python_frames_only(self, task, what: str):
        for language in self.OTHERS:
            self.unsupported(
                task,
                language,
                f"{what} is only generated for Pandas and PySpark in this version.",
            )

    def files_only(self, task, what: str):
        for language in self.EXPORTS:
            self.unsupported(
                task,
                language,
                f"{what} is not generated for {language} in this version: the "
                "Polars and DuckDB exports read and write CSV and Parquet files, "
                "locally or on S3.",
            )

    def check_io(self, task):
        params = task.params
        if params.type == ObjectType.MODEL:
            self.files_only(task, "a model (pickle, joblib)")
        elif params.type == ObjectType.SQL:
            self.files_only(task, "a SQL database")
        elif params.type == ObjectType.FILE and params.connector.type not in (
            ConnectorType.LOCAL,
            ConnectorType.S3,
        ):
            self.files_only(task, f"the '{params.connector.type.value}' connector")
        if params.type in (ObjectType.HTTP, ObjectType.ICEBERG, ObjectType.CDC):
            self.python_frames_only(
                task, f"the '{params.type.value}' source/destination"
            )
            return
        if params.type in DATASTORE_TYPES:
            # ADR 0120 (2026-11-14) : REST par le module d'exécution, Pandas et PySpark (driver).
            self.python_frames_only(task, f"the '{params.type.value}' datastore")
            return
        if params.type == ObjectType.FILE:
            if params.connector.type in (ConnectorType.SFTP, ConnectorType.HDFS):
                self.python_frames_only(
                    task, f"the '{params.connector.type.value}' connector"
                )
            if params.object.type in (FileType.SAS7BDAT, FileType.JSON):
                self.python_frames_only(
                    task, f"the '{params.object.type.value}' format"
                )
            return
        if params.type == ObjectType.SQL:
            scheme = sql_dialects.dialect(params.object.url).scheme
            if scheme != "postgresql":
                for language in ("java", "flink"):
                    self.unsupported(
                        task,
                        language,
                        f"the SQL database '{scheme}' is only generated for Pandas and "
                        "PySpark (PostgreSQL only in Java Spark and Flink).",
                    )

    @dispatch(ExpectTask)
    def visit(self, task: ExpectTask):
        self.python_frames_only(task, "quality checks ('expect')")

    @dispatch(PreviewTask)
    def visit(self, task: PreviewTask):
        self.python_frames_only(task, "the step preview ('preview')")

    # ── Préparation de données (2026-09-28) ───────────────────────────────────
    # Refus NOMMÉS : ce que le langage ne sait pas faire est dit ici, à la vérification,
    # plutôt que de produire un code qui ne tournerait pas ou rendrait autre chose.
    # La matrice tâche × langage est dans `lowcode/README.md`.

    def unsupported(self, task, language: str, reason: str):
        """Refuse si `language` est demandé ; sinon le retire des frameworks compatibles."""
        if self.language == language:
            raise UnsupportedTaskError(
                task_type=task.type.value,
                language=language,
                reason=reason,
                task_id=task.id,
            )
        if language in self.frameworks_list:
            self.frameworks_list.remove(language)

    @dispatch(LimitTask)
    def visit(self, task: LimitTask):
        self.unsupported(
            task,
            "beam",
            "a Beam PCollection has no row order, so 'the first n rows' does not "
            "exist (head is order-sensitive in the Beam DataFrame API).",
        )

    @dispatch(WindowTask)
    def visit(self, task: WindowTask):
        self.unsupported(
            task,
            "beam",
            "window functions depend on row order, which the Beam DataFrame API "
            "does not keep.",
        )
        if task.params.function not in ("row_number", "cumulative_sum"):
            self.unsupported(
                task,
                "dask",
                f"'{task.params.function.value}' needs a grouped transform over "
                "ordered partitions that Dask does not provide (row_number and "
                "cumulative_sum are supported).",
            )

    # ── Lot « fonctions » (2026-10-27) ────────────────────────────────────────

    @dispatch(DeduplicateTask)
    def visit(self, task: DeduplicateTask):
        self.unsupported(
            task,
            "beam",
            "keeping the first row of each key depends on row order, which the Beam "
            "DataFrame API does not keep.",
        )

    @dispatch(RegexTask)
    def visit(self, task: RegexTask):
        pass

    @dispatch(DateParseTask)
    def visit(self, task: DateParseTask):
        pass

    @dispatch(BinTask)
    def visit(self, task: BinTask):
        pass

    @dispatch(ExplodeTask)
    def visit(self, task: ExplodeTask):
        self.unsupported(
            task,
            "flink",
            "the Flink Table API has no built-in function that splits a string "
            "into rows (it would need a user-defined table function).",
        )

    @dispatch(SelectTask)
    def visit(self, task: SelectTask):
        pass

    @dispatch(UnionTask)
    def visit(self, task: UnionTask):
        pass

    @dispatch(SampleTask)
    def visit(self, task: SampleTask):
        pass

    @dispatch(ComputeTask)
    def visit(self, task: ComputeTask):
        pass

    @dispatch(CastTask)
    def visit(self, task: CastTask):
        if any(column.type == ColumnType.VECTOR for column in task.params.columns):
            # ADR 0120 : une liste de float32 n'a de traduction que pour Pandas et PySpark.
            self.python_frames_only(task, "a cast to 'vector'")

    @dispatch(FillNullTask)
    def visit(self, task: FillNullTask):
        pass

    @dispatch(DropNullTask)
    def visit(self, task: DropNullTask):
        pass

    @dispatch(PivotTask)
    def visit(self, task: PivotTask):
        pass

    @dispatch(UnpivotTask)
    def visit(self, task: UnpivotTask):
        pass

    @dispatch(StringTask)
    def visit(self, task: StringTask):
        pass

    @dispatch(DatePartTask)
    def visit(self, task: DatePartTask):
        pass

    def check_schemas(self, dag, schemas):
        """Refus que seul le schéma révèle (2026-10-27) : DuckDB confond deux colonnes
        dont les noms ne diffèrent que par la casse."""
        from etl.dag.visitors.schema_hints import case_collision, case_collision_reason

        for task in dag.tasks:
            pair = case_collision(schemas.get(task.id))
            if pair is not None:
                self.unsupported(task, "duckdb", case_collision_reason(pair))
                return
