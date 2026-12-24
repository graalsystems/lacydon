# SPDX-License-Identifier: Apache-2.0
"""Schemas known BEFORE generation, for the Polars and DuckDB exports (2026-10-27).

Pandas does not need to know the columns to emit `df.assign(...)` or
`df.merge(...)`: it discovers them at run time. A SQL query, however, has to name them
(replace a column in place, explode a column without changing the order, suffix
the columns of a join `_x`/`_y` like Pandas, type the literal of a filter).

So `SchemaVisitor` is replayed task by task, TOLERATING the tasks whose schema cannot
be computed (read without `structure`): their schema is `None`, and the visitor
falls back to a form that does not depend on the columns (or refuses, naming it).
"""

import copy
from typing import Dict, List, Optional

from etl.dag.schemas import column_types
from etl.dag.visitors.visitor_schema import SchemaVisitor

Schema = Optional[List[dict]]


def known_schemas(dag) -> Dict[str, Schema]:
    visitor = SchemaVisitor()
    schemas: Dict[str, Schema] = {}
    for task in dag.tasks:
        try:
            task.accept(visitor)
        except Exception:  # noqa: BLE001, a schema that cannot be computed is not an error here
            visitor.tasks_schema[task.id] = None
        schemas[task.id] = copy.deepcopy(visitor.tasks_schema.get(task.id))
    return schemas


def names(schema: Schema) -> Optional[List[str]]:
    return None if schema is None else [column["name"] for column in schema]


def family(schema: Schema, column: str) -> Optional[str]:
    for entry in schema or []:
        if entry["name"] == column:
            return column_types.family(entry["type"])
    return None


def join_overlap(left: Schema, right: Schema, params) -> List[str]:
    """Columns present on both sides outside same-named keys: Pandas suffixes them
    `_x` (left) and `_y` (right)."""
    if left is None or right is None:
        return []
    same = {c["left"] for c in params.columns if c["left"] == c["right"]}
    right_names = set(names(right))
    return [name for name in names(left) if name in right_names and name not in same]


def case_collision(schema: Schema) -> Optional[tuple]:
    """Two columns whose names differ only by case (`REGION`, `region`):
    DuckDB, whose identifiers are case insensitive, would only see one."""
    seen: Dict[str, str] = {}
    for name in names(schema) or []:
        folded = name.casefold()
        if folded in seen and seen[folded] != name:
            return seen[folded], name
        seen.setdefault(folded, name)
    return None


def case_collision_reason(pair: tuple) -> str:
    return (
        f"columns '{pair[0]}' and '{pair[1]}' differ only by case, and DuckDB "
        "identifiers are case-insensitive: rename one of them."
    )
