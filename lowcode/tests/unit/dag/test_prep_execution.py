# SPDX-License-Identifier: Apache-2.0
"""Le code généré pour les tâches de préparation S'EXÉCUTE et rend le bon résultat.

Pour chaque cas de `prep_cases.CASES` : le DAG passe par la vraie route
(`POST /tasks/actions`, action `code`), le code de l'archive est lancé dans un processus
à part sur un petit CSV (apostrophes, nulls, séparateur « | »), et la sortie écrite est
comparée ligne à ligne au résultat attendu.

| Moteur | Quand |
|---|---|
| Pandas | toujours (dépendance d'exécution du moteur) |
| Dask | toujours (groupe `dev`) |
| PySpark | `uv run --group spark pytest …` et un `java` dans le PATH ; sauté sinon |
| Beam | `uv run --with 'apache-beam[dataframe]' pytest …` ; sauté sinon |
| Java Spark, Flink | `GRAAL_LOWCODE_SPARK_CLASSPATH` / `GRAAL_LOWCODE_FLINK_CLASSPATH` (poms de `java/classpath/`) et un JDK 17 (`GRAAL_LOWCODE_JDK`) ; sautés sinon |
| Polars, DuckDB (2026-10-27) | toujours (groupe `dev`) : l'archive entière est extraite et `src/code.py` lancé (DuckDB : le lanceur exécute `src/pipeline.sql`) |

La session PySpark générée ne force plus `spark.jars.packages` (dette 12 levée le 2026-10-10) ;
le test garde le filtre, inerte, et règle seulement `local[1]`, une partition et l'UI coupée.
"""

import importlib.util
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from etl.dag.router import router
from tests.unit.dag import prep_cases
from tests.unit.dag.codegen_checks import (
    RUNTIME_FILE,
    code_file,
    py_forbidden_calls,
    run_archive,
    unzip,
)


def installed(module: str) -> bool:
    return importlib.util.find_spec(module) is not None


ENGINES = {
    "pandas": None,
    "dask": None if installed("dask") else "dask absent (groupe dev)",
    "pyspark": None
    if installed("pyspark") and shutil.which("java")
    else "pyspark ou java absent : uv run --group spark pytest",
    "beam": None
    if installed("apache_beam")
    else "apache-beam absent : uv run --with 'apache-beam[dataframe]' pytest",
    "polars": None if installed("polars") else "polars absent (groupe dev)",
    "duckdb": None if installed("duckdb") else "duckdb absent (groupe dev)",
}

SPARK_PACKAGES = re.compile(r"\.config\('spark\.jars\.packages',\s*'[^']*'\)")


@pytest.fixture(scope="module")
def client() -> TestClient:
    app = FastAPI()
    app.include_router(router)
    return TestClient(app)


def prepare(code: str, language: str) -> str:
    if language == "pyspark":
        code = SPARK_PACKAGES.sub("", code)
        code = code.replace(
            ".getOrCreate()",
            ".master('local[1]').config('spark.sql.shuffle.partitions', '1')"
            ".config('spark.ui.enabled', 'false').getOrCreate()",
            1,
        )
    return code


PARAMS = [
    pytest.param(
        name,
        language,
        id=f"{name}-{language}",
        marks=[
            pytest.mark.skipif(
                ENGINES[language] is not None, reason=str(ENGINES[language])
            )
        ],
    )
    for name in prep_cases.CASES
    for language in ENGINES
    if (name, language) not in prep_cases.REFUSED
]


