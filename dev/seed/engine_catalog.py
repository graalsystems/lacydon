# SPDX-License-Identifier: Apache-2.0
"""Proof of catalog lot 0, engines part: the engines read and write the tenant's `graal` Iceberg
catalog BY THE NAME of the tables, without S3 path or key, through REAL runs on k3d.

1. the identity of the demo job receives `Catalog Contributor` on the tenant (idempotent);
2. native Spark (`spark`) writes `graal.<schema>.proof_spark` (1,000 rows) then reads it back by name;
3. Trino reads it back (`POST /datawarehouses/{id}/queries`, `SELECT count(*), sum(id) FROM proof_spark`);
4. Dask reads it back by name (`graal.read_table_dask`, LocalCluster workers);
5. Flink reads it back by name (`GRAAL_FLINK_CATALOG_SQL`, probe runtime-images/flink/smoke/GraalCatalog.java,
   jar compiled by `--flink-jar`).
Each job (name `catalogue_<engine>_sans_secret`, NO vault secret: no S3 key in the run) is created on the first pass then reused, in the demo project, on the
`ce-cluster` infrastructure. Nothing else is touched; nothing is written to dev/.env.

Usage: uv run --project dev/seed python dev/seed/engine_catalog.py --api http://localhost:8191 \
           [--flink-jar /path/catalogue-graal.jar] [--engines spark trino dask flink]
Prerequisites: stack A (seed played), Trino and the Iceberg façade plugged into this graal-api (dev/api-image.sh),
dask/flink images of the lot imported (GRAAL_RUNTIME_IMAGE_DASK / _FLINK). Under `dev/lock.sh stack-a`.
"""

from __future__ import annotations

import argparse
import re
import subprocess
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from graal_seed import config  # noqa: E402
from graal_seed.steps import (  # noqa: E402
    STEPS,
    INFRA_NAME,
    JOB_NAME,
    Options,
    _post_measurement_file,
    assign_if_permission_missing,
    build,
    execute,
)

CATALOG_CONTRIBUTOR = "0000-0000-0000-0048"
TERMINAL_STATES = {"complete", "completed", "failed", "error", "killed", "cancelled"}
HERE = Path(__file__).resolve().parent / "jobs" / "catalogue"
INSTANCE = "Standard_Development_D1_v1"
TABLE = "proof_spark"


def log_lines(run_id: str) -> str:
    """The logs of ALL the containers of the run's pods (the API only reads them back at the end of the run)."""
    out = subprocess.run(
        ["kubectl", "--context", "k3d-graal", "-n", "graal-run", "logs", "-l", f"graal.systems/run-id={run_id}",
         "--all-containers", "--tail", "-1", "--prefix"],
        capture_output=True, text=True, timeout=60, check=False)
    return out.stdout + out.stderr


