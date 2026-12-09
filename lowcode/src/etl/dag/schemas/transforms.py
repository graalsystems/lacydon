# SPDX-License-Identifier: Apache-2.0
"""Paramètres des tâches de préparation de données (2026-09-28).

Quatorze boîtes qu'un utilisateur attend d'un outil de préparation : sélection, union,
limite, échantillon, colonne calculée, conversion de type, valeurs nulles (remplacer,
supprimer), pivot, dépivot, fenêtre, explosion d'une liste, opérations sur le texte et
sur les dates.

Deux règles, reprises de `codegen.py` :

- **aucune chaîne n'est du code** : colonne, séparateur, valeur de remplacement, valeur
  de pivot… sont des *données* que les visiteurs émettent par les portes de `codegen.py` ;
- **la colonne calculée n'est pas une chaîne** : son expression est un ARBRE
  (`{"type": "multiply", "left": {"type": "column", …}, "right": {"type": "literal", …}}`),
  jamais un texte à réanalyser (`pandas.eval`, SQL, `expr()` Spark) — c'est ce qui la
  rend traduisible dans les six langages sans ouvrir une injection.
"""

import math
from typing import Annotated, Dict, List, Literal, Optional, Union

from pydantic import (
    BaseModel,
    Field,
    StrictBool,
    StrictFloat,
    StrictInt,
    StrictStr,
    field_validator,
    model_validator,
)

from etl.dag.codegen import UnsafeValueError
from etl.dag.portable import check_literal_replacement, check_portable_regex
from etl.dag.schemas.enums import (
    ColumnType,
    DateFormat,
    DatePart,
    NullHandling,
    PivotAggregation,
    RegexOperation,
    StringOperation,
    WindowFunction,
)
from etl.dag.schemas.params import Params

# Bornes : un DAG vient d'un utilisateur, rien n'y est illimité.
MAX_EXPRESSION_NODES = 64
MAX_PIVOT_VALUES = 100
MAX_LIMIT = 1_000_000_000
MAX_WINDOW_ROWS = 1000
MAX_BINS = 50

Scalar = Union[StrictBool, StrictInt, StrictFloat, StrictStr]


def _unique(values: List[str], what: str) -> List[str]:
    seen = set()
    for value in values:
        if value in seen:
            raise UnsafeValueError(f"{what} : « {value} » figure deux fois")
        seen.add(value)
    return values


def _check_order(columns: List[Dict[str, str]], what: str) -> List[Dict[str, str]]:
    """Même règle que `OrderParams` : `direction` devient un nom de méthode."""
    for column in columns:
        if "name" not in column:
            raise UnsafeValueError(f"{what} : chaque colonne doit porter un « name »")
        if column.get("direction", "asc") not in ("asc", "desc"):
            raise UnsafeValueError(
                f"{what} : direction {column.get('direction')!r} refusée pour la "
                f"colonne {column['name']!r}, attendu « asc » ou « desc »"
            )
        column.setdefault("direction", "asc")
    return columns


# ── Expression de la colonne calculée ─────────────────────────────────────────


class ColumnExpression(BaseModel):
    type: Literal["column"] = "column"
    name: str = Field(description="Colonne lue.", min_length=1)


class LiteralExpression(BaseModel):
    type: Literal["literal"] = "literal"
    value: Union[StrictInt, StrictFloat] = Field(description="Nombre littéral.")


class BinaryExpression(BaseModel):
    type: Literal["add", "subtract", "multiply", "divide"] = Field(
        description="Opération arithmétique. `divide` rend toujours un décimal."
    )
    left: "Expression"
    right: "Expression"


Expression = Annotated[
    Union[ColumnExpression, LiteralExpression, BinaryExpression],
    Field(discriminator="type"),
]
BinaryExpression.model_rebuild()


def expression_nodes(expression) -> int:
    if isinstance(expression, BinaryExpression):
        return (
            1 + expression_nodes(expression.left) + expression_nodes(expression.right)
        )
    return 1


