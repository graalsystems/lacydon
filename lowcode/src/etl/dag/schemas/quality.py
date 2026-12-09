# SPDX-License-Identifier: Apache-2.0
"""Contrôles qualité intégrés (`expect`) et aperçu par étape (`preview`) — lot L07, §7 et §13.

`expect` est un passe-plat : la sortie est l'entrée, inchangée ; les contrôles sont évalués à
l'exécution par le module embarqué (`graal_runtime.expect`) qui écrit le rapport
`GRAAL_QUALITY_REPORT` en fin de script. Un contrôle `error` en échec fait échouer le run.

Les paramètres sont émis tels quels (`py_literal` du modèle validé) : aucune chaîne n'est du code,
et le motif d'un contrôle `regex` est compilé ICI pour être refusé tôt s'il est invalide.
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
            raise UnsafeValueError("contrôle unique : une colonne figure deux fois")
        return value


class BetweenCheck(_Check):
    check: Literal["between"] = "between"
    column: str = Field(min_length=1)
    min: Optional[Number] = None
    max: Optional[Number] = None

    @model_validator(mode="after")
    def _bounds(self):
        if self.min is None and self.max is None:
            raise UnsafeValueError("contrôle between : « min » ou « max » est attendu")
        if self.min is not None and self.max is not None and self.min > self.max:
            raise UnsafeValueError("contrôle between : « min » dépasse « max »")
        return self


class RegexCheck(_Check):
    """La valeur ENTIÈRE doit correspondre au motif (nulls ignorés : voir `not_null`)."""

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
                f"contrôle regex : motif refusé, invalide ({error})"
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
                "contrôle row_count : « min » ou « max » est attendu"
            )
        if self.min is not None and self.max is not None and self.min > self.max:
            raise UnsafeValueError("contrôle row_count : « min » dépasse « max »")
        return self


class FreshnessCheck(_Check):
    """La valeur la plus récente de `column` (date ou texte ISO 8601, UTC si sans fuseau) a au
    plus `max_age_seconds`."""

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
