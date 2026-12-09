# SPDX-License-Identifier: Apache-2.0
"""Le code Pandas généré S'EXÉCUTE sur des données à apostrophes, et une charge
d'injection y reste une donnée.

Chantier C2 (b), revue du 2026-09-27. `ast.parse` prouve qu'un code s'analyse ; ce
test prouve qu'il tourne et rend le bon résultat : lecture CSV → filtre sur
« Provence-Alpes-Côte d'Azur » (et sur une valeur piégée) → agrégation sur une colonne
« prix d'achat » → renommage → tri → écriture CSV. Le code est lancé dans un processus
à part, avec le Python du projet (pandas est une dépendance d'exécution du moteur).

PySpark n'est pas une dépendance du projet : son exécution n'est pas couverte ici.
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
PRICE = "prix d'achat"
RENAMED = 'prix "moyen" \\ TTC'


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
                "id": "lecture",
                "type": "read",
                "params": {
                    "type": "file",
                    "connector": {"type": "local"},
                    "structure": structure,
                    "object": {
                        "type": "csv",
                        "header": True,
                        "path": str(folder / "entree"),
                    },
                },
            },
            {
                "id": "filtre-paca",
                "type": "filter",
                "dependency": ["lecture"],
                "params": {
                    "type": "and",
                    "conditions": [
                        {"type": "equal", "left": "region", "right": PACA},
                        {"type": "not_equal", "left": "ville", "right": trap},
                    ],
                },
            },
            {
                "id": "moyenne",
                "type": "aggregation",
                "dependency": ["filtre-paca"],
                "params": {
                    "group_columns": ["region"],
                    "aggregations": [{"type": "mean", "columns": [PRICE]}],
                },
            },
            {
                "id": "renommage",
                "type": "rename",
                "dependency": ["moyenne"],
                "params": {"old_name": f"mean_{PRICE}", "new_name": RENAMED},
            },
            {
                "id": "tri",
                "type": "order",
                "dependency": ["renommage"],
                "params": {"columns": [{"name": RENAMED, "direction": "desc"}]},
            },
            {
                "id": "ecriture",
                "type": "write",
                "dependency": ["tri"],
                "params": {
                    "type": "file",
                    "connector": {"type": "local"},
                    "object": {
                        "type": "csv",
                        "header": True,
                        "path": str(folder / "sortie"),
                    },
                },
            },
        ],
    }


def test_generated_pandas_code_runs_on_apostrophes(tmp_path: Path):
    sentinel = tmp_path / "INJECTION"
    trap = f"x') ; __import__('pathlib').Path({str(sentinel)!r}).touch() ; ('"

    with (tmp_path / "entree.csv").open("w", newline="", encoding="utf-8") as handle:
        writer = csv.writer(handle)
        writer.writerow(["region", "ville", PRICE])
        writer.writerow([PACA, "Nice", "10"])
        writer.writerow([PACA, "Toulon", "20"])
        writer.writerow([PACA, "L'Isle-sur-la-Sorgue", "6"])
        writer.writerow(
            [PACA, trap, "1000"]
        )  # la valeur piégée : filtrée, pas exécutée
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

    assert not sentinel.exists(), "la charge d'injection a été exécutée"
    with (tmp_path / "sortie.csv").open(encoding="utf-8", newline="") as handle:
        rows = list(csv.DictReader(handle))
    assert rows == [{"region": PACA, RENAMED: "12.0"}]
