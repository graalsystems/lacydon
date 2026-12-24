# SPDX-License-Identifier: Apache-2.0
"""The deploy/ payloads against the platform's OpenAPI schemas (merged.yaml, read only)."""

from __future__ import annotations

import json
import re
from pathlib import Path
from typing import Any

import pytest
import yaml
from jsonschema import Draft202012Validator

ROOT = Path(__file__).resolve().parents[1]
REPO = ROOT.parents[1]
MERGED = ROOT.parents[1] / "backend/protocol/src/main/resources/merged.yaml"
DEPLOY = ROOT / "deploy"
RESERVED = {
    "GRAAL", "LOWCODE", "OTEL", "AWS", "KRB5", "HADOOP", "SPARK", "JDK", "JAVA", "PYTHON",
    "LIQUIBASE", "POD", "NODE", "VIDEO",
}  # fmt: skip

pytestmark = pytest.mark.skipif(not MERGED.exists(), reason="merged.yaml missing")


@pytest.fixture(scope="module")
def schemas() -> dict[str, Any]:
    loader = getattr(yaml, "CSafeLoader", yaml.SafeLoader)
    with MERGED.open(encoding="utf-8") as handle:
        return yaml.load(handle, Loader=loader)["components"]["schemas"]  # type: ignore[no-any-return]


def validate(schemas: dict[str, Any], instance: Any, name: str) -> None:
    root = {"$ref": f"#/components/schemas/{name}", "components": {"schemas": schemas}}
    errors = sorted(Draft202012Validator(root).iter_errors(instance), key=str)
    assert not errors, f"{name} : " + "; ".join(e.message[:200] for e in errors[:5])


def properties(schemas: dict[str, Any], name: str) -> set[str]:
    """Properties of a schema, `allOf` and `$ref` followed: the ear for typos."""
    found: set[str] = set()

    def walk(node: dict[str, Any]) -> None:
        if "$ref" in node:
            walk(schemas[node["$ref"].rsplit("/", 1)[-1]])
        for part in node.get("allOf", []):
            walk(part)
        found.update((node.get("properties") or {}).keys())

    walk(schemas[name])
    return found


def check_keys(schemas: dict[str, Any], instance: dict[str, Any], name: str) -> None:
    unknown = set(instance) - properties(schemas, name)
    assert not unknown, f"{name} : unknown fields {sorted(unknown)}"


def load(path: Path) -> dict[str, Any]:
    return json.loads(path.read_text(encoding="utf-8"))  # type: ignore[no-any-return]


JOBS = sorted((DEPLOY / "jobs").glob("*.json"))
WORKFLOWS = sorted((DEPLOY / "workflows").glob("*.json"))


def test_the_expected_payloads_exist() -> None:
    assert [p.stem for p in JOBS] == [
        "acl-refresh",
        "clean",
        "extract",
        "load",
        "verify",
    ]
    assert [p.stem for p in WORKFLOWS] == ["corpus-acl-refresh", "corpus-sync"]


@pytest.mark.parametrize("path", JOBS, ids=lambda p: p.stem)
def test_job_payload_matches_the_dlt_job_schema(
    schemas: dict[str, Any], path: Path
) -> None:
    body = load(path)
    options = body["options"]
    assert options["type"] == "dlt"
    validate(schemas, {k: v for k, v in body.items() if k != "options"}, "Job")
    validate(schemas, options, "DltOptions")
    validate(schemas, options["repository"], "GitLibrary")
    check_keys(schemas, body, "Job")
    check_keys(schemas, options, "DltOptions")
    check_keys(schemas, options["repository"], "GitLibrary")
    for binding in options["connection_bindings"]:
        validate(schemas, binding, "ConnectionBinding")
        check_keys(schemas, binding, "ConnectionBinding")


