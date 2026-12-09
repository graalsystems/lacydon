# SPDX-License-Identifier: Apache-2.0
"""Outils de vérification du code généré (C2 b, revue du 2026-09-27).

Ce module n'est pas une suite de tests : il fournit aux tests d'injection et aux tests
des DAG de référence les moyens de dire « ce code est valide » et « cette valeur est
restée une donnée ».

- Python : `ast.parse`, puis une **forme** de l'arbre où chaque constante est remplacée
  par son seul type. Deux codes de même forme ne diffèrent que par leurs littéraux :
  si le code d'une charge d'injection a la même forme que celui d'une valeur anodine,
  la charge n'a ajouté ni appel, ni instruction, ni opérateur.
- Java : un analyseur lexical (traduction des `\\uXXXX` comprise, JLS §3.3) qui rend la
  suite des jetons, littéraux chaîne remplacés par un marqueur. Même raisonnement.
  Quand un JDK est présent, `javac_parse` fait en plus analyser les sources par javac
  (analyse syntaxique seule : les jars Spark et Flink ne sont pas là).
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


# ── Génération ────────────────────────────────────────────────────────────────


def unzip(content: bytes) -> Dict[str, str]:
    archive = zipfile.ZipFile(io.BytesIO(content))
    return {name: archive.read(name).decode() for name in archive.namelist()}


RUNTIME_FILE = "src/graal_runtime.py"
SQL_FILE = "src/pipeline.sql"
RUNNER_FILE = "src/code.py"


def code_file(files: Dict[str, str]) -> str:
    """Le fichier de code de l'archive (`src/code.py` ou `*Pipeline.java`).

    Pandas et PySpark embarquent aussi le module d'exécution statique `src/graal_runtime.py`
    (lot L07) : ce n'est pas le code du DAG, il est identique dans toutes les archives.
    DuckDB (2026-10-27) : le code du DAG est `src/pipeline.sql` (`src/code.py` est le
    lanceur, figé)."""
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
    """Extrait l'archive dans `root` (comme `/workspace` d'un pod) ; rend `src/code.py`."""
    zipfile.ZipFile(io.BytesIO(content)).extractall(root)
    return root / "src" / "code.py"


def generate(dag: dict, language: LanguageType) -> Dict[str, str]:
    """Code produit par les visiteurs, sans la vérification de schéma du routeur."""
    return unzip(Dag.model_validate(dag).get_zipped_code(language).getvalue())


# ── Python ────────────────────────────────────────────────────────────────────


class _Blank(ast.NodeTransformer):
    def visit_Constant(self, node):
        return ast.Constant(value=type(node.value).__name__)


def py_shape(code: str) -> str:
    """Forme de l'arbre : l'arbre sans la valeur des constantes."""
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
    """Appels qui n'ont rien à faire dans un pipeline généré."""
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
    """Traduction des `\\uXXXX` que javac fait AVANT l'analyse lexicale (JLS §3.3).

    Un antislash n'ouvre un échappement Unicode que s'il est précédé d'un nombre pair
    d'antislashs contigus dans le source brut.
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
                    raise JavaLexError(f"échappement Unicode invalide à {i}")
                out.append(chr(int(digits, 16)))
                i = j + 4
                continue
        out.append(char)
        i += 1
    # Java compte en unités UTF-16 : on recompose les paires de substitution
    # (`😀` → 😀) et l'on garde les substitutions isolées telles quelles.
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
    """Lit un littéral à partir de `start` (après le guillemet) ; rend (valeur, fin)."""
    value = []
    i = start
    while i < len(text):
        char = text[i]
        if char == quote:
            return "".join(value), i + 1
        if char in "\r\n":
            raise JavaLexError("fin de ligne dans un littéral")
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
            raise JavaLexError(f"échappement invalide \\{nxt}")
        value.append(char)
        i += 1
    raise JavaLexError("littéral non terminé")


def java_tokens(source: str) -> List[tuple]:
    """Jetons d'un source Java : ('STR', valeur), ('CHR', valeur) ou ('TOK', texte)."""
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
                raise JavaLexError("commentaire non terminé")
            i = end + 2
        elif text.startswith('"""', i):
            raise JavaLexError("bloc de texte : jamais émis par les visiteurs")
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
    """Les jetons, littéraux réduits à leur type."""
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
    """Analyse syntaxique par javac de plusieurs sources, en un seul lancement de JVM.

    Rend, par nom, `{"errors": [...], "shape": str, "strings": [...]}` ; `None` si aucun
    `java` n'est disponible. La forme liste les nœuds de l'arbre javac avec les noms
    d'identifiants et de membres, sans la valeur des littéraux.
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
    """Lit un littéral SQL à partir de `start` (après le délimiteur) : le délimiteur
    doublé est le délimiteur lui-même, l'antislash n'échappe RIEN (SQL standard)."""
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
    raise SqlLexError("littéral non terminé")


def sql_tokens(source: str) -> List[tuple]:
    """Jetons d'un script SQL : ('STR', valeur), ('IDENT', nom), ('NUM', texte),
    ('TOK', texte). Les commentaires `--` sont écartés."""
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
            raise SqlLexError("commentaire bloc : jamais émis par le visiteur")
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
    """Les jetons, littéraux et identifiants réduits à leur type."""
    return [
        (kind, None if kind in ("STR", "IDENT") else text)
        for kind, text in sql_tokens(source)
    ]


def sql_strings(source: str) -> List[str]:
    return [text for kind, text in sql_tokens(source) if kind in ("STR", "IDENT")]


def run_archive(content: bytes, root: Path, timeout: int = 600):
    """Extrait l'archive et lance `src/code.py` (Polars, DuckDB) ; rend le processus."""
    script = write_archive(content, root / "archive")
    return subprocess.run(
        [sys.executable, str(script)],
        cwd=root,
        capture_output=True,
        text=True,
        timeout=timeout,
        check=False,
    )