def main() -> int:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--api", default="http://localhost:8191")
    p.add_argument("--tenant", default="energie-demo")
    p.add_argument("--timeout-s", type=int, default=900)
    p.add_argument("--flink-jar", type=Path)
    p.add_argument("--engines", nargs="+", default=["spark", "trino", "dask", "flink"])
    args = p.parse_args()

    cfg = config.load(args.api, args.tenant, None)
    ctx = build(cfg, Options(), lambda _m: None)
    execute(ctx, "verify", STEPS)
    api = ctx.api_user
    project_jobs = f"/projects/{ctx.ids.get('project')}/jobs"
    model = api.find(project_jobs, "job", {"size": 200}, name=JOB_NAME)
    infra = api.find("/infrastructures", "infrastructure", name=INFRA_NAME)
    if not model or not infra:
        print(f"✘ job {JOB_NAME} or infrastructure {INFRA_NAME} missing — run seed.py first")
        return 1
    identity = model["identity_id"]
    if assign_if_permission_missing(ctx, CATALOG_CONTRIBUTOR, "client", identity, "tenant", args.tenant, "/catalog/edit"):
        print(f"✔ Catalog Contributor set for identity {identity} on {args.tenant}")

    def library(item_name: str, file_content: bytes) -> dict:
        code, body = _post_measurement_file(api, "/libraries", "blobmetadata", item_name, file_content)
        assert code in (200, 201) and body and body[0].get("key"), (code, body)
        return {"type": "file", "key": body[0]["key"]}

    def job(engine: str, body: dict) -> dict:
        # Without any vault secret: the run has NO S3 key, only the catalog's run token.
        item_name = f"catalogue_{engine}_sans_secret"
        existing = api.find(project_jobs, "job", {"size": 200}, name=item_name)
        if existing:  # same code from one pass to the next; deleting a job sweeps the cluster (slow)
            return existing
        return api.post(f"/projects/{model['project_id']}/jobs", "job", body | {
            "name": item_name, "identity_id": identity, "timeout_seconds": args.timeout_s, "max_retries": 0,
            "description": "Lot 0 of the catalog: the engine reads the graal Iceberg catalog by name (dev/seed/engine_catalog.py)"})

    def launch(engine: str, j: dict, reason: str) -> tuple[bool, str]:
        code, run = api.status("POST", f"/jobs/{j['id']}/runs", "jobrun",
                               {"name": f"catalogue {engine}", "infrastructure_id": infra["id"]})
        if code not in (200, 201) or not isinstance(run, dict):
            return False, f"POST /runs → {code} {str(run)[:300]}"
        t0, state, logs = time.monotonic(), "?", ""
        while time.monotonic() - t0 < args.timeout_s:
            lu = api.get(f"/jobs/{j['id']}/runs/{run['id']}", "jobrun") or {}
            state = str(lu.get("status") or "?").lower()
            logs = log_lines(run["id"]) or logs
            if state in TERMINAL_STATES:
                break
            time.sleep(5)
        lines = [l for l in logs.splitlines() if re.search(reason, l)]
        ok = state in ("complete", "completed") and bool(lines)
        print(f"{'✔' if ok else '✘'} {engine}: run {run['id']} '{state}' in {time.monotonic() - t0:.0f} s")
        for l in lines:
            print(f"     {l}")
        if not ok:
            print("\n".join("     | " + l for l in logs.splitlines()[-60:]))
        catalogue = [l for l in logs.splitlines() if "Catalogue Iceberg" in l]
        for l in catalogue[:3]:
            print(f"     {l}")
        return ok, "\n".join(lines)

    summary = {}
    if "spark" in args.engines:
        j = job("spark", {"parameters": [TABLE], "libraries": [], "options": {
            "type": "spark", "instance_type": INSTANCE,
            "main_library": library("proof_spark.py", (HERE / "proof_spark.py").read_bytes())}})
        summary["spark"] = launch("spark", j, r"GRAAL_SPARK_")[0]
    if "trino" in args.engines:
        warehouse = api.find("/datawarehouses", "datawarehouse", name="entrepot-energie")
        if not warehouse:
            print("✘ trino: warehouse entrepot-energie missing (dev/seed/warehouse.py)")
            summary["trino"] = False
        else:
            c, r = api.status("POST", f"/datawarehouses/{warehouse['id']}/queries", "query",
                              {"sql": f"SELECT count(*) AS row_count, sum(id) AS total FROM {TABLE}", "limit": 1})
            lines = r.get("rows") if isinstance(r, dict) else None
            summary["trino"] = c == 200 and bool(lines) and list(lines[0].values() if isinstance(lines[0], dict) else lines[0]) == [1000, sum(range(1000))]
            print(f"{'✔' if summary['trino'] else '✘'} trino : {c} {lines if lines is not None else str(r)[:300]}")
    if "dask" in args.engines:
        j = job("dask", {"parameters": [TABLE], "libraries": [
            library("proof_dask.py", (HERE / "proof_dask.py").read_bytes())], "options": {
            "type": "dask", "instance_type": INSTANCE, "module_name": "proof_dask", "function_name": "run"}})
        summary["dask"] = launch("dask", j, r"GRAAL_DASK_|GRAAL_RUN_RESULTS")[0]
    if "flink" in args.engines:
        if not args.flink_jar or not args.flink_jar.is_file():
            print("✘ flink: --flink-jar missing (compile runtime-images/flink/smoke/GraalCatalog.java)")
            summary["flink"] = False
        else:
            j = job("flink", {"parameters": [TABLE], "libraries": [], "options": {
                "type": "flink", "instance_type": INSTANCE, "main_class_name": "GraalCatalog",
                "main_library": library("catalogue-graal.jar", args.flink_jar.read_bytes())}})
            summary["flink"] = launch("flink", j, r"GRAAL_FLINK_")[0]
    print("SUMMARY " + " ".join(f"{k}={'ok' if v else 'FAILED'}" for k, v in summary.items()))
    return 0 if summary and all(summary.values()) else 1


if __name__ == "__main__":
    raise SystemExit(main())