def expression_columns(expression) -> List[str]:
    if isinstance(expression, BinaryExpression):
        return expression_columns(expression.left) + expression_columns(
            expression.right
        )
    if isinstance(expression, ColumnExpression):
        return [expression.name]
    return []


# ── Paramètres ────────────────────────────────────────────────────────────────


class SelectParams(Params):
    columns: List[str] = Field(
        description="Colonnes gardées, dans cet ordre.", min_length=1
    )

    @field_validator("columns")
    @classmethod
    def check_unique(cls, columns):
        return _unique(columns, "sélection")


class UnionParams(Params):
    distinct: bool = Field(
        default=False,
        description="Retirer les doublons après l'union (UNION plutôt que UNION ALL).",
    )


class LimitParams(Params):
    n: int = Field(description="Nombre de lignes gardées.", ge=0, le=MAX_LIMIT)


class SampleParams(Params):
    fraction: float = Field(
        description="Part des lignes gardées (tirage de Bernoulli), dans ]0, 1].",
        gt=0,
        le=1,
    )
    seed: Optional[int] = Field(
        default=None, description="Graine du tirage.", ge=0, le=2**31 - 1
    )


class ComputeParams(Params):
    column: str = Field(
        description="Colonne produite (remplacée si elle existe).", min_length=1
    )
    expression: Expression = Field(description="Expression arithmétique, en arbre.")

    @field_validator("expression")
    @classmethod
    def check_size(cls, expression):
        if expression_nodes(expression) > MAX_EXPRESSION_NODES:
            raise UnsafeValueError(
                f"colonne calculée : expression de plus de {MAX_EXPRESSION_NODES} nœuds"
            )
        return expression


class CastColumn(BaseModel):
    name: str = Field(min_length=1)
    type: ColumnType


class CastParams(Params):
    columns: List[CastColumn] = Field(
        description="Colonnes converties et leur type cible.", min_length=1
    )

    @field_validator("columns")
    @classmethod
    def check_unique(cls, columns):
        _unique([column.name for column in columns], "conversion de type")
        return columns


class FillNullParams(Params):
    values: Dict[str, Scalar] = Field(
        description="Valeur de remplacement des nulls, par colonne.", min_length=1
    )


class DropNullParams(Params):
    columns: List[str] = Field(description="Colonnes examinées.", min_length=1)
    how: NullHandling = Field(
        default=NullHandling.ANY,
        description="`any` : une colonne nulle suffit ; `all` : toutes doivent l'être.",
    )

    @field_validator("columns")
    @classmethod
    def check_unique(cls, columns):
        return _unique(columns, "suppression des nulls")


class PivotParams(Params):
    index: List[str] = Field(description="Colonnes gardées en lignes.", min_length=1)
    pivot_column: str = Field(
        description="Colonne (texte) dont les valeurs deviennent des colonnes."
    )
    value_column: str = Field(description="Colonne agrégée.")
    aggregation: PivotAggregation = Field(default=PivotAggregation.SUM)
    pivot_values: List[str] = Field(
        description="Valeurs de `pivot_column` qui deviennent des colonnes. Explicites : "
        "le schéma de sortie doit être connu avant l'exécution.",
        min_length=1,
        max_length=MAX_PIVOT_VALUES,
    )

    @model_validator(mode="after")
    def check_names(self):
        _unique(self.index, "pivot, colonnes gardées")
        _unique(self.pivot_values, "pivot, valeurs")
        for value in self.pivot_values:
            if value == "":
                raise UnsafeValueError("pivot : une valeur de pivot est vide")
            if value in self.index:
                raise UnsafeValueError(
                    f"pivot : la valeur « {value} » porte le nom d'une colonne gardée"
                )
        return self


class UnpivotParams(Params):
    id_columns: List[str] = Field(
        default_factory=list, description="Colonnes gardées telles quelles."
    )
    value_columns: List[str] = Field(
        description="Colonnes dépivotées : chacune devient une ligne.", min_length=1
    )
    variable_column: str = Field(default="variable", min_length=1)
    value_column: str = Field(default="value", min_length=1)

    @model_validator(mode="after")
    def check_names(self):
        _unique(self.id_columns + self.value_columns, "dépivot, colonnes")
        if self.variable_column == self.value_column:
            raise UnsafeValueError(
                "dépivot : colonnes « variable » et « valeur » identiques"
            )
        for name in (self.variable_column, self.value_column):
            if name in self.id_columns:
                raise UnsafeValueError(
                    f"dépivot : « {name} » porte le nom d'une colonne gardée"
                )
        return self


