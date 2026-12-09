# SPDX-License-Identifier: Apache-2.0
"""Familles de types de colonne, pour la vérification de schéma des tâches de préparation.

Le schéma d'un DAG porte des noms de type libres (`structure` des lectures) ; les visiteurs
d'écriture n'acceptent que les cinq valeurs de `SparkTypes` (`int32`, `int64`, `str`,
`bool`, `double`). Ici, on range un nom de type dans une famille, et un nom inconnu reste
**inconnu** : la vérification ne refuse que ce qu'elle sait incompatible.
"""

from typing import Optional

INT = "int"
FLOAT = "float"
STR = "str"
BOOL = "bool"
# ADR 0120 (2026-11-14) : liste de float32 de dimension fixe (Pandas et PySpark seulement).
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
    """Type d'une somme, d'un produit… : `double` s'il y a un décimal, sinon l'entier le
    plus large (`int64` dès qu'un opérande l'est)."""
    families = [family(name) for name in type_names]
    if FLOAT in families:
        return "double"
    if any(
        str(name).strip().lower() in ("int64", "long", "bigint") for name in type_names
    ):
        return "int64"
    return "int32"


def literal_type(value) -> str:
    """Type d'un littéral JSON."""
    if isinstance(value, bool):
        return "bool"
    if isinstance(value, int):
        return "int32" if -(2**31) <= value < 2**31 else "int64"
    if isinstance(value, float):
        return "double"
    return "str"


def accepts(column_type, value) -> bool:
    """Une valeur de remplacement convient-elle à la colonne ? (inconnu : oui)."""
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
