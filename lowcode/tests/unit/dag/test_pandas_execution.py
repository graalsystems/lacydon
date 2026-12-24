# SPDX-License-Identifier: Apache-2.0
"""The generated Pandas code RUNS on data with apostrophes, and an injection
payload stays data in it.

Workstream C2 (b), 2026-09-27 review. `ast.parse` proves that code parses; this
test proves that it runs and returns the right result: CSV read → filter on
"Provence-Alpes-Côte d'Azur" (and on a trapped value) → aggregation on a column
"price d'achat" → rename → sort → CSV write. The code is run in a separate
process, with the project's Python (pandas is a runtime dependency of the engine).

PySpark is not a dependency of the project: its execution is not covered here.
"""

import csv
import subprocess
import sys
from pathlib import Path

from fastapi import FastAPI
from fastapi.testclient import TestClient

from etl.dag.router import router
from tests.unit.dag.codegen_checks import (
    RUNTIME_FILE,
    code_file,
    py_forbidden_calls,
    unzip,
)

PACA = "Provence-Alpes-Côte d'Azur"
PRICE = "price d'achat"
RENAMED = 'price "medium" \\ incl. tax'


def build_dag(folder: Path, trap: str) -> dict:
    structure = [
        {"name": "region", "type": "str"},
        {"name": "ville", "type": "str"},
        {"name": PRICE, "type": "double"},
    ]
    return {
        "id": "execution-pandas",
        "tasks": [
            {
                "id": "read",
                "type": "read",
                "params": {
                    "type": "file",
                    "connector": {"type": "local"},
                    "structure": structure,
                    "object": {
                        "type": "csv",
                        "header": True,
                        "path": str(folder / "input"),
                    },
                },
            },
            {
                "id": "filter-paca",
                "type": "filter",
                "dependency": ["read"],
                "params": {
                    "type": "and",
                    "conditions": [
                        {"type": "equal", "left": "region", "right": PACA},
                        {"type": "not_equal", "left": "ville", "right": trap},
                    ],
                },
            },
            {
                "id": "average",
                "type": "aggregation",
                "dependency": ["filter-paca"],
                "params": {
                    "group_columns": ["region"],
                    "aggregations": [{"type": "mean", "columns": [PRICE]}],
                },
            },
            {
                "id": "rename",
                "type": "rename",
                "dependency": ["average"],
                "params": {"old_name": f"mean_{PRICE}", "new_name": RENAMED},
            },
            {
                "id": "tri",
                "type": "order",
                "dependency": ["rename"],
                "params": {"columns": [{"name": RENAMED, "direction": "desc"}]},
            },
            {
                "id": "write",
                "type": "write",
                "dependency": ["tri"],
                "params": {
                    "type": "file",
                    "connector": {"type": "local"},
                    "object": {
                        "type": "csv",
                        "header": True,
                        "path": str(folder / "output"),
                    },
                },
            },
        ],
    }


def test_generated_pandas_code_runs_on_apostrophes(tmp_path: Path):
    sentinel = tmp_path / "INJECTION"
    trap = f"x') ; __import__('pathlib').Path({str(sentinel)!r}).touch() ; ('"

    with (tmp_path / "input.csv").open("w", newline="", encoding="utf-8") as handle:
        writer = csv.writer(handle)
        writer.writerow(["region", "ville", PRICE])
        writer.writerow([PACA, "Nice", "10"])
        writer.writerow([PACA, "Toulon", "20"])
        writer.writerow([PACA, "L'Isle-sur-la-Sorgue", "6"])
        writer.writerow(
            [PACA, trap, "1000"]
        )  # the trapped value: filtered, not executed
        writer.writerow(["Bretagne", "Rennes", "5"])

    app = FastAPI()
    app.include_router(router)
    response = TestClient(app).post(
        "/tasks/actions",
        json={"type": "code", "language": "pandas", "dag": build_dag(tmp_path, trap)},
    )
    assert response.status_code == 200, response.text[:300]
    files = unzip(response.content)
    code = code_file(files)
    assert py_forbidden_calls(code) == []
    script = tmp_path / "code.py"
    script.write_text(code, encoding="utf-8")
    (tmp_path / "graal_runtime.py").write_text(files[RUNTIME_FILE], encoding="utf-8")

    completed = subprocess.run(
        [sys.executable, str(script)],
        cwd=tmp_path,
        capture_output=True,
        text=True,
        timeout=120,
        check=False,
    )
    assert completed.returncode == 0, completed.stderr

    assert not sentinel.exists(), "the injection payload was executed"
    with (tmp_path / "output.csv").open(encoding="utf-8", newline="") as handle:
        rows = list(csv.DictReader(handle))
    assert rows == [{"region": PACA, RENAMED: "12.0"}]
