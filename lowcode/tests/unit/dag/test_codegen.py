# SPDX-License-Identifier: Apache-2.0
"""Les portes d'émission de `etl.dag.codegen` (C2 b, revue du 2026-09-27).

Propriété centrale : ce qu'émet `py_str` (resp. `java_str`) se relit, par Python (resp.
par l'analyseur lexical Java de `codegen_checks`), comme UN littéral dont la valeur
est exactement la chaîne d'origine — quelle que soit la chaîne. Vérifiée sur des cas
choisis puis sur 3 000 chaînes aléatoires à graine fixe.
"""

import ast
import random
from enum import Enum

import pytest

from etl.dag.codegen import (
    UnsafeValueError,
    check_port,
    check_sql_identifier,
    check_task_id,
    conf_value,
    java_str,
    java_value,
    py_literal,
    py_str,
    py_value,
    sql_quote,
    var,
)
from tests.unit.dag.codegen_checks import java_tokens

TRICKY = [
    "",
    "Provence-Alpes-Côte d'Azur",
    "x') ; __import__('os').system('id') ; ('",
    'x""" + __import__("os").system("id") + """',
    "x'''",
    "\\",
    "x\\",
    "\\'",
    "a\nb\r\nc\td",
    "\x00\x01\x1b\x7f",
    "{__import__('os').system('id')}",
    "x # commentaire",
    'x"); Runtime.getRuntime().exec("id"); ("',
    "x\\u0022); Runtime.getRuntime().exec(\\u0022id\\u0022); (\\u0022",
    "\\\\u0022",
    "x */ y /* z",
    "  ﻿",
    "emoji 😀 et 𝔘𝔫𝔦𝔠𝔬𝔡𝔢",
    "\ud800 seul",
]


def random_strings(count=3000, seed=20260927):
    rng = random.Random(seed)
    alphabet = (
        list("'\"\\\n\r\t {}()#;*/`$u0x2")
        + [chr(c) for c in range(0, 32)]
        + ["é", "ô", " ", "😀", "\ud800", "\x7f"]
    )
    for _ in range(count):
        yield "".join(rng.choice(alphabet) for _ in range(rng.randint(0, 24)))


# ── Python ────────────────────────────────────────────────────────────────────


@pytest.mark.parametrize("value", TRICKY)
def test_py_str_is_one_literal_with_the_same_value(value):
    emitted = py_str(value)
    assert "\n" not in emitted and "\r" not in emitted
    tree = ast.parse(f"x = {emitted}")
    assert isinstance(tree.body[0].value, ast.Constant)
    assert tree.body[0].value.value == value


def test_py_str_fuzz():
    for value in random_strings():
        assert ast.literal_eval(py_str(value)) == value


def test_py_str_takes_the_value_of_a_str_enum():
    class Mode(str, Enum):
        OVERWRITE = "overwrite"

    # f"{Mode.OVERWRITE}" rend « Mode.OVERWRITE » en Python 3.12+ : on veut la valeur.
    assert py_str(Mode.OVERWRITE) == "'overwrite'"


@pytest.mark.parametrize("value", [None, 3, 1.5, b"x", object()])
def test_py_str_refuses_non_strings(value):
    with pytest.raises(UnsafeValueError):
        py_str(value)


@pytest.mark.parametrize(
    "value, expected",
    [
        ("10", "10"),
        ("007", "7"),  # « 007 » tel quel est une SyntaxError en Python 3
        ("-3", "'-3'"),
        ("3.5", "'3.5'"),
        ("١٢", "'١٢'"),  # isdecimal() l'acceptait : code invalide
        ("10 or 1", "'10 or 1'"),
    ],
)
def test_py_value(value, expected):
    assert py_value(value) == expected


def test_py_literal_round_trip():
    value = {"a'b": [1, 2.5, None, True, 'x\n"y"'], "k": {"endpoint_url": "${E}"}}
    assert ast.literal_eval(py_literal(value)) == value


@pytest.mark.parametrize("value", [float("inf"), float("nan"), object(), {1, 2}])
def test_py_literal_refuses_what_is_not_json(value):
    with pytest.raises(UnsafeValueError):
        py_literal(value)


# ── Java ──────────────────────────────────────────────────────────────────────


def java_read_back(emitted: str) -> str:
    tokens = java_tokens(f"String s = {emitted};")
    strings = [text for kind, text in tokens if kind == "STR"]
    assert tokens[:4] == [
        ("TOK", "String"),
        ("TOK", "s"),
        ("TOK", "="),
        ("STR", strings[0]),
    ]
    assert tokens[4:] == [("TOK", ";")]
    return strings[0]


@pytest.mark.parametrize("value", TRICKY)
def test_java_str_is_one_literal_with_the_same_value(value):
    emitted = java_str(value)
    assert emitted.isascii()
    assert java_read_back(emitted) == value


def test_java_str_fuzz():
    for value in random_strings():
        assert java_read_back(java_str(value)) == value


def test_java_str_neutralises_unicode_escapes():
    # javac traduit `"` en « " » AVANT l'analyse : l'antislash doit être doublé.
    assert java_str("\\u0022") == '"\\\\u0022"'


@pytest.mark.parametrize(
    "value, expected",
    [
        ("10", "10"),
        ("3000000000", "3000000000L"),
        ("99999999999999999999", '"99999999999999999999"'),
        ("-3", '"-3"'),
        ("x", '"x"'),
    ],
)
def test_java_value(value, expected):
    assert java_value(value) == expected


# ── Identifiants ──────────────────────────────────────────────────────────────


@pytest.mark.parametrize(
    "task_id", ["task1", "readS3-2", "filter_house_character", "0a"]
)
def test_task_ids_accepted(task_id):
    assert check_task_id(task_id) == task_id


@pytest.mark.parametrize(
    "task_id", ["", "-a", "_a", "a b", "a.b", "a'b", "é", "a\n", "x" * 129, None, 1]
)
def test_task_ids_rejected(task_id):
    with pytest.raises(UnsafeValueError, match="identifiant de tâche refusé"):
        check_task_id(task_id)


def test_var_maps_hyphen():
    assert var("df", "readS3-2") == "df_readS3_2"
    assert var("table", "filter-3") == "table_filter_3"


@pytest.mark.parametrize("name", ["public", "t", "_x1", "Ma_Table"])
def test_sql_identifier_accepted(name):
    assert check_sql_identifier(name) == name


@pytest.mark.parametrize("name", ["", "1t", "t;drop", "a.b", "t t", "é", "x" * 64])
def test_sql_identifier_rejected(name):
    with pytest.raises(UnsafeValueError, match="refusé"):
        check_sql_identifier(name, "table SQL")


def test_port():
    assert check_port("5432") == "5432"
    for port in ("", "54a", "123456", "5432\n"):
        with pytest.raises(UnsafeValueError):
            check_port(port)


def test_sql_quote_doubles_backticks():
    assert sql_quote("a`b") == "`a``b`"
    assert sql_quote("prix d'achat") == "`prix d'achat`"


@pytest.mark.parametrize("value", ["a\nb", "a\rb", "a#b", "a\x00", "a\x7f"])
def test_conf_value_rejects_line_breaks_comments_and_controls(value):
    with pytest.raises(UnsafeValueError, match="flink-conf.yaml"):
        conf_value(value)


def test_conf_value_key():
    assert conf_value("sv=2021&sig=a%2Fb:c") == "sv=2021&sig=a%2Fb:c"
    assert conf_value("account-1", key=True) == "account-1"
    for key in ("a:b", "a b", "a#b"):
        with pytest.raises(UnsafeValueError):
            conf_value(key, key=True)
