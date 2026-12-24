# SPDX-License-Identifier: Apache-2.0
"""Code shared by the three "pandas-like DataFrame" APIs: Pandas, Dask and Beam DataFrame.

Each function returns a LIST of statements: Dask puts them one per line in
`main()` (the separator of its buffer indents each entry, not the lines of a
multi-line entry). Column names and values all go through `py_str`/`py_literal`;
`src` and `out` are variable names produced by `var()`.
"""

from typing import List

from etl.dag.codegen import py_list, py_literal, py_str
from etl.dag.portable import date_spec
from etl.dag.visitors.expressions import frame_expression

# Target types of a conversion, as NULLABLE pandas types: a null stays a null
# (as in Spark), where `astype("int32")` would fail and `astype(str)` would write "nan".
NULLABLE_TYPES = {
    "int32": "Int32",
    "int64": "Int64",
    "double": "float64",
    "str": "string",
    "bool": "boolean",
}
PIVOT_FUNCTIONS = {"sum": "sum", "mean": "mean", "min": "min", "max": "max"}


def assign(src: str, out: str, pairs) -> str:
    """`out = src.assign(**{"column": expression, …})`: any column name."""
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
    """Tolerant conversion: an unreadable value becomes null (non-ANSI Spark).

    To an integer, the decimal part is TRUNCATED (`np.trunc`), like Spark's `cast`.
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
            # ADR 0120: list of float (JSON text "[0.1, 0.2]" accepted); unreadable → null.
            # Pandas only (FrameworkVisitor refuses Dask and Beam): runtime module.
            expression = f"{source}.map(gr.to_vector)"
        else:
            expression = f"{source}.astype({py_str(NULLABLE_TYPES[kind])})"
        pairs.append((target.name, expression))
    return pairs


def cast(src: str, out: str, params, numeric: str = "pd.to_numeric") -> List[str]:
    return [assign(src, out, cast_pairs(src, params, numeric))]


def assign_per_partition(src: str, out: str, pairs) -> str:
    """`out = src.assign(**{"c": lambda frame: …})`: the expression, written on `frame`,
    is evaluated by pandas on each partition. This is the form Beam accepts for
    what it does not defer (`pd.to_numeric`, `np.trunc`, a scalar)."""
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
    """The separator is taken LITERALLY (`regex=False`).

    Dask's `.str` accessor does not have the `regex` parameter (and pandas reads a separator
    of more than one character as a regular expression): under Dask, the pandas `split`
    is applied partition by partition.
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
        # Spaces only, like `trim` in SQL, Spark and Flink.
        "trim": ".str.strip(' ')",
    }[params.operation.value]
    return [assign(src, out, [(params.output or params.column, source + method)])]


DATE_ATTRIBUTES = {"year": "year", "quarter": "quarter", "month": "month", "day": "day"}


def date_expression(src: str, params, to_datetime: str = "pd.to_datetime") -> str:
    """ISO date (`AAAA-MM-JJ[ HH:MM:SS]`); an unreadable date gives null."""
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
    """Pivot by conditional aggregation (Dask, Beam: neither has a usable
    `pivot_table` here).

    For each value `p`: a temporary column `value if pivot == p, otherwise null`,
    aggregated per group, then masked where no row matched (same result
    as `pivot_table` and Spark: null, not 0, for an absent combination).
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
    # `pivot_<id>`: no other name in the generated code carries this prefix (`var`).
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


# ── "Functions" lot (2026-10-27) ──────────────────────────────────────────────
# The expressions are written on a named frame (`frame` under Beam and Dask, where they
# apply partition by partition; the input frame under Pandas).


def regex_expression(frame: str, params) -> str:
    """`extract` (Pandas has no group 0): pattern wrapped in a group, which becomes
    column 0; column `group` is then group `group` of the pattern; null when there
    is no match. `replace`: all matches, literal replacement
    text (`etl.dag.portable`)."""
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
    """Shape checked first (`fullmatch`), then the date (`errors='coerce'`): a
    malformed or impossible value (31/02) gives null, as in the other engines."""
    spec = date_spec(params.format)
    source = column(frame, params.column)
    return (
        f"pd.to_datetime({source}.where({source}.str.fullmatch("
        f"{py_str(spec.shape)}, na=False)), format={py_str(spec.strftime)}, "
        f"errors='coerce').dt.strftime({py_str(spec.output_strftime)})"
    )


def bin_expression(frame: str, params) -> str:
    """`[bound, next bound[`; out of bounds or null: null (`pd.cut`, `right=False`)."""
    return (
        f"pd.cut({column(frame, params.column)}, bins={py_list(params.edges)}, "
        f"labels={py_list(params.labels)}, right=False).astype(object)"
    )


def deduplicate_sort(src: str, params) -> str:
    """Stable sort by the requested order, nulls last, then the first row per key."""
    order = [column["name"] for column in params.order_by]
    ascending = [column["direction"] == "asc" for column in params.order_by]
    return (
        f"{src}.sort_values(by={py_list(order)}, ascending={py_literal(ascending)}, "
        f"kind='stable', na_position='last')"
        f".drop_duplicates(subset={py_list(params.keys)}, keep='first')"
    )
