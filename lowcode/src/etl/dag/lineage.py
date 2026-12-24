# SPDX-License-Identifier: Apache-2.0
"""OpenLineage lineage plan of a DAG, computed STATICALLY by the engine (lot L07, §8).

For each task: its inputs (ids of the upstream tasks), its dataset if it is a
read or a write (OpenLineage naming), and its column dependency RULES:

- `map`: `{produced column: [[input index, column read], …]}` (rename, computed
  column, aggregation, pivot, unpivot, window, text, date);
- `mode`: `same` (default: a column comes from the column of the same name in each input that
  has it), `join` (likewise, and `x_x`/`x_y` come from `x` on the left/on the right, pandas suffixes),
  `none` (no upstream column: prediction of a model).

The plan is emitted as a LITERAL (`py_literal`) in `gr.start(...)`; the generated code observes at
run time the actual columns after each task (`gr.observe`) and the runtime module resolves
the chain column by column up to the input datasets. Column lineage is therefore correct even without
a declared `structure`.
"""

from typing import Dict, List, Optional

from etl.dag import sql_dialects
from etl.dag.schemas.datastores import DATASTORE_TYPES
from etl.dag.schemas.enums import ObjectType
from etl.dag.schemas.sources import CDC_COLUMNS
from etl.dag.schemas.tasks import (
    AggTask,
    BinTask,
    ComputeTask,
    DateParseTask,
    DatePartTask,
    JoinTask,
    PivotTask,
    PredictModelTask,
    ReadTask,
    RegexTask,
    RenameTask,
    StringTask,
    TrainModelTask,
    UnpivotTask,
    WindowTask,
    WriteTask,
)
from etl.dag.schemas.transforms import expression_columns


def _unique(pairs: List[list]) -> List[list]:
    out = []
    for pair in pairs:
        if pair not in out:
            out.append(pair)
    return out


def dataset(params) -> Optional[dict]:
    """The OpenLineage dataset of a read or a write ("naming" spec)."""
    kind = params.type
    if kind == ObjectType.MODEL:
        return None
    if kind == ObjectType.FILE:
        path = f"{params.object.path}.{params.object.type.value}"
        return {"namespace": params.connector.lineage_namespace(), "name": path}
    if kind == ObjectType.SQL:
        namespace, name = sql_dialects.lineage_dataset(params.object)
        return {"namespace": namespace, "name": name}
    if kind == ObjectType.HTTP:
        return {
            "namespace": params.connector.lineage_namespace(),
            "name": params.object.path,
        }
    if kind == ObjectType.ICEBERG:
        options = params.connector.options
        # The catalog host is only known at run time (graal-api file): resolved by the module.
        return {"iceberg": {"namespace": options.namespace, "table": options.table}}
    if kind in DATASTORE_TYPES:
        # ADR 0120: the engine only knows the id of the connection. The namespace
        # `<engine>://<host>:<port>` is resolved at run time by the runtime module, from the
        # binding variables (`<PREFIX>_HOST`/`_PORT`); failing that, `<engine>://connection-<id>`.
        return params.lineage_dataset()
    if kind == ObjectType.CDC:
        options = params.connector.options
        return {
            "namespace": params.connector.lineage_namespace(),
            "name": f"{options.db}.{options.schema_name}.{options.table_name}",
        }
    return None


def _rules(task) -> Dict:
    params = task.params
    if isinstance(task, RenameTask):
        return {"map": {params.new_name: [[0, params.old_name]]}}
    if isinstance(task, ComputeTask):
        columns = expression_columns(params.expression)
        return {"map": {params.column: _unique([[0, c] for c in columns])}}
    if isinstance(task, AggTask):
        keys = [[0, c] for c in params.group_columns]
        mapping = {}
        for aggregation in params.aggregations:
            for column in aggregation.columns:
                name = (
                    "count"
                    if aggregation.type.value == "count"
                    else f"{aggregation.type.value}_{column}"
                )
                mapping[name] = _unique(mapping.get(name, []) + [[0, column]] + keys)
        return {"map": mapping}
    if isinstance(task, PivotTask):
        sources = [[0, params.pivot_column], [0, params.value_column]]
        return {"map": {value: sources for value in params.pivot_values}}
    if isinstance(task, UnpivotTask):
        sources = [[0, c] for c in params.value_columns]
        return {"map": {params.variable_column: sources, params.value_column: sources}}
    if isinstance(task, WindowTask):
        columns = [*params.partition_by, *(c["name"] for c in params.order_by)]
        if params.column:
            columns.append(params.column)
        return {"map": {params.output: _unique([[0, c] for c in columns])}}
    if isinstance(task, StringTask):
        return {"map": {params.output or params.column: [[0, params.column]]}}
    if isinstance(task, DatePartTask):
        return {"map": {params.output: [[0, params.column]]}}
    # "Functions" lot (2026-10-27): deduplication keeps the columns (`same`).
    if isinstance(task, (RegexTask, DateParseTask)):
        return {"map": {params.output or params.column: [[0, params.column]]}}
    if isinstance(task, BinTask):
        return {"map": {params.output: [[0, params.column]]}}
    if isinstance(task, JoinTask):
        return {"mode": "join"}
    if isinstance(task, (PredictModelTask, TrainModelTask)):
        return {"mode": "none"}
    return {}


def plan(dag) -> List[dict]:
    """One entry per task, in DAG order: `{id, type, inputs, dataset?, map?, mode?}`."""
    entries = []
    for task in dag.tasks:
        entry = {"id": task.id, "type": task.type.value}
        inputs = list(getattr(task, "dependency", None) or [])
        if isinstance(task, PredictModelTask):
            inputs = inputs[1:]  # the first input is the model
        entry["inputs"] = inputs
        if isinstance(task, (ReadTask, WriteTask)):
            found = dataset(task.params)
            if found is not None:
                entry["dataset"] = found
            if task.params.type == ObjectType.CDC:
                entry["map"] = {name: [] for name, _ in CDC_COLUMNS}
            if (
                isinstance(task, WriteTask)
                and task.params.type == ObjectType.ICEBERG
                and task.params.object.mode.value == "merge"
            ):
                entry["exclude"] = ["_op"]
        entry.update(_rules(task))
        entries.append(entry)
    return entries
