# SPDX-License-Identifier: Apache-2.0
"""Ce qui doit vouloir dire LA MÊME CHOSE dans les huit moteurs (2026-10-27).

Deux familles de valeurs du DAG traversent les moteurs sans traduction mot à mot :

- **les expressions régulières** (`regex`) : Python `re` (Pandas, Dask, Beam), Java
  `java.util.regex` (Spark, Flink), Rust `regex` (Polars) et RE2 (DuckDB) n'ont pas la
  même grammaire. On n'accepte qu'un sous-ensemble COMMUN, où un motif a le même sens
  partout ; le reste est refusé (422) en le nommant, plutôt que de rendre un résultat
  différent selon le moteur ;
- **les formats de date** (`date_parse`) : une liste fermée, traduite ici en motif
  `strftime` (Pandas, Polars, DuckDB) et en motif `DateTimeFormatter` (Spark, Flink),
  précédée d'une expression régulière de forme commune (deux chiffres pour le jour…).

Ce module ne produit aucun code : il valide et rend des données, que les visiteurs
émettent par les portes de `codegen.py`.
"""

import re
from dataclasses import dataclass
from typing import Dict

from etl.dag.codegen import UnsafeValueError
from etl.dag.schemas.enums import DateFormat

MAX_PATTERN_LENGTH = 256
MAX_REPEAT = 1000

# Après un antislash : un métacaractère rendu littéral, ou l'une des trois classes et
# fins de ligne dont le sens est le même partout. `\w`, `\s`, `\b` sont refusés : ASCII en
# Java et RE2, Unicode en Python (« é », espace insécable) — le même motif ne
# reconnaîtrait pas les mêmes lettres.
_ESCAPABLE = set(".\\-[](){}*+?|^$/")
_CLASSES = {"d", "t", "n"}
_CONTROL = re.compile(r"[\x00-\x1f\x7f]")
_QUANTIFIER = re.compile(r"\{(\d+)(,(\d*))?\}")


def _refuse(pattern: str, why: str):
    raise UnsafeValueError(
        f"expression régulière refusée ({why}) : seul le sous-ensemble commun à "
        "Python, Java, Rust et RE2 est accepté — voir lowcode/README.md, « regex »"
    )


def check_portable_regex(pattern: str) -> int:
    """Vérifie `pattern` ; rend son nombre de groupes capturants."""
    if not isinstance(pattern, str) or not pattern:
        _refuse("", "motif vide")
    if len(pattern) > MAX_PATTERN_LENGTH:
        _refuse(pattern, f"plus de {MAX_PATTERN_LENGTH} caractères")
    if _CONTROL.search(pattern):
        _refuse(pattern, "caractère de contrôle ou fin de ligne")
    in_class = False
    index = 0
    while index < len(pattern):
        char = pattern[index]
        if char == "\\":
            following = pattern[index + 1 : index + 2]
            if following in _ESCAPABLE or following in _CLASSES:
                index += 2
                continue
            _refuse(pattern, f"échappement « \\{following} »")
        if in_class:
            if char == "]":
                in_class = False
            elif char == "[":
                _refuse(pattern, "« [ » dans une classe (union en Java et Rust)")
            elif pattern.startswith(("&&", "--", "~~"), index):
                _refuse(pattern, "opération d'ensemble dans une classe")
            index += 1
            continue
        if char == "[":
            in_class = True
            if pattern.startswith("[:", index) or pattern.startswith("[^:", index):
                _refuse(pattern, "classe POSIX")
            # `]` juste après `[` ou `[^` : littéral en Python, refusé ailleurs.
            skip = 2 if pattern.startswith("[^", index) else 1
            if pattern[index + skip : index + skip + 1] == "]":
                _refuse(pattern, "« ] » en tête de classe")
            index += skip
            continue
        if char == "(" and pattern.startswith("(?", index):
            if not pattern.startswith("(?:", index):
                _refuse(pattern, "groupe spécial « (? » autre que « (?: »")
        if char == "{":
            match = _QUANTIFIER.match(pattern, index)
            if not match or index == 0:
                _refuse(pattern, "« { » hors d'un quantificateur {n}, {n,} ou {n,m}")
            numbers = [int(match.group(1))]
            if match.group(3):
                numbers.append(int(match.group(3)))
            if max(numbers) > MAX_REPEAT:
                _refuse(pattern, f"répétition au-delà de {MAX_REPEAT}")
            index = match.end()
            if pattern[index : index + 1] == "+":
                _refuse(pattern, "quantificateur possessif")
            continue
        if char == "}":
            _refuse(pattern, "« } » isolée")
        if char in "*+?" and pattern[index + 1 : index + 2] == "+":
            _refuse(pattern, "quantificateur possessif")
        index += 1
    if in_class:
        _refuse(pattern, "classe non fermée")
    try:
        compiled = re.compile(pattern)
    except re.error as error:
        _refuse(pattern, f"motif invalide : {error}")
    return compiled.groups