@pytest.mark.parametrize("name, language", PARAMS)
def test_generated_code_runs(client, tmp_path: Path, name: str, language: str):
    case = prep_cases.CASES[name]
    source = prep_cases.write_input(tmp_path)
    dag = case.dag(str(source), str(tmp_path / "sortie"))

    response = client.post(
        "/tasks/actions", json={"type": "code", "language": language, "dag": dag}
    )
    assert response.status_code == 200, response.text[:500]
    if language in prep_cases.EXPORTS:
        completed = run_archive(response.content, tmp_path)
        assert completed.returncode == 0, completed.stderr[-3000:]
        header, rows = prep_cases.read_output(tmp_path / "sortie")
        prep_cases.assert_result(case, header, rows)
        return
    files = unzip(response.content)
    code = code_file(files)
    assert py_forbidden_calls(code, allow_getattr=(language == "beam")) == []
    script = tmp_path / "code.py"
    script.write_text(prepare(code, language), encoding="utf-8")
    if (
        RUNTIME_FILE in files
    ):  # Pandas, PySpark : le module d'exécution embarqué (lot L07)
        (tmp_path / "graal_runtime.py").write_text(
            files[RUNTIME_FILE], encoding="utf-8"
        )

    completed = subprocess.run(
        [sys.executable, str(script)],
        cwd=tmp_path,
        capture_output=True,
        text=True,
        timeout=600,
        check=False,
    )
    assert completed.returncode == 0, completed.stderr[-3000:]

    header, rows = prep_cases.read_output(tmp_path / "sortie")
    prep_cases.assert_result(case, header, rows)


# ── Java Spark et Flink : compilés puis exécutés sur la JVM ───────────────────
# Opt-in : il faut le classpath d'exécution (poms de `java/classpath/`, voir leur
# en-tête) et un JDK que Spark 3.3 / Flink 1.17 acceptent (17 ; `GRAAL_LOWCODE_JDK`).

JVM = {
    "java": ("GRAAL_LOWCODE_SPARK_CLASSPATH", "SparkPipeline"),
    "flink": ("GRAAL_LOWCODE_FLINK_CLASSPATH", "FlinkPipeline"),
}
OPENS = [
    f"--add-opens=java.base/{package}=ALL-UNNAMED"
    for package in (
        "java.lang",
        "java.lang.reflect",
        "java.io",
        "java.net",
        "java.nio",
        "java.text",
        "java.time",
        "java.util",
        "java.util.concurrent",
        "java.util.concurrent.atomic",
        "sun.nio.ch",
        "sun.nio.cs",
        "sun.security.action",
        "sun.util.calendar",
    )
] + ["--add-opens=java.sql/java.sql=ALL-UNNAMED"]


def jdk_tool(name: str) -> str:
    home = os.environ.get("GRAAL_LOWCODE_JDK")
    return str(Path(home) / "bin" / name) if home else name


JVM_PARAMS = [
    pytest.param(
        name,
        language,
        id=f"{name}-{language}",
        marks=[
            pytest.mark.skipif(
                not os.environ.get(JVM[language][0]),
                reason=f"{JVM[language][0]} absent (voir tests/unit/dag/java/classpath/)",
            )
        ],
    )
    for name in prep_cases.CASES
    for language in JVM
    if (name, language) not in prep_cases.REFUSED
]


@pytest.mark.parametrize("name, language", JVM_PARAMS)
def test_generated_jvm_code_runs(client, tmp_path: Path, name: str, language: str):
    variable, main = JVM[language]
    classpath = os.environ[variable]
    case = prep_cases.CASES[name]
    # Flink n'écrit pas d'en-tête CSV (refus de FrameworkVisitor) : ni en entrée ni en sortie.
    header = language != "flink"
    source = prep_cases.write_input(tmp_path, header=header)
    dag = case.dag(str(source), str(tmp_path / "sortie"), header)

    response = client.post(
        "/tasks/actions", json={"type": "code", "language": language, "dag": dag}
    )
    assert response.status_code == 200, response.text[:500]
    (tmp_path / f"{main}.java").write_text(code_file(unzip(response.content)))
    classes = tmp_path / "classes"
    compiled = subprocess.run(
        [jdk_tool("javac"), "-nowarn", "--release", "11", "-d", str(classes),
         "-cp", classpath, str(tmp_path / f"{main}.java")],
        capture_output=True, text=True, timeout=600, check=False,
    )  # fmt: skip
    assert compiled.returncode == 0, compiled.stderr[-3000:]
    completed = subprocess.run(
        [jdk_tool("java"), *OPENS, "-Xmx1g", "-cp", f"{classes}{os.pathsep}{classpath}", main],
        cwd=tmp_path, capture_output=True, text=True, timeout=600, check=False,
    )  # fmt: skip
    assert completed.returncode == 0, completed.stderr[-3000:]

    names = None if header else [column for column, _ in case.schema]
    header_row, rows = prep_cases.read_output(tmp_path / "sortie", names)
    prep_cases.assert_result(case, header_row, rows)
