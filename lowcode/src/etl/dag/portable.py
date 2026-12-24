# SPDX-License-Identifier: Apache-2.0
"""What must mean THE SAME THING in the eight engines (2026-10-27).

Two families of DAG values cross the engines without word-for-word translation:

- **regular expressions** (`regex`): Python `re` (Pandas, Dask, Beam), Java
  `java.util.regex` (Spark, Flink), Rust `regex` (Polars) and RE2 (DuckDB) do not have the
  same grammar. Only a COMMON subset is accepted, where a pattern has the same meaning
  everywhere; the rest is refused (422) by naming it, rather than returning a different
  result depending on the engine;
- **date formats** (`date_parse`): a closed list, translated here into a
  `strftime` pattern (Pandas, Polars, DuckDB) and a `DateTimeFormatter` pattern (Spark, Flink),
  preceded by a regular expression of common shape (two digits for the day…).

This module produces no code: it validates and returns data, which the visitors
emit through the gates of `codegen.py`.
"""

import re
from dataclasses import dataclass
from typing import Dict

from etl.dag.codegen import UnsafeValueError
from etl.dag.schemas.enums import DateFormat

MAX_PATTERN_LENGTH = 256
MAX_REPEAT = 1000

# After a backslash: a metacharacter made literal, or one of the three classes and
# line endings whose meaning is the same everywhere. `\w`, `\s`, `\b` are refused: ASCII in
# Java and RE2, Unicode in Python ("é", non-breaking space) — the same pattern would not
# recognize the same letters.
_ESCAPABLE = set(".\\-[](){}*+?|^$/")
_CLASSES = {"d", "t", "n"}
_CONTROL = re.compile(r"[\x00-\x1f\x7f]")
_QUANTIFIER = re.compile(r"\{(\d+)(,(\d*))?\}")


def _refuse(pattern: str, why: str):
    raise UnsafeValueError(
        f"regular expression refused ({why}): only the subset common to "
        "Python, Java, Rust and RE2 is accepted — see lowcode/README.md, 'regex'"
    )


def check_portable_regex(pattern: str) -> int:
    """Checks `pattern`; returns its number of capturing groups."""
    if not isinstance(pattern, str) or not pattern:
        _refuse("", "empty pattern")
    if len(pattern) > MAX_PATTERN_LENGTH:
        _refuse(pattern, f"more than {MAX_PATTERN_LENGTH} characters")
    if _CONTROL.search(pattern):
        _refuse(pattern, "control character or line break")
    in_class = False
    index = 0
    while index < len(pattern):
        char = pattern[index]
        if char == "\\":
            following = pattern[index + 1 : index + 2]
            if following in _ESCAPABLE or following in _CLASSES:
                index += 2
                continue
            _refuse(pattern, f"escape '\\{following}'")
        if in_class:
            if char == "]":
                in_class = False
            elif char == "[":
                _refuse(pattern, "“[” inside a class (union in Java and Rust)")
            elif pattern.startswith(("&&", "--", "~~"), index):
                _refuse(pattern, "set operation inside a class")
            index += 1
            continue
        if char == "[":
            in_class = True
            if pattern.startswith("[:", index) or pattern.startswith("[^:", index):
                _refuse(pattern, "POSIX class")
            # `]` right after `[` or `[^`: literal in Python, refused elsewhere.
            skip = 2 if pattern.startswith("[^", index) else 1
            if pattern[index + skip : index + skip + 1] == "]":
                _refuse(pattern, "“]” at the start of a class")
            index += skip
            continue
        if char == "(" and pattern.startswith("(?", index):
            if not pattern.startswith("(?:", index):
                _refuse(pattern, "special group '(?' other than '(?:'")
        if char == "{":
            match = _QUANTIFIER.match(pattern, index)
            if not match or index == 0:
                _refuse(pattern, "“{” outside a {n}, {n,} or {n,m} quantifier")
            numbers = [int(match.group(1))]
            if match.group(3):
                numbers.append(int(match.group(3)))
            if max(numbers) > MAX_REPEAT:
                _refuse(pattern, f"repetition beyond {MAX_REPEAT}")
            index = match.end()
            if pattern[index : index + 1] == "+":
                _refuse(pattern, "possessive quantifier")
            continue
        if char == "}":
            _refuse(pattern, "lone '}'")
        if char in "*+?" and pattern[index + 1 : index + 2] == "+":
            _refuse(pattern, "possessive quantifier")
        index += 1
    if in_class:
        _refuse(pattern, "unclosed class")
    try:
        compiled = re.compile(pattern)
    except re.error as error:
        _refuse(pattern, f"invalid pattern: {error}")
    return compiled.groups


def check_literal_replacement(value: str) -> str:
    """Replacement text: LITERAL everywhere. `\\` and `$` designate a group in
    Python, Java, Rust or RE2, each in its own way: refused rather than translated."""
    if not isinstance(value, str):
        raise UnsafeValueError("replacement refused: a string is expected")
    if "\\" in value or "$" in value:
        raise UnsafeValueError(
            "replacement: '\\' and '$' are refused (the text is literal, "
            "no group reference)"
        )
    if _CONTROL.search(value):
        raise UnsafeValueError(
            "replacement refused: control character or line break"
        )
    return value


# ── Date formats ──────────────────────────────────────────────────────────────


@dataclass(frozen=True)
class DateSpec:
    shape: str  # regular expression of the WHOLE value (without ^ or $)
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
