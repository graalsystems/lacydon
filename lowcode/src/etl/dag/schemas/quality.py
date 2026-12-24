# SPDX-License-Identifier: Apache-2.0
"""Built-in quality checks (`expect`) and per-step preview (`preview`): lot L07, §7 and §13.

`expect` is a pass-through: the output is the input, unchanged; the checks are evaluated at
run time by the embedded module (`graal_runtime.expect`), which writes the
`GRAAL_QUALITY_REPORT` report at the end of the script. A failing `error` check makes the run fail.

The parameters are emitted as is (`py_literal` of the validated model): no string is code,
and the pattern of a `regex` check is compiled HERE so that it is refused early if invalid.
"""

import re
from typing import Annotated, List, Literal, Optional, Union

from pydantic import (
    BaseModel,
    ConfigDict,
    Field,
    StrictBool,
    StrictFloat,
    StrictInt,
    StrictStr,
    field_validator,
    model_validator,
)

from etl.dag.codegen import UnsafeValueError
from etl.dag.schemas.enums import CheckSeverity
from etl.dag.schemas.params import Params

MAX_CHECKS = 64
MAX_SET_VALUES = 1000
MAX_PATTERN = 1024
MAX_PREVIEW_ROWS = 500

Number = Union[StrictInt, StrictFloat]


class _Check(BaseModel):
    model_config = ConfigDict(extra="forbid")
    severity: CheckSeverity = Field(default=CheckSeverity.ERROR)

    def columns_cited(self) -> List[str]:
        column = getattr(self, "column", None)
        return [column] if column is not None else list(getattr(self, "columns", []))


class NotNullCheck(_Check):
    check: Literal["not_null"] = "not_null"
    column: str = Field(min_length=1)


class UniqueCheck(_Check):
    check: Literal["unique"] = "unique"
    columns: List[str] = Field(min_length=1, max_length=32)

    @field_validator("columns")
    @classmethod
    def _unique(cls, value):
        if len(set(value)) != len(value):
            raise UnsafeValueError("unique check: a column appears twice")
        return value


class BetweenCheck(_Check):
    check: Literal["between"] = "between"
    column: str = Field(min_length=1)
    min: Optional[Number] = None
    max: Optional[Number] = None

    @model_validator(mode="after")
    def _bounds(self):
        if self.min is None and self.max is None:
            raise UnsafeValueError("between check: 'min' or 'max' is expected")
        if self.min is not None and self.max is not None and self.min > self.max:
            raise UnsafeValueError("between check: 'min' exceeds 'max'")
        return self


class RegexCheck(_Check):
    """The WHOLE value must match the pattern (nulls ignored: see `not_null`)."""

    check: Literal["regex"] = "regex"
    column: str = Field(min_length=1)
    pattern: str = Field(min_length=1, max_length=MAX_PATTERN)

    @field_validator("pattern")
    @classmethod
    def _compiles(cls, value):
        try:
            re.compile(value)
        except re.error as error:
            raise UnsafeValueError(
                f"regex check: pattern refused, invalid ({error})"
            ) from None
        return value


class RowCountCheck(_Check):
    check: Literal["row_count"] = "row_count"
    min: Optional[StrictInt] = Field(default=None, ge=0)
    max: Optional[StrictInt] = Field(default=None, ge=0)

    @model_validator(mode="after")
    def _bounds(self):
        if self.min is None and self.max is None:
            raise UnsafeValueError(
                "row_count check: 'min' or 'max' is expected"
            )
        if self.min is not None and self.max is not None and self.min > self.max:
            raise UnsafeValueError("row_count check: 'min' exceeds 'max'")
        return self


class FreshnessCheck(_Check):
    """The most recent value of `column` (date or ISO 8601 text, UTC if no time zone) is at
    most `max_age_seconds` old."""

    check: Literal["freshness"] = "freshness"
    column: str = Field(min_length=1)
    max_age_seconds: StrictInt = Field(ge=1, le=10 * 366 * 86400)


class InSetCheck(_Check):
    check: Literal["in_set"] = "in_set"
    column: str = Field(min_length=1)
    values: List[Union[StrictBool, StrictInt, StrictFloat, StrictStr]] = Field(
        min_length=1, max_length=MAX_SET_VALUES
    )


Check = Annotated[
    Union[
        NotNullCheck,
        UniqueCheck,
        BetweenCheck,
        RegexCheck,
        RowCountCheck,
        FreshnessCheck,
        InSetCheck,
    ],
    Field(discriminator="check"),
]


class ExpectParams(Params):
    model_config = ConfigDict(extra="forbid")
    checks: List[Check] = Field(min_length=1, max_length=MAX_CHECKS)

    def checks_literal(self) -> list:
        return [
            check.model_dump(mode="json", exclude_none=True) for check in self.checks
        ]


class PreviewParams(Params):
    model_config = ConfigDict(extra="forbid")
    limit: StrictInt = Field(default=100, ge=1, le=MAX_PREVIEW_ROWS)
