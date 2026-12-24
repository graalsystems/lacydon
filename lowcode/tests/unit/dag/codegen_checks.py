# SPDX-License-Identifier: Apache-2.0
"""Tools to check the generated code (C2 b, 2026-09-27 review).

This module is not a test suite: it gives the injection tests and the reference DAG
tests the means to say "this code is valid" and "this value stayed data".

- Python: `ast.parse`, then a **shape** of the tree where each constant is replaced
  by its type alone. Two pieces of code with the same shape differ only by their literals:
  if the code of an injection payload has the same shape as that of a harmless value,
  the payload added neither a call, nor a statement, nor an operator.
- Java: a lexical analyzer (translation of `\\uXXXX` included, JLS §3.3) that returns the
  sequence of tokens, string literals replaced by a marker. Same reasoning.
  When a JDK is present, `javac_parse` additionally has javac parse the sources
  (syntactic analysis only: the Spark and Flink jars are not there).
"""

import ast
import base64
import io
import shutil
import string
import subprocess
import sys
import zipfile
from pathlib import Path
from typing import Dict, List, Optional

from etl.dag.schemas.dag import Dag
from etl.dag.schemas.enums import LanguageType

JAVA_SYNTAX = Path(__file__).parent / "java" / "JavaSyntax.java"


# ── Generation ────────────────────────────────────────────────────────────────


def unzip(content: bytes) -> Dict[str, str]:
    archive = zipfile.ZipFile(io.BytesIO(content))
    return {name: archive.read(name).decode() for name in archive.namelist()}


RUNTIME_FILE = "src/graal_runtime.py"
SQL_FILE = "src/pipeline.sql"
RUNNER_FILE = "src/code.py"


def code_file(files: Dict[str, str]) -> str:
    """The code file of the archive (`src/code.py` or `*Pipeline.java`).

    Pandas and PySpark also bundle the static runtime module `src/graal_runtime.py`
    (lot L07): it is not the code of the DAG, it is identical in all archives.
    DuckDB (2026-10-27): the code of the DAG is `src/pipeline.sql` (`src/code.py` is the
    launcher, frozen)."""
    if SQL_FILE in files:
        return files[SQL_FILE]
    names = [
        name
        for name in files
        if name.endswith((".py", ".java")) and name != RUNTIME_FILE
    ]
    assert len(names) == 1, names
    return files[names[0]]


def write_archive(content: bytes, root: Path) -> Path:
    """Extracts the archive into `root` (like a pod's `/workspace`); returns `src/code.py`."""
    zipfile.ZipFile(io.BytesIO(content)).extractall(root)
    return root / "src" / "code.py"


def generate(dag: dict, language: LanguageType) -> Dict[str, str]:
    """Code produced by the visitors, without the router's schema verification."""
    return unzip(Dag.model_validate(dag).get_zipped_code(language).getvalue())


# ── Python ────────────────────────────────────────────────────────────────────


class _Blank(ast.NodeTransformer):
    def visit_Constant(self, node):
        return ast.Constant(value=type(node.value).__name__)


def py_shape(code: str) -> str:
    """Shape of the tree: the tree without the value of the constants."""
    return ast.dump(_Blank().visit(ast.parse(code)))


def py_strings(code: str) -> List[str]:
    return [
        node.value
        for node in ast.walk(ast.parse(code))
        if isinstance(node, ast.Constant) and isinstance(node.value, str)
    ]


FORBIDDEN_NAMES = {"eval", "exec", "compile", "__import__", "getattr"}
FORBIDDEN_ATTRIBUTES = {"system", "popen", "Popen", "check_output", "spawnl", "execv"}


def py_forbidden_calls(code: str, allow_getattr: bool = False) -> List[str]:
    """Calls that have no business in a generated pipeline."""
    found = []
    for node in ast.walk(ast.parse(code)):
        if not isinstance(node, ast.Call):
            continue
        func = node.func
        if isinstance(func, ast.Name) and func.id in FORBIDDEN_NAMES:
            if not (allow_getattr and func.id == "getattr"):
                found.append(func.id)
        if isinstance(func, ast.Attribute) and func.attr in FORBIDDEN_ATTRIBUTES:
            found.append(func.attr)
    return found


# ── Java ──────────────────────────────────────────────────────────────────────


