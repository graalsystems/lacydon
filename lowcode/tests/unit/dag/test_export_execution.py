# SPDX-License-Identifier: Apache-2.0
"""Complete export EXECUTED (lot L07, §9, F2.2): the Pandas (and PySpark) archive of a local
reference DAG is extracted as in a pod's `/workspace`, then `python src/code.py` runs
in a subprocess (`cwd` = root of the archive).

DAG: CSV read → filter → quality checks (`expect`) → rename → Parquet AND JSON writes.
We check the outputs, the `GRAAL_QUALITY_REPORT` line and the `GRAAL_OPENLINEAGE` line (exact
column lineage), then that a failing `error` check makes the run fail AFTER the report.

PySpark: marked, skipped without `pyspark` or without java (`uv run --group spark pytest …`, with
`JAVA_HOME=$HOME/.local/opt/jdk-17`: it passes on the workstation, measured on 2026-10-10).
"""

import csv
import importlib.util
import json
import os
import shutil
import subprocess
import sys
from pathlib import Path

import pandas as pd
import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from etl.dag.router import router
from tests.unit.dag.codegen_checks import RUNTIME_FILE, write_archive

JDK = Path(os.environ.get("GRAAL_LOWCODE_JDK", Path.home() / ".local/opt/jdk-17"))


def spark_ready():
    if importlib.util.find_spec("pyspark") is None:
        return "pyspark missing: uv run --group spark pytest"
    if not (JDK / "bin" / "java").exists() and shutil.which("java") is None:
        return "no java (JAVA_HOME=$HOME/.local/opt/jdk-17)"
    return None


@pytest.fixture(scope="module")
def client() -> TestClient:
    app = FastAPI()
    app.include_router(router)
    return TestClient(app)


def reference_dag(folder: Path, severity: str = "error", minimum: int = 0) -> dict:
    return {
        "id": "export-reference",
        "tasks": [
            {
                "id": "read",
                "type": "read",
                "params": {
                    "type": "file",
                    "connector": {"type": "local"},
                    "object": {
                        "type": "csv",
                        "header": True,
                        "path": str(folder / "input"),
                    },
                },
            },
            {
                "id": "filter",
                "type": "filter",
                "dependency": ["read"],
                "params": {"type": "greater", "left": "price", "right": "5"},
            },
            {
                "id": "quality",
                "type": "expect",
                "dependency": ["filter"],
                "params": {
                    "checks": [
                        {"check": "not_null", "column": "ville"},
                        {"check": "unique", "columns": ["id"]},
                        {
                            "check": "between",
                            "column": "price",
                            "min": minimum,
                            "max": 100,
                        },
                        {
                            "check": "regex",
                            "column": "ville",
                            "pattern": "[A-Z][A-Za-z' -]+",
                            "severity": "warning",
                        },
                        {"check": "row_count", "min": 1, "max": 10},
                        {
                            "check": "in_set",
                            "column": "ville",
                            "values": ["Nice", "Toulon"],
                            "severity": severity,
                        },
                    ]
                },
            },  # fmt: skip
            {
                "id": "rename",
                "type": "rename",
                "dependency": ["quality"],
                "params": {"old_name": "price", "new_name": "price_ttc"},
            },
            {
                "id": "parquet",
                "type": "write",
                "dependency": ["rename"],
                "params": {
                    "type": "file",
                    "connector": {"type": "local"},
                    "object": {"type": "parquet", "path": str(folder / "output")},
                },
            },
            {
                "id": "json",
                "type": "write",
                "dependency": ["rename"],
                "params": {
                    "type": "file",
                    "connector": {"type": "local"},
                    "object": {"type": "json", "path": str(folder / "output")},
                },
            },
        ],
    }


def write_input(folder: Path):
    with (folder / "input.csv").open("w", newline="", encoding="utf-8") as handle:
        writer = csv.writer(handle)
        writer.writerow(["id", "ville", "price"])
        writer.writerow(["1", "Nice", "10"])
        writer.writerow(["2", "Toulon", "20"])
        writer.writerow(["3", "L'Isle-sur-la-Sorgue", "6"])
        writer.writerow(["4", "Rennes", "2"])


def run(client, folder: Path, language: str, dag: dict):
    response = client.post(
        "/tasks/actions", json={"type": "code", "language": language, "dag": dag}
    )
    assert response.status_code == 200, response.text[:500]
    root = folder / "archive"
    script = write_archive(response.content, root)
    assert (root / RUNTIME_FILE).exists()
    env = {
        **os.environ,
        "GRAAL_TENANT": "acme",
        "GRAAL_PROJECT": "demo",
        "GRAAL_JOB": "export-reference",
        "GRAAL_RUN": "0b6b2f0e-6a8e-4c43-9a59-5f0e4d0c7a11",
        "GRAAL_LINEAGE_FILE": str(folder / "openlineage.json"),
    }
    if language == "pyspark":
        if (JDK / "bin" / "java").exists():
            env["JAVA_HOME"] = str(JDK)
            env["PATH"] = f"{JDK / 'bin'}{os.pathsep}{env['PATH']}"
        env["PYSPARK_PYTHON"] = sys.executable
        code = script.read_text(encoding="utf-8").replace(
            ".getOrCreate()",
            ".master('local[1]').config('spark.ui.enabled', 'false')"
            ".config('spark.sql.shuffle.partitions', '1').getOrCreate()",
            1,
        )
        script.write_text(code, encoding="utf-8")
    completed = subprocess.run(
        [sys.executable, "src/code.py"],
        cwd=root,
        env=env,
        capture_output=True,
        text=True,
        timeout=600,
        check=False,
    )
    lines = {}
    for line in completed.stdout.splitlines():
        prefix, _, payload = line.partition(" ")
        if prefix.startswith("GRAAL_"):
            assert prefix not in lines, f"{prefix} written twice"
            lines[prefix] = json.loads(payload)
    return completed, lines


