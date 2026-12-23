# SPDX-License-Identifier: Apache-2.0
"""Proof of the Iceberg REST façade (ADR 0029) by a REAL python run on k3d.

1. the identity of the demo job receives `Catalog Contributor` on the tenant (read and write the
   Iceberg catalog through the façade);
2. the `job_iceberg_facade` job (code: dev/seed/jobs/job_iceberg_facade.py, same identity and same
   secrets as `job_conso_temp`, hence the same `pull-secrets-and-files` init container) is created if
   missing, then started on the `ce-cluster` infrastructure;
3. we wait for its final state, read back its logs (`PROOF …`), then query Trino with
   `POST /datawarehouses/{id}/queries`: the table written by the run is readable by the SQL engine.

Usage: uv run --project dev/seed python dev/seed/iceberg_run.py [--api URL] [--tenant ID]
Prerequisites: seed.py, dev/seed/warehouse.py, stack A with Trino and the façade plugged in (dev/api-image.sh).
"""

from __future__ import annotations

import argparse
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

SECRET_OR_NAME = "job_iceberg_facade"
DATA_FILE = "job_iceberg_facade.py"
CATALOG_CONTRIBUTOR = "0000-0000-0000-0048"
TERMINAL_STATES = {"complete", "completed", "failed", "error", "killed", "cancelled"}


def main() -> int:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--api", default="http://localhost:8080")
    p.add_argument("--tenant", default="energie-demo")
    p.add_argument("--timeout-s", type=int, default=400)
    p.add_argument("--table", default="",
                   help="table written by the run (default proof_facade); separate job")
    p.add_argument("--without-trino", action="store_true",
                   help="do not read back the Trino table (S3 storage of the facade different from Trino's)")
    p.add_argument("--wait-s", type=int, default=0,
                   help="LONG run (ADR 0029): the job waits WAIT s then writes again; separate job")
    args = p.parse_args()

    cfg = config.load(args.api, args.tenant, None)
    ctx = build(cfg, Options(), lambda _m: None)
    execute(ctx, "verify", STEPS)
    api = ctx.api_user

    model = api.find("/jobs", "job", name=JOB_NAME)
    infra = api.find("/infrastructures", "infrastructure", name=INFRA_NAME)
    if not model or not infra:
        print(f"✘ job {JOB_NAME} or infrastructure {INFRA_NAME} missing — run seed.py first")
        return 1
    identity = model["identity_id"]
    if assign_if_permission_missing(ctx, CATALOG_CONTRIBUTOR, "client", identity, "tenant", args.tenant, "/catalog/edit"):
        print(f"✔ Catalog Contributor set for identity {identity} on tenant {args.tenant}")
    else:
        print(f"✔ identity {identity} already writes the catalog")

    item_name = SECRET_OR_NAME if args.wait_s <= 0 else f"{SECRET_OR_NAME}_long_{args.wait_s}"
    if args.table or args.without_trino:
        item_name = f"{item_name}_{args.table or 'default'}{'_no_trino' if args.without_trino else ''}"
    env = {}
    if args.wait_s > 0:
        env["ICEBERG_WAIT_S"] = str(args.wait_s)
    if args.table:
        env["ICEBERG_TABLE"] = args.table
    if args.without_trino:
        env["ICEBERG_WITHOUT_TRINO"] = "1"
    if args.wait_s > 0:
        args.timeout_s = max(args.timeout_s, args.wait_s + 400)
    job = api.find("/jobs", "job", name=item_name)
    if not job:
        code, body = _post_measurement_file(api, "/libraries", "blobmetadata", DATA_FILE,
                                           (Path(__file__).resolve().parent / "jobs" / DATA_FILE).read_bytes())
        if code not in (200, 201) or not body:
            print(f"✘ POST /libraries → {code} {str(body)[:200]}")
            return 1
        job = api.post(f"/projects/{model['project_id']}/jobs", "job", {
            "name": item_name,
            "description": "Proof of the Iceberg REST facade (ADR 0029): writes and reads Iceberg tables without S3 key or PostgreSQL",
            "identity_id": identity,
            "timeout_seconds": max(600, args.wait_s + 600),
            "max_retries": 0,
            "libraries": [{"type": "file", "key": body[0]["key"]}],
            "secrets": model.get("secrets") or [],
            "options": {"type": "python", "file": DATA_FILE, "instance_type": "Standard_Development_D1_v1",
                        **({"env": env} if env else {})},
        })
        print(f"✔ job {item_name} created ({job['id']})")

    code, run = api.status("POST", f"/jobs/{job['id']}/runs", "jobrun",
                           {"name": "Iceberg facade proof", "infrastructure_id": infra["id"]})
    if code not in (200, 201) or not isinstance(run, dict) or not run.get("id"):
        print(f"✘ POST /jobs/{{id}}/runs → {code} {str(run)[:300]}")
        return 1
    t0, state = time.monotonic(), "?"
    while time.monotonic() - t0 < args.timeout_s:
        lu = api.get(f"/jobs/{job['id']}/runs/{run['id']}", "jobrun") or {}
        state = str(lu.get("status") or lu.get("state") or "?").lower()
        if state in TERMINAL_STATES:
            break
        time.sleep(5)
    print(f"{'✔' if state in ('complete', 'completed') else '✘'} run {run['id']} '{state}' in {time.monotonic() - t0:.0f} s")
    print(f"   logs: kubectl --context k3d-graal -n graal-run logs -l graal.systems/run-id={run['id']} --all-containers")

    warehouse = api.find("/datawarehouses", "datawarehouse", name="entrepot-energie")
    if warehouse and not args.without_trino:
        c, r = api.status("POST", f"/datawarehouses/{warehouse['id']}/queries", "query",
                          {"sql": "SELECT count(*) AS row_count, count(DISTINCT run_id) AS runs FROM proof_facade", "limit": 1})
        print(f"{'✔' if c == 200 else '✘'} Trino reads the table written by the run: {c} {r.get('rows') if isinstance(r, dict) else str(r)[:200]}")
    return 0 if state in ("complete", "completed") else 1


if __name__ == "__main__":
    raise SystemExit(main())
