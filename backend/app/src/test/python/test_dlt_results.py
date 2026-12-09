# SPDX-License-Identifier: Apache-2.0
"""Tests de templates/dlt_results.py et du crochet d'exception de templates/dlt_sitecustomize.py (ADR 0110, 0111).

Hors Maven (le bout en bout, gabarit rendu et joué en bash, est `DltRunTest`). Bibliothèque standard + pytest. Depuis la
racine du dépôt :

    uv run --no-project --python 3.11 --with pytest python -m pytest -q backend/app/src/test/python/test_dlt_results.py

Les bornes des mesures sont celles de `RunMeasures` (64 Kio, 200 points, 4 dimensions de 64 caractères, nom et clé de
dimension à motif fixe, unités fermées), recopiées ici pour qu'un point que la plateforme écarterait fasse échouer le
test.
"""

from __future__ import annotations

import importlib.util
import io
import json
import os
import pathlib
import re
import subprocess
import sys
from contextlib import redirect_stdout

import pytest

TEMPLATES = pathlib.Path(__file__).resolve().parents[2] / "main" / "resources" / "templates"
RESULTS = TEMPLATES / "dlt_results.py"
SITECUSTOMIZE = TEMPLATES / "dlt_sitecustomize.py"
# Valeurs de test construites (pas des littéraux : gitleaks les prendrait pour des clés).
SECRET = "-".join(["mot", "de", "passe", "qui", "ne", "sort", "pas"])
TOKEN = "".join(["jeton", "Boond", "42", "xyz", "987"])

NAME = re.compile(r"^[a-z][a-z0-9_.]{0,63}$")
DIMENSION_KEY = re.compile(r"^[a-z][a-z0-9_]{0,31}$")
UNITS = {"count", "rows", "bytes", "seconds", "milliseconds", "percent", "ratio", "core_hours", "gib_hours"}


def trace(pipeline, trace_id, step, **extra):
    record = {"trace_id": trace_id, "pipeline": pipeline, "step": step, "duration_seconds": 1.5, "exception": None}
    record.update(extra)
    return json.dumps(record)


def one_run(pipeline="boond", trace_id="t1", tables=None):
    tables = tables or {"candidates": 120, "resources": 30, "_dlt_pipeline_state": 1}
    return [
        trace(pipeline, trace_id, "extract", tables=tables),
        trace(pipeline, trace_id, "normalize", duration_seconds=2.25, tables=tables),
        trace(pipeline, trace_id, "load", duration_seconds=4.0,
              load_packages=[{"load_id": "1.1", "state": "loaded", "completed_tables": sorted(tables),
                              "completed_jobs": len(tables), "failed_jobs": [], "failed_count": 0}]),
        trace(pipeline, trace_id, "run", duration_seconds=8.0),
    ]


@pytest.fixture()
def results(tmp_path, monkeypatch):
    spec = importlib.util.spec_from_file_location("dlt_results", RESULTS)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    monkeypatch.setattr(module, "SECRETS_FILE", str(tmp_path / "unseal.properties"))
    monkeypatch.setattr(module, "TOKENS_DIR", str(tmp_path / "tokens"))
    for name in ("GRAAL_DLT_PIPELINE_NAME", "GRAAL_DLT_PROGRAM", "GRAAL_DLT_STARTED"):
        monkeypatch.delenv(name, raising=False)
    monkeypatch.setenv("GRAAL_DLT_TRACES", str(tmp_path / "traces.jsonl"))
    monkeypatch.setenv("GRAAL_DLT_EXCEPTION", str(tmp_path / "exception.json"))
    module.tmp = tmp_path
    return module


def play(module, lines, exit_code=0, exception=None):
    (module.tmp / "traces.jsonl").write_text("".join(line + "\n" for line in lines), encoding="utf-8")
    if exception is not None:
        (module.tmp / "exception.json").write_text(json.dumps({"line": exception}), encoding="utf-8")
    out = io.StringIO()
    with redirect_stdout(out):
        module.main([str(exit_code)])
    marked = {}
    for line in out.getvalue().splitlines():
        for marker in ("GRAAL_RUN_RESULTS", "GRAAL_RUN_METRICS", "GRAAL_RUN_REPORT"):
            if line.startswith(marker + " "):
                marked[marker] = (line, json.loads(line[len(marker) + 1:]))
    return out.getvalue(), marked