EXPECTED_LINEAGE = {
    "id": [("file", "input.csv", "id")],
    "ville": [("file", "input.csv", "ville")],
    "price_ttc": [("file", "input.csv", "price")],
}


def check_lineage(event: dict, folder: Path, language: str):
    assert event["eventType"] == "COMPLETE"
    assert event["producer"] == "https://graal.systems/lowcode"
    assert event["schemaURL"].startswith("https://openlineage.io/spec/2-0-2/")
    assert event["run"]["runId"] == "0b6b2f0e-6a8e-4c43-9a59-5f0e4d0c7a11"
    assert event["job"] == {"namespace": "acme", "name": "export-reference"}
    assert [(d["namespace"], d["name"]) for d in event["inputs"]] == [
        ("file", str(folder / "input.csv"))
    ]
    # Order of the writes = topological order of the DAG (unspecified between two siblings).
    assert sorted(d["name"] for d in event["outputs"]) == [
        str(folder / "output.json"),
        str(folder / "output.parquet"),
    ]
    for output in event["outputs"]:
        fields = output["facets"]["columnLineage"]["fields"]
        resolved = {
            name: [
                (f["namespace"], Path(f["name"]).name, f["field"])
                for f in field["inputFields"]
            ]
            for name, field in fields.items()
        }
        assert resolved == EXPECTED_LINEAGE, language
        names = [f["name"] for f in output["facets"]["schema"]["fields"]]
        assert names == ["id", "ville", "price_ttc"]
    assert json.loads((folder / "openlineage.json").read_text()) == event


def check_report(report: dict, status: str):
    assert report["version"] == 1
    assert report["status"] == status
    assert report["tenant"] == "acme" and report["run"].startswith("0b6b2f0e")
    by_check = {c["check"]: c for c in report["checks"]}
    assert by_check["not_null"]["status"] == "passed"
    assert by_check["not_null"]["observed"] == {"rows": 3, "nulls": 0}
    assert by_check["unique"]["observed"] == {"rows": 3, "duplicate_rows": 0}
    assert by_check["between"]["observed"]["min"] == 6
    assert by_check["between"]["observed"]["max"] == 20
    # "L'Isle-sur-la-Sorgue" matches the pattern; the set {Nice, Toulon} does not contain it.
    assert by_check["regex"]["status"] == "passed"
    assert by_check["row_count"]["observed"] == {"rows": 3}
    assert by_check["in_set"]["status"] == "failed"
    assert by_check["in_set"]["observed"] == {"rows": 3, "outside": 1}
    # Never a row value in the report: only counters and min/max.
    assert "Isle" not in json.dumps(report)


def read_json_output(path: Path) -> pd.DataFrame:
    if path.is_dir():  # Spark: a directory of part-* files
        return pd.concat(
            [pd.read_json(p, lines=True) for p in sorted(path.glob("part-*.json"))],
            ignore_index=True,
        )
    return pd.read_json(path, lines=True)


LANGUAGES = [
    pytest.param("pandas", id="pandas"),
    pytest.param(
        "pyspark",
        id="pyspark",
        marks=[
            pytest.mark.pyspark,
            pytest.mark.skipif(spark_ready() is not None, reason=str(spark_ready())),
        ],
    ),
]


@pytest.mark.parametrize("language", LANGUAGES)
def test_exported_archive_runs_with_report_and_lineage(client, tmp_path, language):
    write_input(tmp_path)
    completed, lines = run(
        client, tmp_path, language, reference_dag(tmp_path, severity="warning")
    )
    assert completed.returncode == 0, completed.stderr[-3000:]

    parquet = pd.read_parquet(tmp_path / "output.parquet").sort_values("id")
    assert list(parquet.columns) == ["id", "ville", "price_ttc"]
    assert parquet["ville"].tolist() == ["Nice", "Toulon", "L'Isle-sur-la-Sorgue"]
    as_json = read_json_output(tmp_path / "output.json").sort_values("id")
    assert as_json["price_ttc"].tolist() == [10, 20, 6]

    check_report(lines["GRAAL_QUALITY_REPORT"], "warning")
    check_lineage(lines["GRAAL_OPENLINEAGE"], tmp_path, language)


@pytest.mark.parametrize("language", LANGUAGES)
def test_failed_error_check_fails_the_run_after_the_report(client, tmp_path, language):
    write_input(tmp_path)
    completed, lines = run(
        client, tmp_path, language, reference_dag(tmp_path, severity="error")
    )
    assert completed.returncode != 0
    assert "QualityCheckError" in completed.stderr
    check_report(lines["GRAAL_QUALITY_REPORT"], "failed")
    event = lines["GRAAL_OPENLINEAGE"]
    assert event["eventType"] == "FAIL"
    # Nothing was written: the check blocks the downstream tasks.
    assert event["outputs"] == []
    assert not (tmp_path / "output.parquet").exists()