@pytest.mark.parametrize("path", JOBS, ids=lambda p: p.stem)
def test_job_payload_respects_the_dlt_and_binding_rules(path: Path) -> None:
    """Platform writing rules (ADR 0109, 0110) that the schema does not express."""
    options = load(path)["options"]
    relative = re.compile(r"^[A-Za-z0-9._/-]+$")
    for field in ("project_dir", "python_path"):
        assert relative.match(options[field]) and ".." not in options[field].split("/")
    assert "file" not in options and "path" not in options["repository"]
    assert (
        options["repository"]["url"].startswith("https://")
        and "@" not in options["repository"]["url"]
    )
    assert not options["repository"]["revision"].startswith("-")
    bindings = options["connection_bindings"]
    assert 1 <= len(bindings) <= 16
    prefixes = [b["prefix"] for b in bindings]
    assert len(set(prefixes)) == len(prefixes)
    for prefix in prefixes:
        assert re.fullmatch(r"[A-Z][A-Z0-9_]{0,47}", prefix)
        assert prefix.split("_")[0] not in RESERVED
        assert not any(o != prefix and o.startswith(prefix + "_") for o in prefixes)
    # No binding variable also set by `env` (400 JOB_INVALID refusal).
    assert not [
        k for k in options["env"] if any(k.startswith(p + "_") for p in prefixes)
    ]
    assert all(b["role"] in ("source", "destination") for b in bindings)


@pytest.mark.parametrize("path", JOBS, ids=lambda p: p.stem)
def test_job_module_exists_in_the_package(path: Path) -> None:
    module = load(path)["options"]["module"]
    assert module.startswith("graal_corpus.")
    # `python_path` starts from the REPOSITORY root (DltOptions contract), no `project_dir`: a real run of
    # 2026-12-13 failed with ModuleNotFoundError with `src`.
    options = load(path)["options"]
    assert (REPO / options["project_dir"]).samefile(ROOT)
    assert (REPO / options["python_path"] / (module.replace(".", "/") + ".py")).exists()


@pytest.mark.parametrize("path", JOBS, ids=lambda p: p.stem)
def test_each_job_cites_the_connections_that_open_its_hosts(path: Path) -> None:
    wanted = ["<GIT_REPOSITORY_HTTP_CONNECTION_ID>"]
    if path.stem == "extract":
        # Graph redirects a download to the site host: only `extract` reads bytes.
        wanted.append("<SHAREPOINT_SITE_HTTP_CONNECTION_ID>")
    assert load(path)["options"]["connections"] == wanted


def test_each_job_binds_what_its_stage_needs() -> None:
    wanted = {
        "extract": {"CONFLUENCE", "GRAPH", "STORE"},
        "clean": {"STORE"},
        "load": {"STORE", "ECPHORIA"},
        "acl-refresh": {"CONFLUENCE", "GRAPH", "STORE", "ECPHORIA"},
        "verify": {"STORE", "ECPHORIA"},
    }
    for path in JOBS:
        got = {b["prefix"] for b in load(path)["options"]["connection_bindings"]}
        assert got == wanted[path.stem], path.stem
    # The role of an Ecphoria binding is the access mode: write for load and acl-refresh, and for verify, whose
    # counts (`documents`, `restricted`) are only complete with the write key (a read-only key
    # does not see restricted documents).
    roles = {
        path.stem: {
            b["prefix"]: b["role"] for b in load(path)["options"]["connection_bindings"]
        }["ECPHORIA"]
        for path in JOBS
        if path.stem in ("load", "acl-refresh", "verify")
    }
    assert roles == {
        "load": "destination",
        "acl-refresh": "destination",
        "verify": "destination",
    }
    # The prefixes are those that the default settings read.
    from graal_corpus.settings import Settings

    defaults = Settings.from_env(env={"CORPUS_STORAGE_URL": "file:///x"}).prefixes
    assert {"CONFLUENCE", "GRAPH", "STORE", "ECPHORIA"} == {
        defaults[k] for k in ("confluence", "sharepoint", "store", "ecphoria")
    }


@pytest.mark.parametrize("path", WORKFLOWS, ids=lambda p: p.stem)
def test_workflow_payload_matches_the_workflow_schema(
    schemas: dict[str, Any], path: Path
) -> None:
    body = load(path)
    validate(schemas, {k: v for k, v in body.items() if k != "tasks"}, "Workflow")
    check_keys(schemas, body, "Workflow")
    validate(schemas, body["schedule"], "CronSchedule")
    check_keys(schemas, body["schedule"], "CronSchedule")
    for task in body["tasks"]:
        assert task["type"] == "job"
        validate(schemas, task, "JobTask")
        check_keys(schemas, task, "JobTask")
    for declared in body["inputs"]:
        validate(schemas, declared, "WorkflowInput")