def assert_platform_accepts(line, document):
    """Ce que RunMeasures accepte : sinon le point serait écarté (et compté) par la plateforme."""
    json_part = line[len("GRAAL_RUN_METRICS "):]
    assert len(json_part.encode("utf-8")) <= 64 * 1024
    points = document["metrics"]
    assert 0 < len(points) <= 200
    keys = set()
    for p in points:
        assert NAME.match(p["name"]) and not p["name"].startswith("run."), p
        assert p["unit"] in UNITS, p
        assert isinstance(p["value"], (int, float))
        dims = p.get("dimensions") or {}
        assert len(dims) <= 4
        for k, v in dims.items():
            assert DIMENSION_KEY.match(k) and isinstance(v, str) and 0 < len(v) <= 64, (k, v)
        key = (p["name"], tuple(sorted(dims.items())))
        assert key not in keys, "deux points de même nom et mêmes dimensions"
        keys.add(key)


def by_name(points, name):
    return [p for p in points if p["name"] == name]


def test_metrics_of_a_run(results):
    _, marked = play(results, one_run())
    line, document = marked["GRAAL_RUN_METRICS"]
    assert_platform_accepts(line, document)
    points = document["metrics"]
    assert by_name(points, "dlt.rows_loaded") == [{"name": "dlt.rows_loaded", "value": 150, "unit": "rows"}]
    assert by_name(points, "dlt.tables")[0]["value"] == 2
    assert by_name(points, "dlt.load_packages")[0]["value"] == 1
    assert by_name(points, "dlt.failed_jobs")[0]["value"] == 0
    assert by_name(points, "dlt.pipeline_runs")[0]["value"] == 1
    tables = {p["dimensions"]["table"]: p["value"] for p in by_name(points, "dlt.table.rows_loaded")}
    assert tables == {"candidates": 120, "resources": 30}, "ni _dlt_*, ni double comptage"
    phases = {p["dimensions"]["phase"]: p["value"] for p in by_name(points, "dlt.phase_seconds")}
    assert phases == {"extract": 1.5, "normalize": 2.25, "load": 4.0}
    # le total a son propre nom : la série d'un job (somme des dimensions) vaut le total, pas le double
    assert sum(tables.values()) == by_name(points, "dlt.rows_loaded")[0]["value"]


def test_many_tables_stay_within_bounds_and_sum_to_the_total(results):
    tables = {("table_%03d_" % i) + "x" * 80: i + 1 for i in range(600)}
    _, marked = play(results, one_run(tables=tables))
    line, document = marked["GRAAL_RUN_METRICS"]
    assert_platform_accepts(line, document)
    per_table = by_name(document["metrics"], "dlt.table.rows_loaded")
    assert any(p["dimensions"]["table"] == "(autres)" for p in per_table)
    assert sum(p["value"] for p in per_table) == sum(tables.values()) == by_name(document["metrics"], "dlt.rows_loaded")[0]["value"]
    # les plus grosses tables gardent leur point, nom coupé à 64 caractères
    biggest = max(tables, key=tables.get)
    assert any(p["dimensions"]["table"] == biggest[:64] for p in per_table)


def test_several_pipelines_carry_a_pipeline_dimension(results):
    _, marked = play(results, one_run("boond", "t1") + one_run("webflow", "t2", {"items": 7}))
    line, document = marked["GRAAL_RUN_METRICS"]
    assert_platform_accepts(line, document)
    dims = [p["dimensions"] for p in by_name(document["metrics"], "dlt.table.rows_loaded")]
    assert {"pipeline": "webflow", "table": "items"} in dims
    assert by_name(document["metrics"], "dlt.pipeline_runs")[0]["value"] == 2
    assert by_name(document["metrics"], "dlt.rows_loaded")[0]["value"] == 157


def test_metric_point_bounds(results):
    point = results.metric_point("dlt.x", 3.0, "rows", {"e": "5", "d": "4", "c": "3", "b": "2", "a": "1", "z": "y" * 99})
    assert list(point["dimensions"]) == ["a", "b", "c", "d"], "4 dimensions au plus, dans l'ordre trié"
    assert point["value"] == 3
    assert results.metric_point("Dlt.x", 1, "rows") is None
    assert results.metric_point("dlt.x", float("nan"), "rows") is None
    assert results.metric_point("dlt.x", "abc", "rows") is None