class JavaLexError(ValueError):
    pass


def java_unicode_unescape(source: str) -> str:
    """Translation of the `\\uXXXX` that javac does BEFORE lexical analysis (JLS §3.3).

    A backslash only opens a Unicode escape if it is preceded by an even number
    of contiguous backslashes in the raw source.
    """
    out = []
    i = 0
    n = len(source)
    while i < n:
        char = source[i]
        if char == "\\" and i + 1 < n and source[i + 1] == "u":
            backslashes = 0
            k = i - 1
            while k >= 0 and source[k] == "\\":
                backslashes += 1
                k -= 1
            if backslashes % 2 == 0:
                j = i + 1
                while j < n and source[j] == "u":
                    j += 1
                digits = source[j : j + 4]
                if len(digits) != 4 or any(d not in string.hexdigits for d in digits):
                    raise JavaLexError(f"invalid Unicode escape at {i}")
                out.append(chr(int(digits, 16)))
                i = j + 4
                continue
        out.append(char)
        i += 1
    # Java counts in UTF-16 units: the surrogate pairs are recombined
    # (`😀` → 😀) and lone surrogates are kept as they are.
    return (
        "".join(out)
        .encode("utf-16-le", "surrogatepass")
        .decode("utf-16-le", "surrogatepass")
    )


_JAVA_SIMPLE_ESCAPES = {
    "n": "\n",
    "t": "\t",
    "r": "\r",
    "b": "\b",
    "f": "\f",
    "s": " ",
    '"': '"',
    "'": "'",
    "\\": "\\",
}


def _java_string_body(text: str, start: int, quote: str):
    """Reads a literal from `start` (after the quote); returns (value, end)."""
    value = []
    i = start
    while i < len(text):
        char = text[i]
        if char == quote:
            return "".join(value), i + 1
        if char in "\r\n":
            raise JavaLexError("line break in a literal")
        if char == "\\":
            nxt = text[i + 1] if i + 1 < len(text) else ""
            if nxt in _JAVA_SIMPLE_ESCAPES:
                value.append(_JAVA_SIMPLE_ESCAPES[nxt])
                i += 2
                continue
            if nxt in "01234567":
                j = i + 1
                limit = 3 if nxt in "0123" else 2
                while j < len(text) and j - (i + 1) < limit and text[j] in "01234567":
                    j += 1
                value.append(chr(int(text[i + 1 : j], 8)))
                i = j
                continue
            raise JavaLexError(f"invalid escape \\{nxt}")
        value.append(char)
        i += 1
    raise JavaLexError("unterminated literal")


def java_tokens(source: str) -> List[tuple]:
    """Tokens of a Java source: ('STR', value), ('CHR', value) or ('TOK', text)."""
    text = java_unicode_unescape(source)
    tokens = []
    i = 0
    n = len(text)
    while i < n:
        char = text[i]
        if char.isspace():
            i += 1
        elif text.startswith("//", i):
            while i < n and text[i] not in "\r\n":
                i += 1
        elif text.startswith("/*", i):
            end = text.find("*/", i + 2)
            if end < 0:
                raise JavaLexError("unterminated comment")
            i = end + 2
        elif text.startswith('"""', i):
            raise JavaLexError("text block: never emitted by the visitors")
        elif char == '"':
            value, i = _java_string_body(text, i + 1, '"')
            tokens.append(("STR", value))
        elif char == "'":
            value, i = _java_string_body(text, i + 1, "'")
            tokens.append(("CHR", value))
        elif char.isalpha() or char in "_$":
            j = i + 1
            while j < n and (text[j].isalnum() or text[j] in "_$"):
                j += 1
            tokens.append(("TOK", text[i:j]))
            i = j
        elif char.isdigit():
            j = i + 1
            while j < n and (text[j].isalnum() or text[j] in "_."):
                j += 1
            tokens.append(("NUM", text[i:j]))
            i = j
        else:
            tokens.append(("TOK", char))
            i += 1
    return tokens


def java_shape(source: str) -> List[tuple]:
    """The tokens, literals reduced to their type."""
    return [
        (kind, None if kind in ("STR", "CHR") else text)
        for kind, text in java_tokens(source)
    ]