# Fonctions de fenêtre qui lisent une colonne, et celles qui prennent un décalage ou
# une taille de cadre (2026-10-27).
WINDOW_WITH_COLUMN = {
    WindowFunction.CUMULATIVE_SUM,
    WindowFunction.LAG,
    WindowFunction.LEAD,
    WindowFunction.ROLLING_SUM,
    WindowFunction.ROLLING_MEAN,
}
WINDOW_WITH_OFFSET = {WindowFunction.LAG, WindowFunction.LEAD}
WINDOW_WITH_SIZE = {WindowFunction.ROLLING_SUM, WindowFunction.ROLLING_MEAN}


class WindowParams(Params):
    function: WindowFunction
    partition_by: List[str] = Field(
        default_factory=list, description="Colonnes de partition (vide : tout le jeu)."
    )
    order_by: List[Dict[str, str]] = Field(
        description="Tri dans la partition : `[{name, direction}]`.", min_length=1
    )
    column: Optional[str] = Field(
        default=None,
        description="Colonne lue (`cumulative_sum`, `lag`, `lead`, `rolling_sum`, "
        "`rolling_mean`).",
    )
    offset: Optional[int] = Field(
        default=None,
        description="Décalage en lignes de `lag`/`lead` (défaut 1).",
        ge=1,
        le=MAX_WINDOW_ROWS,
    )
    size: Optional[int] = Field(
        default=None,
        description="Cadre glissant de `rolling_*`, en lignes : la ligne courante et "
        "les `size - 1` précédentes de la partition (cadre partiel en tête).",
        ge=1,
        le=MAX_WINDOW_ROWS,
    )
    output: str = Field(description="Colonne produite.", min_length=1)

    @field_validator("order_by")
    @classmethod
    def check_order(cls, columns):
        return _check_order(columns, "fenêtre")

    @model_validator(mode="after")
    def check_column(self):
        _unique(self.partition_by, "fenêtre, partition")
        name = self.function.value
        if self.function in WINDOW_WITH_COLUMN and not self.column:
            raise UnsafeValueError(f"fenêtre : `{name}` exige une « column »")
        if self.function not in WINDOW_WITH_COLUMN and self.column:
            raise UnsafeValueError(f"fenêtre : `{name}` ne prend pas de « column »")
        if self.function not in WINDOW_WITH_OFFSET and self.offset is not None:
            raise UnsafeValueError(f"fenêtre : `{name}` ne prend pas d'« offset »")
        if self.function in WINDOW_WITH_SIZE and self.size is None:
            raise UnsafeValueError(f"fenêtre : `{name}` exige une « size »")
        if self.function not in WINDOW_WITH_SIZE and self.size is not None:
            raise UnsafeValueError(f"fenêtre : `{name}` ne prend pas de « size »")
        return self

    @property
    def lag_offset(self) -> int:
        return int(self.offset or 1)


class ExplodeParams(Params):
    column: str = Field(description="Colonne texte éclatée en lignes.")
    separator: str = Field(
        description="Séparateur, pris littéralement (jamais une expression régulière).",
        min_length=1,
        max_length=256,
    )


class StringParams(Params):
    column: str
    operation: StringOperation
    output: Optional[str] = Field(
        default=None, description="Colonne produite (défaut : la colonne elle-même)."
    )


class DatePartParams(Params):
    column: str = Field(description="Colonne texte au format ISO `AAAA-MM-JJ`.")
    part: DatePart
    output: str = Field(description="Colonne produite (entier).", min_length=1)


# ── Lot « fonctions » (2026-10-27) ────────────────────────────────────────────


