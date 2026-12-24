# SPDX-License-Identifier: Apache-2.0
"""Parameters of the data preparation tasks (2026-09-28).

Fourteen blocks that a user expects from a preparation tool: select, union,
limit, sample, computed column, type conversion, null values (replace,
drop), pivot, unpivot, window, explode of a list, operations on text and
on dates.

Two rules, taken from `codegen.py`:

- **no string is code**: column, separator, replacement value, pivot value… are
  *data* that the visitors emit through the doors of `codegen.py`;
- **the computed column is not a string**: its expression is a TREE
  (`{"type": "multiply", "left": {"type": "column", …}, "right": {"type": "literal", …}}`),
  never a text to be parsed again (`pandas.eval`, SQL, Spark `expr()`): that is what
  makes it translatable into the six languages without opening an injection.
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

# Bounds: a DAG comes from a user, nothing in it is unlimited.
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
            raise UnsafeValueError(f"{what}: '{value}' appears twice")
        seen.add(value)
    return values


def _check_order(columns: List[Dict[str, str]], what: str) -> List[Dict[str, str]]:
    """Same rule as `OrderParams`: `direction` becomes a method name."""
    for column in columns:
        if "name" not in column:
            raise UnsafeValueError(f"{what}: each column must carry a 'name'")
        if column.get("direction", "asc") not in ("asc", "desc"):
            raise UnsafeValueError(
                f"{what}: direction {column.get('direction')!r} refused for the "
                f"column {column['name']!r}, expected 'asc' or 'desc'"
            )
        column.setdefault("direction", "asc")
    return columns


# ── Expression of the computed column ─────────────────────────────────────────


class ColumnExpression(BaseModel):
    type: Literal["column"] = "column"
    name: str = Field(description="Column read.", min_length=1)


class LiteralExpression(BaseModel):
    type: Literal["literal"] = "literal"
    value: Union[StrictInt, StrictFloat] = Field(description="Literal number.")


class BinaryExpression(BaseModel):
    type: Literal["add", "subtract", "multiply", "divide"] = Field(
        description="Arithmetic operation. `divide` always returns a decimal."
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


# ── Parameters ────────────────────────────────────────────────────────────────


class SelectParams(Params):
    columns: List[str] = Field(
        description="Columns kept, in this order.", min_length=1
    )

    @field_validator("columns")
    @classmethod
    def check_unique(cls, columns):
        return _unique(columns, "selection")


class UnionParams(Params):
    distinct: bool = Field(
        default=False,
        description="Remove duplicates after the union (UNION rather than UNION ALL).",
    )


class LimitParams(Params):
    n: int = Field(description="Number of rows kept.", ge=0, le=MAX_LIMIT)


class SampleParams(Params):
    fraction: float = Field(
        description="Fraction of rows kept (Bernoulli draw), in ]0, 1].",
        gt=0,
        le=1,
    )
    seed: Optional[int] = Field(
        default=None, description="Sampling seed.", ge=0, le=2**31 - 1
    )


class ComputeParams(Params):
    column: str = Field(
        description="Produced column (replaced if it exists).", min_length=1
    )
    expression: Expression = Field(description="Arithmetic expression, as a tree.")

    @field_validator("expression")
    @classmethod
    def check_size(cls, expression):
        if expression_nodes(expression) > MAX_EXPRESSION_NODES:
            raise UnsafeValueError(
                f"computed column: expression of more than {MAX_EXPRESSION_NODES} nodes"
            )
        return expression


class CastColumn(BaseModel):
    name: str = Field(min_length=1)
    type: ColumnType


class CastParams(Params):
    columns: List[CastColumn] = Field(
        description="Converted columns and their target type.", min_length=1
    )

    @field_validator("columns")
    @classmethod
    def check_unique(cls, columns):
        _unique([column.name for column in columns], "type conversion")
        return columns


class FillNullParams(Params):
    values: Dict[str, Scalar] = Field(
        description="Replacement value for nulls, per column.", min_length=1
    )


class DropNullParams(Params):
    columns: List[str] = Field(description="Columns examined.", min_length=1)
    how: NullHandling = Field(
        default=NullHandling.ANY,
        description="`any`: one null column is enough; `all`: all must be null.",
    )

    @field_validator("columns")
    @classmethod
    def check_unique(cls, columns):
        return _unique(columns, "null removal")


class PivotParams(Params):
    index: List[str] = Field(description="Columns kept as rows.", min_length=1)
    pivot_column: str = Field(
        description="(Text) column whose values become columns."
    )
    value_column: str = Field(description="Aggregated column.")
    aggregation: PivotAggregation = Field(default=PivotAggregation.SUM)
    pivot_values: List[str] = Field(
        description="Values of `pivot_column` that become columns. Explicit: "
        "the output schema must be known before execution.",
        min_length=1,
        max_length=MAX_PIVOT_VALUES,
    )

    @model_validator(mode="after")
    def check_names(self):
        _unique(self.index, "pivot, kept columns")
        _unique(self.pivot_values, "pivot, values")
        for value in self.pivot_values:
            if value == "":
                raise UnsafeValueError("pivot: a pivot value is empty")
            if value in self.index:
                raise UnsafeValueError(
                    f"pivot: the value '{value}' has the name of a kept column"
                )
        return self


class UnpivotParams(Params):
    id_columns: List[str] = Field(
        default_factory=list, description="Columns kept as is."
    )
    value_columns: List[str] = Field(
        description="Unpivoted columns: each becomes a row.", min_length=1
    )
    variable_column: str = Field(default="variable", min_length=1)
    value_column: str = Field(default="value", min_length=1)

    @model_validator(mode="after")
    def check_names(self):
        _unique(self.id_columns + self.value_columns, "unpivot, columns")
        if self.variable_column == self.value_column:
            raise UnsafeValueError(
                "unpivot: identical 'variable' and 'value' columns"
            )
        for name in (self.variable_column, self.value_column):
            if name in self.id_columns:
                raise UnsafeValueError(
                    f"unpivot: '{name}' has the name of a kept column"
                )
        return self


# Window functions that read a column, and those that take an offset or a
# frame size (2026-10-27).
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
        default_factory=list, description="Partition columns (empty: the whole set)."
    )
    order_by: List[Dict[str, str]] = Field(
        description="Sort within the partition: `[{name, direction}]`.", min_length=1
    )
    column: Optional[str] = Field(
        default=None,
        description="Column read (`cumulative_sum`, `lag`, `lead`, `rolling_sum`, "
        "`rolling_mean`).",
    )
    offset: Optional[int] = Field(
        default=None,
        description="Offset in rows of `lag`/`lead` (default 1).",
        ge=1,
        le=MAX_WINDOW_ROWS,
    )
    size: Optional[int] = Field(
        default=None,
        description="Sliding frame of `rolling_*`, in rows: the current row and "
        "the `size - 1` previous ones of the partition (partial frame at the start).",
        ge=1,
        le=MAX_WINDOW_ROWS,
    )
    output: str = Field(description="Column produced.", min_length=1)

    @field_validator("order_by")
    @classmethod
    def check_order(cls, columns):
        return _check_order(columns, "window")

    @model_validator(mode="after")
    def check_column(self):
        _unique(self.partition_by, "window, partition")
        name = self.function.value
        if self.function in WINDOW_WITH_COLUMN and not self.column:
            raise UnsafeValueError(f"window: `{name}` requires a 'column'")
        if self.function not in WINDOW_WITH_COLUMN and self.column:
            raise UnsafeValueError(f"window: `{name}` takes no 'column'")
        if self.function not in WINDOW_WITH_OFFSET and self.offset is not None:
            raise UnsafeValueError(f"window: `{name}` takes no 'offset'")
        if self.function in WINDOW_WITH_SIZE and self.size is None:
            raise UnsafeValueError(f"window: `{name}` requires a 'size'")
        if self.function not in WINDOW_WITH_SIZE and self.size is not None:
            raise UnsafeValueError(f"window: `{name}` takes no 'size'")
        return self

    @property
    def lag_offset(self) -> int:
        return int(self.offset or 1)


class ExplodeParams(Params):
    column: str = Field(description="Text column split into rows.")
    separator: str = Field(
        description="Separator, taken literally (never a regular expression).",
        min_length=1,
        max_length=256,
    )


class StringParams(Params):
    column: str
    operation: StringOperation
    output: Optional[str] = Field(
        default=None, description="Produced column (default: the column itself)."
    )


class DatePartParams(Params):
    column: str = Field(description="Text column in ISO `YYYY-MM-DD` format.")
    part: DatePart
    output: str = Field(description="Output column (integer).", min_length=1)


# ── Lot "functions" (2026-10-27) ────────────────────────────────────────────


class DeduplicateParams(Params):
    """One row per key: the FIRST according to `order_by` (nulls last).

    `distinct` keeps an arbitrary row; here the user says which one (the most
    recent, the most expensive…). For two rows of the same key tied on `order_by`,
    which one remains is not guaranteed (as in SQL)."""

    keys: List[str] = Field(description="Key columns.", min_length=1)
    order_by: List[Dict[str, str]] = Field(
        description="Order within the key, `[{name, direction}]`: the first row remains.",
        min_length=1,
    )

    @field_validator("order_by")
    @classmethod
    def check_order(cls, columns):
        return _check_order(columns, "deduplication")

    @model_validator(mode="after")
    def check_names(self):
        _unique(self.keys, "deduplication, key")
        _unique([column["name"] for column in self.order_by], "deduplication, order")
        for column in self.order_by:
            if column["name"] in self.keys:
                raise UnsafeValueError(
                    f"deduplication: '{column['name']}' is in the key and in "
                    "the order"
                )
        return self


class RegexParams(Params):
    """Regular expression on a text column: PORTABLE subset
    (`etl.dag.portable`), search (not a full match), case sensitive."""

    column: str = Field(min_length=1)
    operation: RegexOperation
    pattern: str = Field(min_length=1, max_length=256)
    group: int = Field(
        default=1,
        description="`extract`: group returned (0: the whole match).",
        ge=0,
        le=9,
    )
    replacement: str = Field(
        default="",
        description="`replace`: LITERAL text, without backslash or dollar.",
        max_length=256,
    )
    output: Optional[str] = Field(
        default=None, description="Produced column (default: the column itself)."
    )

    @model_validator(mode="after")
    def check_pattern(self):
        groups = check_portable_regex(self.pattern)
        if self.operation == RegexOperation.EXTRACT and self.group > groups:
            raise UnsafeValueError(
                f"regex: group {self.group} requested, the pattern only has {groups}"
            )
        if self.operation == RegexOperation.REPLACE:
            check_literal_replacement(self.replacement)
        return self


class DateParseParams(Params):
    """Text dated in a format of the closed list → ISO text `AAAA-MM-JJ`
    (`AAAA-MM-JJ HH:MM:SS` for a format with a time). Malformed or impossible: null."""

    column: str = Field(min_length=1)
    format: DateFormat
    output: Optional[str] = Field(
        default=None, description="Produced column (default: the column itself)."
    )


class BinParams(Params):
    """Binning: `labels[i]` for `edges[i] <= value < edges[i + 1]`; outside the
    bounds or null: null."""

    column: str = Field(min_length=1)
    edges: List[Union[StrictInt, StrictFloat]] = Field(
        description="Strictly increasing bounds.",
        min_length=2,
        max_length=MAX_BINS + 1,
    )
    labels: List[str] = Field(description="One label per interval.", min_length=1)
    output: str = Field(min_length=1)

    @model_validator(mode="after")
    def check_bins(self):
        for value in self.edges:
            if isinstance(value, float) and not math.isfinite(value):
                raise UnsafeValueError("binning: non-finite bound")
        if any(right <= left for left, right in zip(self.edges, self.edges[1:])):
            raise UnsafeValueError(
                "binning: the bounds must be strictly increasing"
            )
        if len(self.labels) != len(self.edges) - 1:
            raise UnsafeValueError(
                f"binning: {len(self.edges) - 1} intervals, "
                f"{len(self.labels)} labels"
            )
        _unique(self.labels, "binning, labels")
        if any(label == "" for label in self.labels):
            raise UnsafeValueError("binning: empty label")
        return self

    def intervals(self):
        """`[(lower bound, upper bound, label)]`."""
        return list(zip(self.edges, self.edges[1:], self.labels))
