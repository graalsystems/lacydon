# SPDX-License-Identifier: Apache-2.0
"""Schémas connus AVANT la génération, pour les exports Polars et DuckDB (2026-10-27).

Pandas n'a pas besoin de connaître les colonnes pour émettre `df.assign(...)` ou
`df.merge(...)` : il les découvre à l'exécution. Une requête SQL, elle, doit les nommer
(remplacer une colonne en place, éclater une colonne sans changer l'ordre, suffixer
`_x`/`_y` les colonnes d'une jointure comme Pandas, typer le littéral d'un filtre).

On rejoue donc `SchemaVisitor` tâche par tâche, en TOLÉRANT les tâches dont le schéma ne
se calcule pas (lecture sans `structure`) : leur schéma est `None`, et le visiteur
retombe sur une forme qui ne dépend pas des colonnes (ou refuse en le nommant).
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
        except Exception:  # noqa: BLE001 — un schéma incalculable n'est pas une erreur ici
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
    """Colonnes présentes des deux côtés hors clés de même nom : Pandas les suffixe
    `_x` (gauche) et `_y` (droite)."""
    if left is None or right is None:
        return []
    same = {c["left"] for c in params.columns if c["left"] == c["right"]}
    right_names = set(names(right))
    return [name for name in names(left) if name in right_names and name not in same]


def case_collision(schema: Schema) -> Optional[tuple]:
    """Deux colonnes dont les noms ne diffèrent que par la casse (`REGION`, `region`) :
    DuckDB, dont les identifiants sont insensibles à la casse, n'en verrait qu'une."""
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