def test_a_failure_before_any_pipeline_has_a_report_without_secret(results, monkeypatch, tmp_path):
    (tmp_path / "unseal.properties").write_text("BOOND_SECRET_DE_JOB=" + SECRET + "\n", encoding="utf-8")
    monkeypatch.setenv("BOOND_SECRET_DE_JOB", SECRET)
    monkeypatch.setenv("BOOND_API_TOKEN", TOKEN)
    monkeypatch.setenv("GRAAL_DLT_PROGRAM", "python -m pipelines.boond")
    monkeypatch.setenv("GRAAL_DLT_STARTED", "2026-11-06T08:00:00Z")
    exception = ("requests.exceptions.HTTPError: 401 Client Error for url: https://compte:" + SECRET
                 + "@ui.boondmanager.com/api/candidates?page=1&access_token=" + TOKEN + " (secret " + SECRET + ") "
                 + "Authorization: Bearer " + TOKEN + " " + "y" * 600)
    out, marked = play(results, [], exit_code=1, exception=exception)
    assert SECRET not in out and TOKEN not in out
    assert "GRAAL_RUN_METRICS" not in marked, "aucun pipeline : aucune mesure à zéro qui fausserait la courbe"
    _, report = marked["GRAAL_RUN_REPORT"]
    assert report["producer"] == "dlt"
    step = report["steps"][0]
    assert len(report["steps"]) == 1
    assert step["kind"] == "program" and step["status"] == "failed" and step["outcome"] == "failure"
    assert step["name"] == "python -m pipelines.boond" and step["invocation"] == step["name"]
    assert step["message"].startswith("requests.exceptions.HTTPError: 401 Client Error for url: https://***@ui.boondmanager.com")
    assert "access_token=***" in step["message"]
    assert len(step["message"]) <= 300
    assert report["invocations"] == [{"command": "python -m pipelines.boond", "exit_code": 1,
                                      "elapsed": report["invocations"][0]["elapsed"], "truncated": False}]
    assert report["invocations"][0]["elapsed"] > 0
    _, payload = marked["GRAAL_RUN_RESULTS"]
    assert payload["status"] == "failure" and payload["error"] == step["message"]


def test_a_sys_exit_before_any_pipeline_says_its_code(results):
    _, marked = play(results, [], exit_code=4)
    step = marked["GRAAL_RUN_REPORT"][1]["steps"][0]
    assert step["outcome"] == "failure"
    assert "code 4" in step["message"] and "avant tout pipeline.run()" in step["message"]


def test_a_failure_after_successful_pipelines_adds_a_program_step(results):
    _, marked = play(results, one_run(), exit_code=3, exception="RuntimeError: post-traitement")
    steps = marked["GRAAL_RUN_REPORT"][1]["steps"]
    assert steps[-1]["kind"] == "program" and steps[-1]["message"] == "RuntimeError: post-traitement"
    assert steps[-1]["depends_on"] == [steps[-2]["id"]]


def test_a_failed_dlt_step_needs_no_program_step(results):
    lines = one_run()[:1] + [trace("boond", "t1", "normalize", exception="PipelineStepFailed: boom " + SECRET)]
    os.environ["SOME_PASSWORD"] = SECRET
    try:
        out, marked = play(results, lines, exit_code=1)
    finally:
        del os.environ["SOME_PASSWORD"]
    steps = marked["GRAAL_RUN_REPORT"][1]["steps"]
    assert not any(s["kind"] == "program" for s in steps)
    assert SECRET not in out


def test_success_without_pipeline_has_no_report(results):
    _, marked = play(results, [], exit_code=0)
    assert "GRAAL_RUN_REPORT" not in marked and "GRAAL_RUN_METRICS" not in marked
    assert marked["GRAAL_RUN_RESULTS"][1]["status"] == "no_pipeline"


