# SPDX-License-Identifier: Apache-2.0
import copy
import logging
from typing import Dict

from multipledispatch import dispatch  # type: ignore[import]

from etl.custom_exceptions import InternalError
from etl.dag.codegen import UnsafeValueError
from etl.dag.schemas import column_types
from etl.dag.schemas.enums import ObjectType
from etl.dag.schemas.sources import CDC_COLUMNS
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
from etl.dag.schemas.transforms import ColumnExpression, LiteralExpression
from etl.dag.visitors.interfaces import IntVisitor

logger = logging.getLogger(__name__)


app_name = "low-code"
method = "POST"
method_name = "verify_schema"
path = "/dry"
ok_status_code = 200
ko_status_code = 422


def get_message_column_not_found(
    task_id: str,
    task_type: str,
    column_name: str,
    columns: list,
):
    """Get error message for specified Task."""
    return (
        f"Task {task_type} '{task_id}': column '{column_name}' not found in {columns}."
    )


class SchemaVisitor(IntVisitor):
    """Visitor to verify the schema of the Dataset or each Class."""

    def __init__(self):
        logger.info("Initializing the schema verification.")
        self._tasks_schema: Dict = {}

    @property
    def tasks_schema(self):
        """tasks_schema attribute."""
        return self._tasks_schema

    @tasks_schema.setter
    def tasks_schema(self, tasks_schema):
        """Set the schema of all tasks.

        Parameters
        ----------
        tasks_schema : dict
            Dictionary-like schema of tasks.

        """
        self._tasks_schema = tasks_schema

    @dispatch(ReadTask)  # type: ignore[no-redef]
    def visit(self, task: ReadTask):
        """Read task schema.

        Parameters
        ----------
        task : ReadTask
            Task to visit.
        """
        logger.info("Starting read task verification.")
        logger.info(f"Setting task '{task.id}' schema.")
        if task.params.type != ObjectType.MODEL:
            structure = task.params.structure
            if structure and task.params.type == ObjectType.CDC:
                # Source CDC : colonnes de la table + métadonnées du changement.
                structure = list(structure) + [
                    {"name": name, "type": kind} for name, kind in CDC_COLUMNS
                ]
            self.tasks_schema[str(task.id)] = structure
            logger.info(f"Tasks schema:\n{self.tasks_schema}")

    @dispatch(TrainModelTask)  # type: ignore[no-redef]
    def visit(self, task: TrainModelTask):
        """Verify a train model task.

        Parameters
        ----------
        task : TrainModelTask
            Task to check.
        """
        logger.info("Starting train model task verification.")
        schema = copy.deepcopy(self.tasks_schema[task.dependency[0]])

        # Update the dictionary of tasks schemas
        self.tasks_schema[task.id] = schema

    @dispatch(PredictModelTask)  # type: ignore[no-redef]
    def visit(self, task: PredictModelTask):
        """Verify a predict model task.

        Parameters
        ----------
        task : PredictModelTask
            Task to check.
        """
        logger.info("Starting predict model task verification.")
        schema = copy.deepcopy(self.tasks_schema[task.dependency[1]])

        # Update the dictionary of tasks schemas
        self.tasks_schema[task.id] = schema

    @dispatch(FilterTask)  # type: ignore[no-redef]
    def visit(self, task: FilterTask):
        """Verify a filter task.

        Parameters
        ----------
        task : FilterTask
            Task to check.
        """
        logger.info("Starting filter task verification.")
        schema = copy.deepcopy(self.tasks_schema[task.dependency[0]])

        # TODO Check if the columns used exists in the schema

        # TODO check if the value has the same type as the column type

        # Update the dictionary of tasks schemas
        self.tasks_schema[task.id] = schema
        logger.info(f"Task '{task.id}' ({task.type.value}) schema: {schema}")

    @dispatch(PrintTask)  # type: ignore[no-redef]
    def visit(self, task: PrintTask):
        """Verify a print task.

        Parameters
        ----------
        task : PrintTask
            Task to check.
        """
        logger.info("Starting print task verification.")
        schema = copy.deepcopy(self.tasks_schema[task.dependency[0]])

        # Update the dictionary of tasks schemas
        self.tasks_schema[task.id] = schema

    @dispatch(RenameTask)  # type: ignore[no-redef]
    def visit(self, task: RenameTask):
        """Verify that the column of a rename task exists.

        Parameters
        ----------
        task : RenameTask
            Task to check.

        Raises
        ------
        InternalError
            If the column does not exist.
        """
        logger.info("Starting rename task verification.")
        schema = copy.deepcopy(self.tasks_schema[task.dependency[0]])
        if (
            schema is None
        ):  # schéma inconnu (lecture sans `structure`) : rien à vérifier
            self.tasks_schema[task.id] = None
            return

        column_names = [col_dict["name"] for col_dict in schema]

        # Check if the column exists in the schema
        if task.params.old_name not in column_names:
            raise InternalError(
                status_code=ko_status_code,
                message=get_message_column_not_found(
                    column_name=task.params.old_name,
                    columns=column_names,
                    task_id=task.id,
                    task_type=task.type.value,
                ),
                task_id=task.id,
            )

        # Update the schema with the new column name
        for col_index in range(len(schema)):
            if schema[col_index]["name"] == task.params.old_name:
                col_type = schema[col_index]["type"]
                schema[col_index] = {"name": task.params.new_name, "type": col_type}

        # Update the dictionary of tasks schemas
        self.tasks_schema[task.id] = schema
        logger.info(f"Task '{task.id}' ({task.type.value}) schema: {schema}")

    @dispatch(JoinTask)  # type: ignore[no-redef]
    def visit(self, task: JoinTask):
        """Verify that the columns of a join task exist.

        Parameters
        ----------
        task : JoinTask
            Task to check.

        Raises
        ------
        InternalError
            If the columns do not exist.
        """
        logger.info("Starting join task verification.")
        schema_left = copy.deepcopy(self.tasks_schema[task.dependency[0]])
        schema_right = copy.deepcopy(self.tasks_schema[task.dependency[1]])
        if schema_left is None or schema_right is None:  # schéma inconnu
            self.tasks_schema[task.id] = None
            return

        left_column_names = [col_dict["name"] for col_dict in schema_left]
        right_column_names = [col_dict["name"] for col_dict in schema_right]

        left_columns = [column["left"] for column in task.params.columns]
        right_columns = [column["right"] for column in task.params.columns]

        # Check if the columns exist in both DataFrames
        for column in set(left_columns):
            if column not in left_column_names:
                raise InternalError(
                    status_code=ko_status_code,
                    message=get_message_column_not_found(
                        column_name=column,
                        columns=left_column_names,
                        task_id=task.id,
                        task_type=task.type.value,
                    ),
                    task_id=task.id,
                )

        for column in set(right_columns):
            if column not in right_column_names:
                raise InternalError(
                    status_code=ko_status_code,
                    message=get_message_column_not_found(
                        column_name=column,
                        columns=right_column_names,
                        task_id=task.id,
                        task_type=task.type.value,
                    ),
                    task_id=task.id,
                )

        schema_right = [col for col in schema_right if col not in schema_left]
        schema_left.extend(schema_right)

        # Update the dictionary of tasks schemas
        self.tasks_schema[task.id] = schema_left
        logger.info(f"Task '{task.id}' ({task.type.value}) schema: {schema_left}")

    @dispatch(DropTask)  # type: ignore[no-redef]
    def visit(self, task: DropTask):
        """Verify that the columns of a drop task exist.

        Parameters
        ----------
        task : DropTask
            Task to check.

        Raises
        ------
        InternalError
            If the columns do not exist.
        """
        logger.info("Starting drop task verification.")
        schema = copy.deepcopy(self.tasks_schema[task.dependency[0]])
        if (
            schema is None
        ):  # schéma inconnu (lecture sans `structure`) : rien à vérifier
            self.tasks_schema[task.id] = None
            return

        column_names = [col_dict["name"] for col_dict in schema]

        for column in task.params.columns:
            if column not in column_names:
                # increment the number of failed calls to verify_schema()
                # VERIFY_SCHEMA_FAIL_COUNT.labels(
                #     app_name=app_name,
                #     method=method,
                #     method_name=method_name,
                #     path=path,
                #     status_code=ko_status_code,
                # ).inc()
                raise InternalError(
                    status_code=ko_status_code,
                    message=get_message_column_not_found(
                        column_name=column,
                        columns=column_names,
                        task_id=task.id,
                        task_type=task.type.value,
                    ),
                    task_id=task.id,
                )

            drop_index = column_names.index(column)
            schema.pop(drop_index)
            column_names.pop(drop_index)

        # Update the dictionary of tasks schemas
        self.tasks_schema[task.id] = schema
        logger.info(f"Task '{task.id}' ({task.type.value}) schema: {schema}")

    @dispatch(DistinctTask)  # type: ignore[no-redef]
    def visit(self, task: DistinctTask):
        """Verify that the columns of a distinct task exist.

        Parameters
        ----------
        task : DistinctTask
            Task to check.

        Raises
        ------
        InternalError
            If the columns do not exist.
        """
        logger.info("Starting distinct task verification.")
        schema = copy.deepcopy(self.tasks_schema[task.dependency[0]])
        if (
            schema is None
        ):  # schéma inconnu (lecture sans `structure`) : rien à vérifier
            self.tasks_schema[task.id] = None
            return

        column_names = [col_dict["name"] for col_dict in schema]

        # Check if the column exists in the schema. `columns` est optionnel (toutes
        # les colonnes) : un `distinct` sans colonnes levait `'NoneType' object is not
        # iterable` (400) — constaté le 2026-09-28 depuis la boîte « Dédoublonner ».
        for column in task.params.columns or []:
            if column not in column_names:
                # increment the number of failed calls to verify_schema()
                # VERIFY_SCHEMA_FAIL_COUNT.labels(
                #     app_name=app_name,
                #     method=method,
                #     method_name=method_name,
                #     path=path,
                #     status_code=ko_status_code,
                # ).inc()
                raise InternalError(
                    status_code=ko_status_code,
                    message=get_message_column_not_found(
                        column_name=column,
                        columns=column_names,
                        task_id=task.id,
                        task_type=task.type.value,
                    ),
                    task_id=task.id,
                )

        # Update the dictionary of tasks schemas
        self.tasks_schema[task.id] = schema
        logger.info(f"Task '{task.id}' ({task.type.value}) schema: {schema}")

    @dispatch(WriteTask)  # type: ignore[no-redef]
    def visit(self, task: WriteTask):
        """Verify that the columns of a Write task exist.

        Parameters
        ----------
        task : WriteTask
            Task to check.
        """
        logger.info("Starting write task verification.")
        schema = copy.deepcopy(self.tasks_schema[task.dependency[0]])
        keys = getattr(task.params.object, "keys", None)
        if keys and schema is not None:
            self.require(task, schema, keys)
        # Magasins gérés (ADR 0120) : colonnes lues par l'écriture, et la colonne de vecteur
        # doit être de type `vector` quand le schéma amont est connu.
        required = getattr(task.params, "required_columns", None)
        if required is not None and schema is not None:
            types = self.require(task, schema, required())
            vector = task.params.vector_column()
            if vector is not None and str(types[vector]).strip().lower() != "vector":
                # 422 (comme une forme refusée), nommé : tâche, colonne, type trouvé.
                raise UnsafeValueError(
                    f"Task write '{task.id}': column '{vector}' is of type "
                    f"{types[vector]}, the {task.params.type.value} writer needs a "
                    "'vector' column (a 'structure' typed 'vector', or a 'cast' to "
                    "'vector') — refusé"
                )

        # Update the dictionary of tasks schemas
        self.tasks_schema[task.id] = schema

    @dispatch(OrderTask)  # type: ignore[no-redef]
    def visit(self, task: OrderTask):
        """Verify that the columns of an order task exist.

        Parameters
        ----------
        task : OrderTask
            Task to check.

        Raises
        ------
        InternalError
            If the columns do not exist.
        """
        logger.info("Starting order task verification.")
        schema = copy.deepcopy(self.tasks_schema[task.dependency[0]])
        if (
            schema is None
        ):  # schéma inconnu (lecture sans `structure`) : rien à vérifier
            self.tasks_schema[task.id] = None
            return

        column_names = [col_dict["name"] for col_dict in schema]

        columns_list = [columns["name"] for columns in task.params.columns]
        # check group_columns list
        for column in set(columns_list):
            if column not in column_names:
                # increment the number of failed calls to verify_schema()
                # VERIFY_SCHEMA_FAIL_COUNT.labels(
                #     app_name=app_name,
                #     method=method,
                #     method_name=method_name,
                #     path=path,
                #     status_code=ko_status_code,
                # ).inc()
                raise InternalError(
                    status_code=ko_status_code,
                    message=get_message_column_not_found(
                        column_name=column,
                        columns=column_names,
                        task_id=task.id,
                        task_type=task.type.value,
                    ),
                    task_id=task.id,
                )

        self.tasks_schema[task.id] = schema
        logger.info(f"Task '{task.id}' ({task.type.value}) schema: {schema}")

    @dispatch(AggTask)  # type: ignore[no-redef]
    def visit(self, task: AggTask):
        """Verify that the columns of an aggregation task exist.

        Parameters
        ----------
        task : AggTask
            Task to check.

        Raises
        ------
        InternalError
            If the columns do not exist.
        """
        logger.info("Starting aggregation task verification.")
        schema = copy.deepcopy(self.tasks_schema[task.dependency[0]])
        if (
            schema is None
        ):  # schéma inconnu (lecture sans `structure`) : rien à vérifier
            self.tasks_schema[task.id] = None
            return

        column_names = [col_dict["name"] for col_dict in schema]

        # get list of all aggregation columns
        aggregation_columns = [
            column
            for aggregation in task.params.aggregations
            for column in aggregation.columns
        ]

        # check group_columns list
        for column in set(task.params.group_columns):
            if column not in column_names:
                # increment the number of failed calls to verify_schema()
                # VERIFY_SCHEMA_FAIL_COUNT.labels(
                #     app_name=app_name,
                #     method=method,
                #     method_name=method_name,
                #     path=path,
                #     status_code=ko_status_code,
                # ).inc()
                raise InternalError(
                    status_code=ko_status_code,
                    message=get_message_column_not_found(
                        column_name=column,
                        columns=column_names,
                        task_id=task.id,
                        task_type=task.type.value,
                    ),
                    task_id=task.id,
                )

        # check list of all aggregation columns
        for column in set(aggregation_columns):
            if column not in column_names:
                # increment the number of failed calls to verify_schema()
                # VERIFY_SCHEMA_FAIL_COUNT.labels(
                #     app_name=app_name,
                #     method=method,
                #     method_name=method_name,
                #     path=path,
                #     status_code=ko_status_code,
                # ).inc()
                raise InternalError(
                    status_code=ko_status_code,
                    message=get_message_column_not_found(
                        column_name=column,
                        columns=column_names,
                        task_id=task.id,
                        task_type=task.type.value,
                    ),
                    task_id=task.id,
                )

        final_schema = [
            {"name": col["name"], "type": col["type"]}
            for col in schema
            if col["name"] in task.params.group_columns
        ]
        for agg in task.params.aggregations:
            for col in schema:
                if col["name"] in agg.columns:
                    final_schema.append(
                        {"name": f"{agg.type.value}_{col['name']}", "type": col["type"]}
                    )

        self.tasks_schema[task.id] = final_schema
        logger.info(f"Task '{task.id}' ({task.type.value}) schema: {schema}")

    # ── Préparation de données (2026-09-28) ───────────────────────────────────
    # Chaque tâche vérifie les colonnes qu'elle cite ET calcule son schéma de sortie :
    # c'est ce qui permet à la tâche suivante de se vérifier à son tour.

    def fail(self, task, message: str):
        raise InternalError(
            status_code=ko_status_code,
            message=f"Task {task.type.value} '{task.id}': {message}",
            task_id=task.id,
        )

    def input_schema(self, task, index: int = 0):
        dependency = task.dependency[index]
        if dependency not in self.tasks_schema:
            self.fail(task, f"dependency '{dependency}' has no schema.")
        schema = self.tasks_schema[dependency]
        if schema is None:
            self.fail(
                task,
                f"the schema of '{dependency}' is unknown: give the read task a "
                "'structure'.",
            )
        return copy.deepcopy(schema)

    def require(self, task, schema, names):
        column_names = [column["name"] for column in schema]
        for name in names:
            if name not in column_names:
                raise InternalError(
                    status_code=ko_status_code,
                    message=get_message_column_not_found(
                        column_name=name,
                        columns=column_names,
                        task_id=task.id,
                        task_type=task.type.value,
                    ),
                    task_id=task.id,
                )
        return {column["name"]: column["type"] for column in schema}

    def require_family(self, task, types, name, allowed, what):
        found = column_types.family(types[name])
        if found is not None and found not in allowed:
            self.fail(task, f"column '{name}' is of type {types[name]}, {what}.")

    def done(self, task, schema):
        self.tasks_schema[task.id] = schema
        logger.info(f"Task '{task.id}' ({task.type.value}) schema: {schema}")

    @staticmethod
    def put(schema, name, type_name):
        """Ajoute la colonne, ou remplace son type si elle existe (à sa place)."""
        for column in schema:
            if column["name"] == name:
                column["type"] = type_name
                return schema
        schema.append({"name": name, "type": type_name})
        return schema

    @dispatch(SelectTask)  # type: ignore[no-redef]
    def visit(self, task: SelectTask):
        schema = self.input_schema(task)
        types = self.require(task, schema, task.params.columns)
        self.done(task, [{"name": c, "type": types[c]} for c in task.params.columns])

    @dispatch(UnionTask)  # type: ignore[no-redef]
    def visit(self, task: UnionTask):
        first = self.input_schema(task, 0)
        reference = {column["name"]: column["type"] for column in first}
        for index in range(1, len(task.dependency)):
            other = {c["name"]: c["type"] for c in self.input_schema(task, index)}
            if set(other) != set(reference):
                self.fail(
                    task,
                    f"'{task.dependency[index]}' has columns {sorted(other)}, "
                    f"'{task.dependency[0]}' has {sorted(reference)}: a union needs "
                    "the same column names.",
                )
            for name, type_name in other.items():
                if column_types.family(type_name) != column_types.family(
                    reference[name]
                ):
                    self.fail(
                        task,
                        f"column '{name}' is {reference[name]} in "
                        f"'{task.dependency[0]}' and {type_name} in "
                        f"'{task.dependency[index]}'.",
                    )
        self.done(task, first)

    @dispatch(LimitTask)  # type: ignore[no-redef]
    def visit(self, task: LimitTask):
        self.done(task, self.input_schema(task))

    @dispatch(SampleTask)  # type: ignore[no-redef]
    def visit(self, task: SampleTask):
        self.done(task, self.input_schema(task))

    def expression_type(self, task, types, expression) -> str:
        if isinstance(expression, ColumnExpression):
            self.require(
                task,
                [{"name": n, "type": t} for n, t in types.items()],
                [expression.name],
            )
            self.require_family(
                task,
                types,
                expression.name,
                (column_types.INT, column_types.FLOAT),
                "an arithmetic expression needs numbers",
            )
            return types[expression.name]
        if isinstance(expression, LiteralExpression):
            return column_types.literal_type(expression.value)
        left = self.expression_type(task, types, expression.left)
        right = self.expression_type(task, types, expression.right)
        if expression.type == "divide":
            return "double"
        return column_types.numeric_result(left, right)

    @dispatch(ComputeTask)  # type: ignore[no-redef]
    def visit(self, task: ComputeTask):
        schema = self.input_schema(task)
        types = {column["name"]: column["type"] for column in schema}
        result = self.expression_type(task, types, task.params.expression)
        self.done(task, self.put(schema, task.params.column, result))

    @dispatch(CastTask)  # type: ignore[no-redef]
    def visit(self, task: CastTask):
        schema = self.input_schema(task)
        self.require(task, schema, [column.name for column in task.params.columns])
        for column in task.params.columns:
            self.put(schema, column.name, column.type.value)
        self.done(task, schema)

    @dispatch(FillNullTask)  # type: ignore[no-redef]
    def visit(self, task: FillNullTask):
        schema = self.input_schema(task)
        types = self.require(task, schema, list(task.params.values))
        for name, value in task.params.values.items():
            if not column_types.accepts(types[name], value):
                self.fail(
                    task,
                    f"value {value!r} does not fit column '{name}' of type "
                    f"{types[name]}.",
                )
        self.done(task, schema)

    @dispatch(DropNullTask)  # type: ignore[no-redef]
    def visit(self, task: DropNullTask):
        schema = self.input_schema(task)
        self.require(task, schema, task.params.columns)
        self.done(task, schema)

    @dispatch(PivotTask)  # type: ignore[no-redef]
    def visit(self, task: PivotTask):
        params = task.params
        schema = self.input_schema(task)
        types = self.require(
            task, schema, [*params.index, params.pivot_column, params.value_column]
        )
        if params.pivot_column in params.index or params.value_column in params.index:
            self.fail(task, "pivot and value columns cannot be index columns.")
        self.require_family(
            task,
            types,
            params.pivot_column,
            (column_types.STR,),
            "the pivot column must be text",
        )
        value_type = types[params.value_column]
        if params.aggregation == "count":
            result = "int64"
        else:
            self.require_family(
                task,
                types,
                params.value_column,
                (column_types.INT, column_types.FLOAT),
                f"'{params.aggregation.value}' needs numbers",
            )
            if params.aggregation == "mean":
                result = "double"
            elif params.aggregation == "sum":
                result = column_types.numeric_result(value_type, "int64")
            else:
                result = value_type
        output = [{"name": name, "type": types[name]} for name in params.index]
        output += [{"name": value, "type": result} for value in params.pivot_values]
        self.done(task, output)

    @dispatch(UnpivotTask)  # type: ignore[no-redef]
    def visit(self, task: UnpivotTask):
        params = task.params
        schema = self.input_schema(task)
        types = self.require(task, schema, [*params.id_columns, *params.value_columns])
        families = {column_types.family(types[name]) for name in params.value_columns}
        families.discard(None)
        numeric = {column_types.INT, column_types.FLOAT}
        if len(families) > 1 and not families <= numeric:
            listed = ", ".join(f"{n}: {types[n]}" for n in params.value_columns)
            self.fail(task, f"unpivoted columns must share one type ({listed}).")
        value_types = [types[name] for name in params.value_columns]
        if families and families <= numeric:
            value_type = column_types.numeric_result(*value_types)
        else:
            value_type = value_types[0]
        output = [{"name": name, "type": types[name]} for name in params.id_columns]
        output.append({"name": params.variable_column, "type": "str"})
        output.append({"name": params.value_column, "type": value_type})
        self.done(task, output)

    @dispatch(WindowTask)  # type: ignore[no-redef]
    def visit(self, task: WindowTask):
        params = task.params
        schema = self.input_schema(task)
        names = [*params.partition_by, *(c["name"] for c in params.order_by)]
        if params.column:
            names.append(params.column)
        types = self.require(task, schema, names)
        function = params.function.value
        if function in ("cumulative_sum", "rolling_sum", "rolling_mean"):
            self.require_family(
                task,
                types,
                params.column,
                (column_types.INT, column_types.FLOAT),
                f"'{function}' needs numbers",
            )
            if function == "rolling_mean":
                result = "double"
            else:
                result = column_types.numeric_result(types[params.column], "int64")
        elif function in ("lag", "lead"):
            # La valeur d'une autre ligne : même type (null hors de la partition).
            result = types[params.column]
        else:
            result = "int32"
        self.done(task, self.put(schema, params.output, result))

    @dispatch(ExplodeTask)  # type: ignore[no-redef]
    def visit(self, task: ExplodeTask):
        schema = self.input_schema(task)
        types = self.require(task, schema, [task.params.column])
        self.require_family(
            task, types, task.params.column, (column_types.STR,), "explode needs text"
        )
        self.done(task, schema)

    @dispatch(StringTask)  # type: ignore[no-redef]
    def visit(self, task: StringTask):
        schema = self.input_schema(task)
        types = self.require(task, schema, [task.params.column])
        self.require_family(
            task,
            types,
            task.params.column,
            (column_types.STR,),
            f"'{task.params.operation.value}' needs text",
        )
        output = task.params.output or task.params.column
        self.done(task, self.put(schema, output, "str"))

    @dispatch(DatePartTask)  # type: ignore[no-redef]
    def visit(self, task: DatePartTask):
        schema = self.input_schema(task)
        types = self.require(task, schema, [task.params.column])
        self.require_family(
            task,
            types,
            task.params.column,
            (column_types.STR,),
            "a date part is read from an ISO date text (AAAA-MM-JJ)",
        )
        self.done(task, self.put(schema, task.params.output, "int32"))

    # ── Lot « fonctions » (2026-10-27) ────────────────────────────────────────

    @dispatch(DeduplicateTask)  # type: ignore[no-redef]
    def visit(self, task: DeduplicateTask):
        schema = self.input_schema(task)
        names = [*task.params.keys, *(c["name"] for c in task.params.order_by)]
        self.require(task, schema, names)
        self.done(task, schema)

    def text_column(self, task, schema, what: str):
        types = self.require(task, schema, [task.params.column])
        self.require_family(
            task, types, task.params.column, (column_types.STR,), f"{what} needs text"
        )

    @dispatch(RegexTask)  # type: ignore[no-redef]
    def visit(self, task: RegexTask):
        schema = self.input_schema(task)
        self.text_column(task, schema, f"regex '{task.params.operation.value}'")
        output = task.params.output or task.params.column
        self.done(task, self.put(schema, output, "str"))

    @dispatch(DateParseTask)  # type: ignore[no-redef]
    def visit(self, task: DateParseTask):
        schema = self.input_schema(task)
        self.text_column(task, schema, "a date is parsed from text, it")
        output = task.params.output or task.params.column
        self.done(task, self.put(schema, output, "str"))

    @dispatch(BinTask)  # type: ignore[no-redef]
    def visit(self, task: BinTask):
        schema = self.input_schema(task)
        types = self.require(task, schema, [task.params.column])
        self.require_family(
            task,
            types,
            task.params.column,
            (column_types.INT, column_types.FLOAT),
            "binning needs numbers",
        )
        self.done(task, self.put(schema, task.params.output, "str"))

    # ── Lot L07 (2026-10-10) : contrôles qualité, aperçu (passe-plats) ────────

    @dispatch(ExpectTask)  # type: ignore[no-redef]
    def visit(self, task: ExpectTask):
        """Les colonnes citées par les contrôles existent, quand le schéma est connu."""
        schema = copy.deepcopy(self.tasks_schema.get(task.dependency[0]))
        if schema is not None:
            for check in task.params.checks:
                self.require(task, schema, check.columns_cited())
        self.done(task, schema)

    @dispatch(PreviewTask)  # type: ignore[no-redef]
    def visit(self, task: PreviewTask):
        self.done(task, copy.deepcopy(self.tasks_schema.get(task.dependency[0])))