class DeduplicateParams(Params):
    """Une ligne par clé : la PREMIÈRE selon `order_by` (nulls en dernier).

    `distinct` garde une ligne quelconque ; ici l'utilisateur dit laquelle (la plus
    récente, la plus chère…). Deux lignes d'une même clé à égalité sur `order_by` :
    laquelle reste n'est pas garantie (comme en SQL)."""

    keys: List[str] = Field(description="Colonnes de la clé.", min_length=1)
    order_by: List[Dict[str, str]] = Field(
        description="Ordre dans la clé, `[{name, direction}]` : la première ligne reste.",
        min_length=1,
    )

    @field_validator("order_by")
    @classmethod
    def check_order(cls, columns):
        return _check_order(columns, "dédoublonnage")

    @model_validator(mode="after")
    def check_names(self):
        _unique(self.keys, "dédoublonnage, clé")
        _unique([column["name"] for column in self.order_by], "dédoublonnage, ordre")
        for column in self.order_by:
            if column["name"] in self.keys:
                raise UnsafeValueError(
                    f"dédoublonnage : « {column['name']} » est dans la clé et dans "
                    "l'ordre"
                )
        return self


class RegexParams(Params):
    """Expression régulière sur une colonne texte : sous-ensemble PORTABLE
    (`etl.dag.portable`), recherche (pas correspondance entière), sensible à la casse."""

    column: str = Field(min_length=1)
    operation: RegexOperation
    pattern: str = Field(min_length=1, max_length=256)
    group: int = Field(
        default=1,
        description="`extract` : groupe rendu (0 : toute la correspondance).",
        ge=0,
        le=9,
    )
    replacement: str = Field(
        default="",
        description="`replace` : texte LITTÉRAL, sans antislash ni dollar.",
        max_length=256,
    )
    output: Optional[str] = Field(
        default=None, description="Colonne produite (défaut : la colonne elle-même)."
    )

    @model_validator(mode="after")
    def check_pattern(self):
        groups = check_portable_regex(self.pattern)
        if self.operation == RegexOperation.EXTRACT and self.group > groups:
            raise UnsafeValueError(
                f"regex : groupe {self.group} demandé, le motif n'en a que {groups}"
            )
        if self.operation == RegexOperation.REPLACE:
            check_literal_replacement(self.replacement)
        return self


class DateParseParams(Params):
    """Texte daté dans un format de la liste fermée → texte ISO `AAAA-MM-JJ`
    (`AAAA-MM-JJ HH:MM:SS` pour un format avec heure). Mal formé ou impossible : null."""

    column: str = Field(min_length=1)
    format: DateFormat
    output: Optional[str] = Field(
        default=None, description="Colonne produite (défaut : la colonne elle-même)."
    )


class BinParams(Params):
    """Discrétisation : `labels[i]` pour `edges[i] <= valeur < edges[i + 1]` ; hors des
    bornes ou null : null."""

    column: str = Field(min_length=1)
    edges: List[Union[StrictInt, StrictFloat]] = Field(
        description="Bornes strictement croissantes.",
        min_length=2,
        max_length=MAX_BINS + 1,
    )
    labels: List[str] = Field(description="Une étiquette par intervalle.", min_length=1)
    output: str = Field(min_length=1)

    @model_validator(mode="after")
    def check_bins(self):
        for value in self.edges:
            if isinstance(value, float) and not math.isfinite(value):
                raise UnsafeValueError("discrétisation : borne non finie")
        if any(right <= left for left, right in zip(self.edges, self.edges[1:])):
            raise UnsafeValueError(
                "discrétisation : les bornes doivent être strictement croissantes"
            )
        if len(self.labels) != len(self.edges) - 1:
            raise UnsafeValueError(
                f"discrétisation : {len(self.edges) - 1} intervalles, "
                f"{len(self.labels)} étiquettes"
            )
        _unique(self.labels, "discrétisation, étiquettes")
        if any(label == "" for label in self.labels):
            raise UnsafeValueError("discrétisation : étiquette vide")
        return self

    def intervals(self):
        """`[(borne basse, borne haute, étiquette)]`."""
        return list(zip(self.edges, self.edges[1:], self.labels))