def test_scrub_a_secret_cut_by_an_earlier_truncation(results):
    assert results.scrub("connexion refusée : " + SECRET[:9], [SECRET]) == "connexion refusée : ***"
    assert results.scrub(None, [SECRET]) is None


def test_the_sitecustomize_hook_records_only_the_last_exception_line(tmp_path):
    site = tmp_path / "site"
    site.mkdir()
    (site / "sitecustomize.py").write_text(SITECUSTOMIZE.read_text(encoding="utf-8"), encoding="utf-8")
    program = tmp_path / "main.py"
    program.write_text("import os\n"
                       "secret = os.environ['X_PASSWORD']\n"
                       "raise ValueError('source injoignable au démarrage\\nligne 2 ' + secret)\n", encoding="utf-8")
    exception = tmp_path / "exception.json"
    env = {"PATH": os.environ.get("PATH", ""), "PYTHONPATH": str(site), "GRAAL_DLT_EXCEPTION": str(exception),
           "GRAAL_DLT_TRACES": str(tmp_path / "traces.jsonl"), "X_PASSWORD": SECRET}
    done = subprocess.run([sys.executable, str(program)], env=env, capture_output=True, text=True, timeout=60)
    assert done.returncode == 1
    assert "Traceback" in done.stderr, "le crochet d'avant imprime toujours la trace"
    assert json.loads(exception.read_text(encoding="utf-8")) == {"line": "ValueError: source injoignable au démarrage"}

    exception.unlink()
    program.write_text("import sys\nsys.exit(5)\n", encoding="utf-8")
    done = subprocess.run([sys.executable, str(program)], env=env, capture_output=True, text=True, timeout=60)
    assert done.returncode == 5 and not exception.exists()


def _sitecustomize():
    spec = importlib.util.spec_from_file_location("graal_dlt_sitecustomize", SITECUSTOMIZE)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)  # sans GRAAL_DLT_*, l'import ne pose aucun crochet
    return module


class _Job:
    def __init__(self, table):
        self.job_file_info = type("Info", (), {"table_name": table})()


class _Package:
    def __init__(self, tables, schema_update=None, schema_name="boond"):
        self.load_id, self.state, self.schema_name = "1.1", "loaded", schema_name
        self.jobs = {"completed_jobs": [_Job(t) for t in tables]}
        self.schema_update = schema_update or {}


class _Schema:
    def __init__(self, tables):
        self.tables = tables

    def get_table_columns(self, name):
        return self.tables[name]


class _Pipeline:
    def __init__(self, schemas, default=None):
        self.schemas = schemas
        self.default_schema = default


def test_a_stable_table_still_carries_its_full_schema(monkeypatch):
    """Deuxième run d'une table inchangée : `schema_update` est vide, les colonnes viennent du schéma (prod, 2026-11-08)."""
    monkeypatch.delenv("GRAAL_DLT_TRACES", raising=False)
    monkeypatch.delenv("GRAAL_DLT_EXCEPTION", raising=False)
    site = _sitecustomize()
    columns = {"id": {"name": "id", "data_type": "bigint"}, "nom": {"name": "nom", "data_type": "text"},
               "_dlt_id": {"name": "_dlt_id", "data_type": "text"}}
    pipeline = _Pipeline({"boond": _Schema({"candidates": columns})})
    info = type("LoadInfo", (), {"load_packages": [_Package(["candidates"])]})()

    _, tables = site._packages(info, pipeline)
    assert tables == {"candidates": [{"name": "id", "type": "bigint"}, {"name": "nom", "type": "text"},
                                     {"name": "_dlt_id", "type": "text"}]}

    # Une colonne ajoutée : le schéma COMPLET, pas la seule colonne de l'évolution.
    update = {"candidates": {"name": "candidates", "columns": {"nom": columns["nom"]}}}
    info = type("LoadInfo", (), {"load_packages": [_Package(["candidates"], update)]})()
    assert len(site._packages(info, pipeline)[1]["candidates"]) == 3

    # Schéma illisible : l'évolution reste le repli ; sans pipeline, le comportement d'avant.
    broken = _Pipeline({}, default=None)
    assert site._packages(info, broken)[1] == {"candidates": [{"name": "nom", "type": "text"}]}
    assert site._packages(info)[1] == {"candidates": [{"name": "nom", "type": "text"}]}
