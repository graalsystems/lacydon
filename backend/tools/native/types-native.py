# SPDX-License-Identifier: Apache-2.0
"""Run types of the native BINARY (ADR 0107, "Full test bench of the binary", 2026-11-08): a real `complete` run per
type — dbt, spark, flink (local mode) — through the binary's API, on a DISPOSABLE k3d cluster. Derived from
dev/smoke/runtimes-v1-1/runs.py: same seed library (claire creates the jobs, the demo job's identity runs them),
same dbt and Flink probes; Spark in addition (types/spark_native.py, result read back). Python with libraries:
dev/seed/act4.py.

Prerequisites (--state): graal-native-api.kubeconfig (SA graal-api of the cluster, write_sa_kubeconfig_lib, context
k3d-graal-native-graal-api), pg.ip and pg.pw (dbt's PostgreSQL on the cluster network), graal-probe.jar (compiled
as runtimes-v1-1.sh does); the seed run (energie-demo); runtime images imported into the cluster.
Usage: uv run --project dev/seed python backend/tools/native/types-native.py --api URL --state FOLDER --seed dev/seed spark dbt flink
Flink: WITHOUT number_task_managers (with it, that is lot L04's standalone mode: 5 vCPU, refused at the quota of 4).
"""
from __future__ import annotations

import argparse
import base64
import io
import json
import sys
import tarfile
import time
from pathlib import Path

ASSETS = Path(__file__).resolve().parents[3] / "dev" / "smoke" / "runtimes-v1-1"
SCRIPTS = Path(__file__).resolve().parent / "types"
INFRA_NAME = "k3d-graal-native (proof of the native binary)"
INSTANCE = "Standard_Development_D2_v1"
TERMINAL_STATES = {"complete", "completed", "failed", "error", "killed", "cancelled"}
JOB_NAMES = {"dbt": "dbt_energie_demo_v11", "dask": "dask_demo_v11", "ray": "ray_demo_v11",
             "flink": "flink_probe_adr0044", "spark": "spark_native"}
# Hostile values of the Flink proof: each would create /tmp/graal-pwned if a shell interpreted it.
HOSTILE_CONF = "$(touch /tmp/graal-pwned)'; touch /tmp/graal-pwned; '"
HOSTILE_PARAMS = ["--probe", "$(touch /tmp/graal-pwned)", "; touch /tmp/graal-pwned #", "`touch /tmp/graal-pwned`"]


