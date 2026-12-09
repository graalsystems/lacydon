# SPDX-License-Identifier: Apache-2.0
"""Plan de lignage OpenLineage d'un DAG, calculé STATIQUEMENT par le moteur (lot L07, §8).

Pour chaque tâche : ses entrées (ids des tâches amont), son jeu de données s'il s'agit d'une
lecture ou d'une écriture (nommage OpenLineage), et ses RÈGLES de dépendance de colonnes :

- `map` : `{colonne produite: [[indice de l'entrée, colonne lue], …]}` (renommage, colonne
  calculée, agrégation, pivot, dépivot, fenêtre, texte, date) ;
- `mode` : `same` (défaut : une colonne vient de la colonne de même nom dans chaque entrée qui
  l'a), `join` (idem, et `x_x`/`x_y` viennent de `x` à gauche/à droite, suffixes de pandas),
  `none` (aucune colonne amont : prédiction d'un modèle).

Le plan est émis comme LITTÉRAL (`py_literal`) dans `gr.start(...)` ; le code généré observe à
l'exécution les colonnes réelles après chaque tâche (`gr.observe`) et le module d'exécution résout
la chaîne colonne par colonne jusqu'aux jeux d'entrée. Le lignage colonne est donc juste même sans
`structure` déclarée.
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
    """Le jeu de données OpenLineage d'une lecture ou d'une écriture (spec « naming »)."""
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
        # L'hôte du catalogue n'est connu qu'au run (fichier de graal-api) : résolu par le module.
        return {"iceberg": {"namespace": options.namespace, "table": options.table}}
    if kind in DATASTORE_TYPES:
        # ADR 0120 : le moteur ne connaît que l'id de la connexion. L'espace de noms
        # `<moteur>://<hôte>:<port>` est résolu au run par le module d'exécution, depuis les
        # variables de la liaison (`<PRÉFIXE>_HOST`/`_PORT`) ; à défaut `<moteur>://connection-<id>`.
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
    # Lot « fonctions » (2026-10-27) : le dédoublonnage garde les colonnes (`same`).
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
    """Une entrée par tâche, dans l'ordre du DAG : `{id, type, inputs, dataset?, map?, mode?}`."""
    entries = []
    for task in dag.tasks:
        entry = {"id": task.id, "type": task.type.value}
        inputs = list(getattr(task, "dependency", None) or [])
        if isinstance(task, PredictModelTask):
            inputs = inputs[1:]  # la première entrée est le modèle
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
