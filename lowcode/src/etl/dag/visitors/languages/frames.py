# SPDX-License-Identifier: Apache-2.0
"""Code commun aux trois API « DataFrame à la pandas » : Pandas, Dask et Beam DataFrame.

Chaque fonction rend une LISTE d'instructions : Dask les range une par ligne dans
`main()` (le séparateur de son tampon indente chaque entrée, pas les lignes d'une entrée
multiligne). Les noms de colonne et les valeurs passent tous par `py_str`/`py_literal` ;
`src` et `out` sont des noms de variable issus de `var()`.
"""

from typing import List

from etl.dag.codegen import py_list, py_literal, py_str
from etl.dag.portable import date_spec
from etl.dag.visitors.expressions import frame_expression

# Types cibles d'une conversion, en types pandas NULLABLES : un null reste un null
# (comme en Spark), là où `astype("int32")` échouerait et `astype(str)` écrirait « nan ».
NULLABLE_TYPES = {
    "int32": "Int32",
    "int64": "Int64",
    "double": "float64",
    "str": "string",
    "bool": "boolean",
}
PIVOT_FUNCTIONS = {"sum": "sum", "mean": "mean", "min": "min", "max": "max"}


def assign(src: str, out: str, pairs) -> str:
    """`out = src.assign(**{"colonne": expression, …})` : n'importe quel nom de colonne."""
    body = ", ".join(f"{py_str(name)}: {expression}" for name, expression in pairs)
    return f"{out} = {src}.assign(**{{{body}}})"


def column(src: str, name: str) -> str:
    return f"{src}[{py_str(name)}]"


def select(src: str, out: str, params) -> List[str]:
    return [f"{out} = {src}[{py_list(params.columns)}]"]


def compute(src: str, out: str, params) -> List[str]:
    return [
        assign(src, out, [(params.column, frame_expression(src, params.expression))])
    ]


def cast_pairs(src: str, params, numeric: str = "pd.to_numeric"):
    """Conversion tolérante : une valeur illisible devient nulle (Spark non ANSI).

    Vers un entier, la partie décimale est TRONQUÉE (`np.trunc`), comme le `cast` Spark.
    """
    pairs = []
    for target in params.columns:
        source = column(src, target.name)
        kind = target.type.value
        if kind in ("int32", "int64"):
            expression = (
                f"np.trunc({numeric}({source}, errors='coerce'))"
                f".astype({py_str(NULLABLE_TYPES[kind])})"
            )
        elif kind == "double":
            expression = f"{numeric}({source}, errors='coerce').astype('float64')"
        elif kind == "vector":
            # ADR 0120 : liste de float (texte JSON « [0.1, 0.2] » accepté) ; illisible → null.
            # Pandas seulement (FrameworkVisitor refuse Dask et Beam) : module d'exécution.
            expression = f"{source}.map(gr.to_vector)"
        else:
            expression = f"{source}.astype({py_str(NULLABLE_TYPES[kind])})"
        pairs.append((target.name, expression))
    return pairs


def cast(src: str, out: str, params, numeric: str = "pd.to_numeric") -> List[str]:
    return [assign(src, out, cast_pairs(src, params, numeric))]


def assign_per_partition(src: str, out: str, pairs) -> str:
    """`out = src.assign(**{"c": lambda frame: …})` : l'expression, écrite sur `frame`,
    est évaluée par pandas sur chaque partition. C'est la forme que Beam accepte pour
    ce qu'il ne diffère pas (`pd.to_numeric`, `np.trunc`, un scalaire)."""
    body = ", ".join(
        f"{py_str(name)}: lambda frame: {expression}" for name, expression in pairs
    )
    return f"{out} = {src}.assign(**{{{body}}})"


def fill_null(src: str, out: str, params) -> List[str]:
    return [f"{out} = {src}.fillna(value={py_literal(dict(params.values))})"]


def drop_null(src: str, out: str, params, reset: str = "") -> List[str]:
    return [
        f"{out} = {src}.dropna(how={py_str(params.how.value)}, "
        f"subset={py_list(params.columns)}){reset}"
    ]


def unpivot(src: str, out: str, params, extra: str = "") -> List[str]:
    return [
        f"{out} = {src}.melt(id_vars={py_list(params.id_columns)}, "
        f"value_vars={py_list(params.value_columns)}, "
        f"var_name={py_str(params.variable_column)}, "
        f"value_name={py_str(params.value_column)}{extra})"
    ]


def explode(
    src: str, out: str, params, extra: str = "", dask: bool = False
) -> List[str]:
    """Le séparateur est pris LITTÉRALEMENT (`regex=False`).

    L'accesseur `.str` de Dask n'a pas le paramètre `regex` (et pandas lit un séparateur
    de plus d'un caractère comme une expression régulière) : sous Dask, le `split` pandas
    est appliqué partition par partition.
    """
    name = py_str(params.column)
    separator = py_str(params.separator)
    if dask:
        split = (
            f"{column(src, params.column)}.map_partitions("
            f"lambda part: part.str.split({separator}, regex=False), "
            f"meta=({name}, 'object'))"
        )
    else:
        split = f"{column(src, params.column)}.str.split({separator}, regex=False)"
    return [f"{out} = {src}.assign(**{{{name}: {split}}}).explode({name}{extra})"]