def main() -> int:
    p = argparse.ArgumentParser()
    p.add_argument("--api", default="http://localhost:8181")
    p.add_argument("--tenant", default="energie-demo")
    p.add_argument("--state", required=True, type=Path)
    p.add_argument("--seed", required=True, type=Path)
    p.add_argument("--timeout-s", type=int, default=420)
    p.add_argument("types", nargs="*", default=["dbt", "dask", "ray"])
    a = p.parse_args()
    sys.path.insert(0, str(a.seed))
    from graal_seed import config
    from graal_seed.steps import (STEPS, ROLE_INFRASTRUCTURE_READER, ROLE_SECRET_READER, JobStep,
                                   Options, _post_measurement_file, assign_if_permission_missing,
                                   build, execute)

    cfg = config.load(a.api, a.tenant, None)
    ctx = build(cfg, Options(), lambda _m: None)
    execute(ctx, "verify", STEPS)
    identity = JobStep._identity(ctx, create=False)
    assert identity, "demo job identity absent: run seed.py first"

    infra = ctx.api_user.find("/infrastructures", "infrastructure", name=INFRA_NAME)
    if not infra:
        kubeconfig = (a.state / "graal-native-api.kubeconfig").read_text()
        infra = ctx.api_seed.post("/infrastructures", "infrastructure", {
            "name": INFRA_NAME, "type": "kubernetes", "country": "fr", "location": "local workstation (k3d graal-rt)",
            "description": "cluster k3d distinct, proof dbt/dask/ray v1.1 (dev/smoke/runtimes-v1-1.sh)",
            "target": {"type": "kubernetes", "mode": "kubeconfig", "context": "k3d-graal-native-graal-api",
                       "kubeconfig": "base64:" + base64.b64encode(kubeconfig.encode()).decode()},
            "allowed_instance_types": [INSTANCE, "Standard_General_G0_v1"],
        })
    assign_if_permission_missing(ctx, ROLE_INFRASTRUCTURE_READER, "client", identity["id"],
                                     "infrastructure", infra["id"], "/infrastructure/read")
    print(f"infrastructure {infra['id']} ({INFRA_NAME}), identity {identity['id']}", flush=True)

    def library(item_name: str, file_content: bytes) -> dict:
        code, body = _post_measurement_file(ctx.api_user, "/libraries", "blobmetadata", item_name, file_content)
        assert code in (200, 201) and body and body[0].get("key"), (code, body)
        return {"type": "file", "key": body[0]["key"]}

    def secret(item_name: str, value: str) -> str:
        s = ctx.api_user.find("/secrets", "secret", name=item_name) or ctx.api_user.post(
            "/secrets", "secret", {"name": item_name, "data": value, "description": "proof dbt v1.1 (k3d graal-rt)"})
        assign_if_permission_missing(ctx, ROLE_SECRET_READER, "client", identity["id"], "secret", s["id"], "/secret/read")
        return s["id"]

    def job(type_: str, body: dict) -> dict:
        item_name = JOB_NAMES[type_]
        existing = ctx.api_user.find(f"/projects/{ctx.ids['project']}/jobs", "job", name=item_name)
        if existing:
            ctx.api_user.status("DELETE", f"/jobs/{existing['id']}")
        return ctx.api_user.post(f"/projects/{ctx.ids['project']}/jobs", "job", body | {
            "name": item_name, "identity_id": identity["id"], "timeout_seconds": 900, "max_retries": 0,
            "description": "D1 v1.1, mode local (dev/smoke/runtimes-v1-1.sh)"})

    jobs = {}
    if "dbt" in a.types:
        buf = io.BytesIO()
        with tarfile.open(fileobj=buf, mode="w:gz") as t:
            t.add(ASSETS / "dbt" / "energie_demo", arcname="energie_demo")
        # Host and database through the job environment; credentials through the job SECRETS
        # (unseal.properties -> env_var() of profiles.yml), never in the pod spec.
        jobs["dbt"] = job("dbt", {
            "libraries": [library("energie_demo.tar.gz", buf.getvalue())],
            "secrets": [secret("DBT_PG_USER", "demo"), secret("DBT_PG_PASSWORD", (a.state / "pg.pw").read_text().strip())],
            "options": {"type": "dbt", "instance_type": INSTANCE, "adapter": "postgres", "command": "seed run test",
                        "target": "demo", "env": {"DBT_PG_HOST": (a.state / "pg.ip").read_text().strip(), "DBT_PG_DBNAME": "demo"}}})
    if "dask" in a.types:
        jobs["dask"] = job("dask", {
            "parameters": ["regions"],
            "libraries": [library("dask_demo.py", (ASSETS / "dask_demo.py").read_bytes())],
            # number_workers and worker_instance_type: accepted and ignored in local mode.
            "options": {"type": "dask", "instance_type": INSTANCE, "module_name": "dask_demo", "function_name": "run",
                        "number_workers": 4, "worker_instance_type": "Standard_General_G0_v1"}})
    if "ray" in a.types:
        jobs["ray"] = job("ray", {
            "parameters": ["trial"],
            "libraries": [library("ray_demo.py", (ASSETS / "ray_demo.py").read_bytes())],
            "options": {"type": "ray", "instance_type": INSTANCE, "module_name": "ray_demo", "number_workers": 3}})

    if "spark" in a.types:
        principal = library("spark_native.py", (SCRIPTS / "spark_native.py").read_bytes())
        jobs["spark"] = job("spark", {"libraries": [principal],
            "options": {"type": "spark", "instance_type": INSTANCE, "main_library": principal}})
    if "flink" in a.types:
        jobs["flink"] = job("flink", {
            "parameters": HOSTILE_PARAMS,
            "libraries": [],
            # job_manager/task_manager_instance_type, number_task_managers: accepted and ignored (ADR 0044).
            # execution.target and kubernetes.*: discarded by run.sh (named in its log).
            "options": {"type": "flink", "instance_type": INSTANCE,
                        "main_library": library("graal-probe.jar", (a.state / "graal-probe.jar").read_bytes()),
                        "main_class_name": "GraalProbe",
                        "job_manager_instance_type": "Standard_General_G0_v1",
                        "task_manager_instance_type": "Standard_General_G0_v1",
                        "conf": {"graal.probe": HOSTILE_CONF, "execution.target": "kubernetes-application",
                                 "kubernetes.namespace": "kube-system"}}})

    summary, ok = {}, True
    for type_, j in jobs.items():
        code, run = ctx.api_user.status("POST", f"/jobs/{j['id']}/runs", "jobrun",
                                        {"name": f"proof v1.1 {type_}", "infrastructure_id": infra["id"]})
        assert code in (200, 201), (code, run)
        t0, final_vu, lu = time.time(), None, {}
        while time.time() - t0 < a.timeout_s:
            lu = ctx.api_user.get(f"/jobs/{j['id']}/runs/{run['id']}", "jobrun") or {}
            if lu.get("status") in TERMINAL_STATES:
                final_vu = final_vu or time.time()
                # The results arrive with the end event: we give them 20 s.
                if (lu.get("metadata") or {}).get("results") is not None or time.time() - final_vu > 20:
                    break
            time.sleep(5)
        results = (lu.get("metadata") or {}).get("results")
        summary[type_] = {"job": j["id"], "run": run["id"], "status": lu.get("status"),
                        "duree_s": round(time.time() - t0), "results": results}
        expected_value = lu.get("status") == "complete"
        if type_ == "dbt":
            commands = {c.get("command"): c for c in (results or {}).get("commands", [])}
            expected_value = expected_value and {"seed", "run", "test"} <= set(commands) and all(
                c.get("exit_code") == 0 for c in commands.values()) and not (
                set(commands["test"].get("counts", {})) - {"pass"})
        elif type_ == "spark":
            expected_value = expected_value and (results or {}).get("sum") == 9999900000
        elif type_ == "dask":
            expected_value = expected_value and (results or {}).get("type") == "dask"
        ok = ok and expected_value
        print(("✔ " if expected_value else "✘ ") + json.dumps(summary[type_], ensure_ascii=False), flush=True)
    (a.state / "summary.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2))
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
