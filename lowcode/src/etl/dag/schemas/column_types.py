# SPDX-License-Identifier: Apache-2.0
"""Column type families, for the schema verification of the preparation tasks.

The schema of a DAG carries free type names (`structure` of the reads); the write
visitors only accept the five values of `SparkTypes` (`int32`, `int64`, `str`,
`bool`, `double`). Here, a type name is filed into a family, and an unknown name stays
**unknown**: the verification only refuses what it knows to be incompatible.
"""

from typing import Optional

INT = "int"
FLOAT = "float"
STR = "str"
BOOL = "bool"
# ADR 0120 (2026-11-14): list of float32 of fixed dimension (Pandas and PySpark only).
VECTOR = "vector"

_FAMILIES = {
    **{name: INT for name in ("int32", "int64", "int", "integer", "long", "bigint")},
    **{name: FLOAT for name in ("double", "float", "float32", "float64")},
    **{name: STR for name in ("str", "string")},
    **{name: BOOL for name in ("bool", "boolean")},
    VECTOR: VECTOR,
}


def family(type_name) -> Optional[str]:
    return _FAMILIES.get(str(type_name).strip().lower())


def is_numeric(type_name) -> bool:
    return family(type_name) in (INT, FLOAT)


def numeric_result(*type_names: str) -> str:
    """Type of a sum, a product…: `double` if there is a decimal, otherwise the widest
    integer (`int64` as soon as one operand is)."""
    families = [family(name) for name in type_names]
    if FLOAT in families:
        return "double"
    if any(
        str(name).strip().lower() in ("int64", "long", "bigint") for name in type_names
    ):
        return "int64"
    return "int32"


def literal_type(value) -> str:
    """Type of a JSON literal."""
    if isinstance(value, bool):
        return "bool"
    if isinstance(value, int):
        return "int32" if -(2**31) <= value < 2**31 else "int64"
    if isinstance(value, float):
        return "double"
    return "str"


def accepts(column_type, value) -> bool:
    """Does a replacement value suit the column? (unknown: yes)."""
    target = family(column_type)
    if target is None:
        return True
    if isinstance(value, bool):
        return target == BOOL
    if isinstance(value, int):
        return target in (INT, FLOAT)
    if isinstance(value, float):
        return target == FLOAT
    return target == STR