def string(src: str, out: str, params) -> List[str]:
    source = column(src, params.column)
    method = {
        "upper": ".str.upper()",
        "lower": ".str.lower()",
        # Les espaces seulement, comme `trim` en SQL, Spark et Flink.
        "trim": ".str.strip(' ')",
    }[params.operation.value]
    return [assign(src, out, [(params.output or params.column, source + method)])]


DATE_ATTRIBUTES = {"year": "year", "quarter": "quarter", "month": "month", "day": "day"}


def date_expression(src: str, params, to_datetime: str = "pd.to_datetime") -> str:
    """Date ISO (`AAAA-MM-JJ[ HH:MM:SS]`) ; une date illisible donne un null."""
    attribute = DATE_ATTRIBUTES[params.part.value]
    return (
        f"{to_datetime}({column(src, params.column)}, format='ISO8601', "
        f"errors='coerce').dt.{attribute}.astype('Int32')"
    )


def date_part(
    src: str, out: str, params, to_datetime: str = "pd.to_datetime"
) -> List[str]:
    return [
        assign(src, out, [(params.output, date_expression(src, params, to_datetime))])
    ]


def conditional_pivot(src: str, out: str, params, reset: bool = True) -> List[str]:
    """Pivot par agrégation conditionnelle (Dask, Beam : ni l'un ni l'autre n'a de
    `pivot_table` utilisable ici).

    Pour chaque valeur `p` : une colonne temporaire `valeur si pivot == p, sinon null`,
    agrégée par groupe, puis masquée là où aucune ligne ne correspondait (même résultat
    que `pivot_table` et que Spark : null, et non 0, pour une combinaison absente).
    """
    temporary, count, pairs, aggregations = [], [], [], []
    for index, value in enumerate(params.pivot_values):
        cell, seen = f"__graal_pivot_{index}", f"__graal_count_{index}"
        temporary.append(cell)
        count.append(seen)
        condition = f"{column(src, params.pivot_column)} == {py_str(value)}"
        pairs.append((cell, f"{column(src, params.value_column)}.where({condition})"))
        function = (
            "count"
            if params.aggregation == "count"
            else PIVOT_FUNCTIONS[params.aggregation.value]
        )
        aggregations.append(f"{py_str(value)}: ({py_str(cell)}, {py_str(function)})")
        aggregations.append(f"{py_str(seen)}: ({py_str(cell)}, 'count')")
    # `pivot_<id>` : aucun autre nom du code généré ne porte ce préfixe (`var`).
    assert out.startswith("df_"), out
    staged = "pivot_" + out[len("df_") :]
    statements = [
        assign(src, staged, pairs),
        f"{out} = {staged}.groupby(by={py_list(params.index)})"
        f".agg(**{{{', '.join(aggregations)}}})" + (".reset_index()" if reset else ""),
    ]
    masks = [
        (value, f"{column(out, value)}.where({column(out, seen)} > 0)")
        for value, seen in zip(params.pivot_values, count)
    ]
    statements.append(assign(out, out, masks))
    statements.append(f"{out} = {out}.drop(columns={py_list(count)})")
    return statements


# ── Lot « fonctions » (2026-10-27) ────────────────────────────────────────────
# Les expressions sont écrites sur une trame nommée (`frame` sous Beam et Dask, où elles
# s'appliquent partition par partition ; la trame d'entrée sous Pandas).


def regex_expression(frame: str, params) -> str:
    """`extract` (Pandas n'a pas de groupe 0) : motif entouré d'un groupe, qui devient
    la colonne 0 ; la colonne `group` est alors le groupe `group` du motif ; null sans
    correspondance. `replace` : toutes les correspondances, texte de remplacement
    littéral (`etl.dag.portable`)."""
    source = column(frame, params.column)
    if params.operation.value == "extract":
        return (
            f"{source}.str.extract({py_str('(' + params.pattern + ')')}, expand=True)"
            f"[{int(params.group)}]"
        )
    return (
        f"{source}.str.replace({py_str(params.pattern)}, "
        f"{py_str(params.replacement)}, regex=True)"
    )


def date_parse_expression(frame: str, params) -> str:
    """Forme vérifiée d'abord (`fullmatch`), puis la date (`errors='coerce'`) : une
    valeur mal formée ou impossible (31/02) donne un null, comme dans les autres moteurs."""
    spec = date_spec(params.format)
    source = column(frame, params.column)
    return (
        f"pd.to_datetime({source}.where({source}.str.fullmatch("
        f"{py_str(spec.shape)}, na=False)), format={py_str(spec.strftime)}, "
        f"errors='coerce').dt.strftime({py_str(spec.output_strftime)})"
    )


def bin_expression(frame: str, params) -> str:
    """`[borne, borne suivante[` ; hors bornes ou null : null (`pd.cut`, `right=False`)."""
    return (
        f"pd.cut({column(frame, params.column)}, bins={py_list(params.edges)}, "
        f"labels={py_list(params.labels)}, right=False).astype(object)"
    )


def deduplicate_sort(src: str, params) -> str:
    """Tri stable par l'ordre demandé, nulls en dernier, puis la première ligne par clé."""
    order = [column["name"] for column in params.order_by]
    ascending = [column["direction"] == "asc" for column in params.order_by]
    return (
        f"{src}.sort_values(by={py_list(order)}, ascending={py_literal(ascending)}, "
        f"kind='stable', na_position='last')"
        f".drop_duplicates(subset={py_list(params.keys)}, keep='first')"
    )