def java_strings(source: str) -> List[str]:
    return [text for kind, text in java_tokens(source) if kind == "STR"]


# ── javac ─────────────────────────────────────────────────────────────────────


def java_available() -> bool:
    return shutil.which("java") is not None


def javac_parse(files: Dict[str, str], workdir: Path) -> Optional[Dict[str, dict]]:
    """Syntactic analysis by javac of several sources, in a single JVM launch.

    Returns, per name, `{"errors": [...], "shape": str, "strings": [...]}`; `None` if no
    `java` is available. The shape lists the nodes of the javac tree with the names
    of identifiers and members, without the value of the literals.
    """
    if not java_available():
        return None
    paths = {}
    for index, (name, source) in enumerate(files.items()):
        path = workdir / f"Source{index}.java"
        path.write_text(source, encoding="utf-8")
        paths[str(path)] = name
    completed = subprocess.run(
        ["java", str(JAVA_SYNTAX), *paths],
        capture_output=True,
        text=True,
        timeout=600,
        check=False,
    )
    assert completed.returncode == 0, completed.stderr
    results: Dict[str, dict] = {}
    current = None
    for line in completed.stdout.splitlines():
        kind, _, payload = line.partition(" ")
        if kind == "FILE":
            current = {"errors": [], "shape": "", "strings": []}
            results[paths[payload]] = current
        elif kind == "ERROR":
            current["errors"].append(payload)
        elif kind == "SHAPE":
            current["shape"] = payload
        elif kind == "STRING":
            current["strings"].append(base64.b64decode(payload).decode("utf-8"))
    return results


# ── SQL (export DuckDB, 2026-10-27) ───────────────────────────────────────────


class SqlLexError(ValueError):
    pass


def _sql_quoted(text: str, start: int, quote: str):
    """Reads a SQL literal from `start` (after the delimiter): a doubled delimiter
    is the delimiter itself, the backslash escapes NOTHING (standard SQL)."""
    value = []
    i = start
    while i < len(text):
        if text[i] == quote:
            if text[i + 1 : i + 2] == quote:
                value.append(quote)
                i += 2
                continue
            return "".join(value), i + 1
        value.append(text[i])
        i += 1
    raise SqlLexError("unterminated literal")


def sql_tokens(source: str) -> List[tuple]:
    """Tokens of a SQL script: ('STR', value), ('IDENT', name), ('NUM', text),
    ('TOK', text). `--` comments are discarded."""
    tokens = []
    i = 0
    n = len(source)
    while i < n:
        char = source[i]
        if char.isspace():
            i += 1
        elif source.startswith("--", i):
            while i < n and source[i] != "\n":
                i += 1
        elif source.startswith("/*", i):
            raise SqlLexError("block comment: never emitted by the visitor")
        elif char == "'":
            value, i = _sql_quoted(source, i + 1, "'")
            tokens.append(("STR", value))
        elif char == '"':
            value, i = _sql_quoted(source, i + 1, '"')
            tokens.append(("IDENT", value))
        elif char.isalpha() or char == "_":
            j = i + 1
            while j < n and (source[j].isalnum() or source[j] == "_"):
                j += 1
            tokens.append(("TOK", source[i:j].upper()))
            i = j
        elif char.isdigit():
            j = i + 1
            while j < n and (source[j].isalnum() or source[j] in "._+-"):
                if source[j] in "+-" and source[j - 1] not in "eE":
                    break
                j += 1
            tokens.append(("NUM", source[i:j]))
            i = j
        else:
            tokens.append(("TOK", char))
            i += 1
    return tokens


def sql_shape(source: str) -> List[tuple]:
    """The tokens, literals and identifiers reduced to their type."""
    return [
        (kind, None if kind in ("STR", "IDENT") else text)
        for kind, text in sql_tokens(source)
    ]


def sql_strings(source: str) -> List[str]:
    return [text for kind, text in sql_tokens(source) if kind in ("STR", "IDENT")]


def run_archive(content: bytes, root: Path, timeout: int = 600):
    """Extracts the archive and runs `src/code.py` (Polars, DuckDB); returns the process."""
    script = write_archive(content, root / "archive")
    return subprocess.run(
        [sys.executable, str(script)],
        cwd=root,
        capture_output=True,
        text=True,
        timeout=timeout,
        check=False,
    )
