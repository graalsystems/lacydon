# SPDX-License-Identifier: Apache-2.0
"""The code generated for the preparation tasks RUNS and returns the right result.

For each case of `prep_cases.CASES`: the DAG goes through the real route
(`POST /tasks/actions`, action `code`), the code of the archive is run in a separate
process on a small CSV (apostrophes, nulls, separator "|"), and the written output is
compared line by line with the expected result.

| Engine | When |
|---|---|
| Pandas | always (runtime dependency of the engine) |
| Dask | always (`dev` group) |
| PySpark | `uv run --group spark pytest …` and a `java` in the PATH; skipped otherwise |
| Beam | `uv run --with 'apache-beam[dataframe]' pytest …`; skipped otherwise |
| Java Spark, Flink | `GRAAL_LOWCODE_SPARK_CLASSPATH` / `GRAAL_LOWCODE_FLINK_CLASSPATH` (poms of `java/classpath/`) and a JDK 17 (`GRAAL_LOWCODE_JDK`); skipped otherwise |
| Polars, DuckDB (2026-10-27) | always (`dev` group): the whole archive is extracted and `src/code.py` run (DuckDB: the launcher executes `src/pipeline.sql`) |

The generated PySpark session no longer forces `spark.jars.packages` (debt 12 lifted on 2026-10-10);
the test keeps the filter, inert, and only sets `local[1]`, one partition and the UI off.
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
    "dask": None if installed("dask") else "dask missing (dev group)",
    "pyspark": None
    if installed("pyspark") and shutil.which("java")
    else "pyspark or java missing: uv run --group spark pytest",
    "beam": None
    if installed("apache_beam")
    else "apache-beam missing: uv run --with 'apache-beam[dataframe]' pytest",
    "polars": None if installed("polars") else "polars missing (dev group)",
    "duckdb": None if installed("duckdb") else "duckdb missing (dev group)",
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
    dag = case.dag(str(source), str(tmp_path / "output"))

    response = client.post(
        "/tasks/actions", json={"type": "code", "language": language, "dag": dag}
    )
    assert response.status_code == 200, response.text[:500]
    if language in prep_cases.EXPORTS:
        completed = run_archive(response.content, tmp_path)
        assert completed.returncode == 0, completed.stderr[-3000:]
        header, rows = prep_cases.read_output(tmp_path / "output")
        prep_cases.assert_result(case, header, rows)
        return
    files = unzip(response.content)
    code = code_file(files)
    assert py_forbidden_calls(code, allow_getattr=(language == "beam")) == []
    script = tmp_path / "code.py"
    script.write_text(prepare(code, language), encoding="utf-8")
    if (
        RUNTIME_FILE in files
    ):  # Pandas, PySpark: the embedded runtime module (lot L07)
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

    header, rows = prep_cases.read_output(tmp_path / "output")
    prep_cases.assert_result(case, header, rows)


# ── Java Spark and Flink: compiled then run on the JVM ────────────────────────
# Opt-in: it needs the runtime classpath (poms of `java/classpath/`, see their
# header) and a JDK that Spark 3.3 / Flink 1.17 accept (17; `GRAAL_LOWCODE_JDK`).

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
                reason=f"{JVM[language][0]} missing (see tests/unit/dag/java/classpath/)",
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
    # Flink does not write a CSV header (FrameworkVisitor refusal): neither in input nor in output.
    header = language != "flink"
    source = prep_cases.write_input(tmp_path, header=header)
    dag = case.dag(str(source), str(tmp_path / "output"), header)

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
    header_row, rows = prep_cases.read_output(tmp_path / "output", names)
    prep_cases.assert_result(case, header_row, rows)