def check_literal_replacement(value: str) -> str:
    """Texte de remplacement : LITTÉRAL partout. `\\` et `$` désignent un groupe en
    Python, Java, Rust ou RE2, chacun à sa façon : refusés plutôt que traduits."""
    if not isinstance(value, str):
        raise UnsafeValueError("remplacement refusé : une chaîne est attendue")
    if "\\" in value or "$" in value:
        raise UnsafeValueError(
            "remplacement : « \\ » et « $ » sont refusés (le texte est littéral, "
            "aucune référence de groupe)"
        )
    if _CONTROL.search(value):
        raise UnsafeValueError(
            "remplacement refusé : caractère de contrôle ou fin de ligne"
        )
    return value


# ── Formats de date ───────────────────────────────────────────────────────────


@dataclass(frozen=True)
class DateSpec:
    shape: str  # expression régulière de la valeur ENTIÈRE (sans ^ ni $)
    strftime: str  # Pandas, Polars, DuckDB
    java: str  # Spark, Flink (DateTimeFormatter)
    has_time: bool

    @property
    def output_strftime(self) -> str:
        return "%Y-%m-%d %H:%M:%S" if self.has_time else "%Y-%m-%d"

    @property
    def output_java(self) -> str:
        return "yyyy-MM-dd HH:mm:ss" if self.has_time else "yyyy-MM-dd"


_D = r"\d{2}"
_Y = r"\d{4}"
_T = r"\d{2}:\d{2}:\d{2}"

DATE_SPECS: Dict[DateFormat, DateSpec] = {
    DateFormat.DD_MM_YYYY: DateSpec(f"{_D}/{_D}/{_Y}", "%d/%m/%Y", "dd/MM/yyyy", False),
    DateFormat.DD_MM_YYYY_DASH: DateSpec(
        f"{_D}-{_D}-{_Y}", "%d-%m-%Y", "dd-MM-yyyy", False
    ),
    DateFormat.DD_MM_YYYY_DOT: DateSpec(
        rf"{_D}\.{_D}\.{_Y}", "%d.%m.%Y", "dd.MM.yyyy", False
    ),
    DateFormat.MM_DD_YYYY: DateSpec(f"{_D}/{_D}/{_Y}", "%m/%d/%Y", "MM/dd/yyyy", False),
    DateFormat.YYYY_MM_DD: DateSpec(f"{_Y}-{_D}-{_D}", "%Y-%m-%d", "yyyy-MM-dd", False),
    DateFormat.YYYYMMDD: DateSpec(r"\d{8}", "%Y%m%d", "yyyyMMdd", False),
    DateFormat.DD_MM_YYYY_TIME: DateSpec(
        f"{_D}/{_D}/{_Y} {_T}", "%d/%m/%Y %H:%M:%S", "dd/MM/yyyy HH:mm:ss", True
    ),
    DateFormat.YYYY_MM_DD_TIME: DateSpec(
        f"{_Y}-{_D}-{_D} {_T}", "%Y-%m-%d %H:%M:%S", "yyyy-MM-dd HH:mm:ss", True
    ),
    DateFormat.YYYY_MM_DD_T_TIME: DateSpec(
        f"{_Y}-{_D}-{_D}T{_T}", "%Y-%m-%dT%H:%M:%S", "yyyy-MM-dd'T'HH:mm:ss", True
    ),
}


def date_spec(date_format: DateFormat) -> DateSpec:
    return DATE_SPECS[DateFormat(date_format)]