@pytest.mark.parametrize("path", WORKFLOWS, ids=lambda p: p.stem)
def test_workflow_semantics(path: Path) -> None:
    """What `WorkflowDag.checkWritable` refuses (ADR 0046, 0102) and the schema lets through."""
    body = load(path)
    names = [t["name"] for t in body["tasks"]]
    assert len(set(names)) == len(names)
    for task in body["tasks"]:
        assert set(task.get("depends", [])) <= set(names) - {task["name"]}
        assert 0 <= task.get("retries", 0) <= 10
        if "for_each" in task:
            assert task["for_each"] == "{{ params.containers }}"
            assert 1 <= task["max_parallel"] <= 64
            assert task["parameters"] == ["target={{ item }}"]
    schedule = body["schedule"]
    assert schedule[
        "infrastructure_id"
    ]  # a cron without infrastructure is refused (ADR 0102)
    fields = schedule["cron_expression"].split()
    assert len(fields) == 5
    assert body["max_active_runs"] >= 1 and body["failure_policy"] in (
        "stop",
        "downstream",
    )
    assert {i["name"] for i in body["inputs"]} == {"containers"}


def test_sync_workflow_chains_extract_clean_load_then_verify() -> None:
    tasks = {t["name"]: t for t in load(DEPLOY / "workflows/corpus-sync.json")["tasks"]}
    assert list(tasks) == ["extract", "clean", "load", "verify"]
    assert tasks["clean"]["depends"] == ["extract"] and tasks["load"]["depends"] == [
        "clean"
    ]
    assert (
        "for_each" not in tasks["verify"]
        and tasks["verify"]["trigger_rule"] == "all_done"
    )
    refresh = load(DEPLOY / "workflows/corpus-acl-refresh.json")
    assert [t["name"] for t in refresh["tasks"]] == ["acl_refresh"]


def test_target_parameter_of_the_workflow_is_understood_by_the_settings() -> None:
    from graal_corpus.settings import Settings

    settings = Settings.from_env(
        env={
            "CORPUS_STORAGE_URL": "file:///x",
            "GRAAL_WORKFLOW_PARAMETERS": json.dumps({"target": "confluence/ENG"}),
        }
    )
    assert (settings.source, settings.container) == ("confluence", "ENG")


def test_every_corpus_variable_is_documented() -> None:
    """Each `CORPUS_*` read by the code appears in the README (and no phantom variable lingers there)."""
    readme = (ROOT / "README.md").read_text(encoding="utf-8")
    used: set[str] = set()
    for source in (ROOT / "src").rglob("*.py"):
        used.update(
            re.findall(r"CORPUS_[A-Z0-9_]+", source.read_text(encoding="utf-8"))
        )
    used -= {"CORPUS_"}
    missing = sorted(v for v in used if v not in readme)
    assert not missing, f"variables missing from the README: {missing}"
    documented = set(re.findall(r"`(CORPUS_[A-Z0-9_]+)`", readme))
    live = {name for name in documented if name.startswith("CORPUS_LIVE_ECPHORIA_")}
    assert documented - used - live == set()


def test_the_validators_reject_a_bad_payload(schemas: dict[str, Any]) -> None:
    """Guard of the guards: without it, a silent validator would let all the templates pass."""
    job = load(DEPLOY / "jobs/extract.json")
    broken = json.loads(json.dumps(job))
    broken["options"]["connection_bindings"][0]["prefix"] = 12
    with pytest.raises(AssertionError):
        validate(
            schemas, broken["options"]["connection_bindings"][0], "ConnectionBinding"
        )
    typo = json.loads(json.dumps(job))
    typo["options"]["modul"] = "x"
    with pytest.raises(AssertionError):
        check_keys(schemas, typo["options"], "DltOptions")
