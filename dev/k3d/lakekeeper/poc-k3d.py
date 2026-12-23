# SPDX-License-Identifier: Apache-2.0
"""HISTORICAL (ADR 0084): no longer works since the Polaris lot (ADR 0087): Lakekeeper, OpenFGA and the OPA bridge
are removed from the chart. Kept as a record of the measurements; see dev/k3d/polaris/poc-k3d.py.

The criteria of ADR 0084 (§5) WITH graal-api, on the stack set up by poc-k3d.sh.

    dev/lock.sh stack-a 60m -- uv run --project dev/seed python dev/k3d/lakekeeper/poc-k3d.py \
        [--api http://localhost:8195] [--wait-s 960] [--without-run]

Two tenants, two realms: `energie-demo` (user `claire`, tenant realm) and
`graal-admin` (`platform-admin`, `admin` realm). Each criterion prints what it measured; exit
code 0 only if everything conforms. Report: dev/data/lakekeeper-k3d/criteria-<date>.txt.

What this script CANNOT prove here (stated in the report): the signed and scanned Harbor copy
(criterion 1, CI on main), the WAL-G restore of the Zalando cluster (criterion 9: the database of the
Lakekeeper stack is a container PostgreSQL; we replay on it "same restore point + openfga
reconcile" with pg_dump/pg_restore).
"""

from __future__ import annotations

import sys as _sys

if __name__ == "__main__":
    _sys.exit("poc-k3d.py: historical (ADR 0084), no longer works since the Polaris lot (ADR 0087) — see dev/k3d/polaris/")

import argparse
import json
import os
import re
import subprocess
import sys
import time
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT_DIR = HERE.parents[2]
sys.path.insert(0, str(ROOT_DIR / "dev" / "seed"))

import httpx  # noqa: E402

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

DATA = ROOT_DIR / "dev" / "data" / "lakekeeper-k3d"
CATALOG_CONTRIBUTOR = "0000-0000-0000-0048"
TERMINAL_STATES = {"complete", "completed", "failed", "error", "killed", "cancelled"}
results: list[tuple[str, bool, str]] = []
lines: list[str] = []


def dire(text_value: str) -> None:
    print(text_value, flush=True)
    lines.append(text_value)


def criterion(item_name: str, ok: bool, detail: str = "") -> bool:
    results.append((item_name, ok, detail))
    dire(("✔ " if ok else "✘ ") + item_name + (f" — {detail}" if detail else ""))
    return ok


def sh(*cmd: str) -> str:
    return subprocess.run(cmd, check=False, capture_output=True, text=True).stdout.strip()


def lk_http(http_method: str, file_or_url_path: str, token: str) -> int:
    """Lakekeeper DIRECTLY (container network), through the container of the probe's issuer."""
    ip = sh("docker", "inspect", "lk-k3d-lakekeeper", "-f", '{{with index .NetworkSettings.Networks "graal-rgw-poc"}}{{.IPAddress}}{{end}}')
    code = ("import urllib.request,sys\nr=urllib.request.Request(sys.argv[1],method=sys.argv[2],headers={'Authorization':'Bearer '+sys.argv[3]})\n"
            "try:\n print(urllib.request.urlopen(r,timeout=20).status)\nexcept urllib.error.HTTPError as e:\n print(e.code)")
    return int(sh("docker", "exec", "lk-poc-issuer", "python", "-c", code, f"http://{ip}:8181{file_or_url_path}", http_method, token) or 0)


def sql(api, warehouse: str, query_text: str) -> tuple[int, object]:
    return api.status("POST", f"/datawarehouses/{warehouse}/queries", "query", {"sql": query_text, "limit": 50})


REPORT = re.compile(r"Lakekeeper: reconciliation( inverse)? — Report\[namespaces=(\d+), grantsRemoved=(\d+), registered=(\d+), "
                     r"updated=(\d+), unchanged=(\d+), failures=\[(.*)\]\]")
FAILED = re.compile(r"(?:^|, )(t_[a-z0-9_]+\.[A-Za-z0-9_]+) : ")


def api(mode: str) -> float:
    """graal-api in another state of the switchover (flags, poc-k3d.sh api); returns the instant of the restart."""
    t = time.time()
    # Outside uv's virtual environment: api-image.sh runs the system python3 (PyYAML).
    env = {k: v for k, v in os.environ.items() if k not in ("VIRTUAL_ENV", "PYTHONHOME", "PYTHONPATH")}
    venv = os.environ.get("VIRTUAL_ENV")
    if venv:
        env["PATH"] = os.pathsep.join(p for p in env.get("PATH", "").split(os.pathsep) if not p.startswith(venv))
    r = subprocess.run([str(HERE / "poc-k3d.sh"), "api", mode], check=False, capture_output=True, text=True, env=env)
    if r.returncode != 0:
        raise SystemExit(f"poc-k3d.sh api {mode} : {r.stdout[-400:]} {r.stderr[-400:]}")
    dire(f"== graal-api in '{mode}' mode (switchover flags)")
    return t


def report(container_spec: str, since: float, inverse: bool, after: int = 0, timeout_s: int = 300) -> dict:
    """The report of the periodic pass (graal-api log), the n-th AFTER `since` (0 = the first)."""
    end_at = time.time() + timeout_s
    while time.time() < end_at:
        journal = subprocess.run(["docker", "logs", "--since", str(int(since)), container_spec], check=False,
                                 capture_output=True, text=True)
        seen_keys = [m for m in REPORT.finditer(journal.stdout + journal.stderr) if bool(m.group(1)) == inverse]
        if len(seen_keys) > after:
            m = seen_keys[after]
            text_value = m.group(7)
            names = FAILED.findall(text_value)
            chunks = FAILED.split(text_value)[1:]   # [name, message, name, message…]
            failures = [f"{chunks[k]} : {chunks[k + 1].rstrip(', ')}" for k in range(0, len(chunks) - 1, 2)]
            return {"namespaces": int(m.group(2)), "grantsRemoved": int(m.group(3)), "registered": int(m.group(4)),
                    "updated": int(m.group(5)), "unchanged": int(m.group(6)), "failures": failures if names else ([text_value] if text_value.strip() else [])}
        time.sleep(5)
    raise SystemExit(f"no{' reverse' if inverse else ''} reconciliation report in the log of {container_spec} within {timeout_s} s")


def rgw_objects() -> int:
    import boto3
    from botocore.config import Config
    keys = dict(l.split("=", 1) for l in (ROOT_DIR / "dev/data/rgw-poc/keys.env").read_text().split() if "=" in l)
    s3 = boto3.client("s3", endpoint_url="http://127.0.0.1:7480", region_name="us-east-1",
                      aws_access_key_id=keys["POC_S3_ACCESS_KEY"], aws_secret_access_key=keys["POC_S3_SECRET_KEY"],
                      config=Config(s3={"addressing_style": "path"}))
    n = 0
    for page in s3.get_paginator("list_objects_v2").paginate(Bucket="graal-iceberg"):
        n += len(page.get("Contents", []))
    return n


def main() -> int:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--api", default="http://localhost:8195")
    p.add_argument("--wait-s", type=int, default=0, help="long run: wait before the 2nd write (960 = 16 min)")
    p.add_argument("--without-run", action="store_true")
    args = p.parse_args()
    DATA.mkdir(parents=True, exist_ok=True)
    lk_ip = (DATA / "lakekeeper-ip").read_text().strip()
    port = args.api.rsplit(":", 1)[-1]

    ctx_a = build(config.load(args.api, "energie-demo", None), Options(), lambda _m: None)
    execute(ctx_a, "verify", STEPS)
    ctx_p = build(config.load(args.api, "graal-admin", None), Options(), lambda _m: None)
    claire, platform = ctx_a.api_user, ctx_p.api_user
    dire(f"== POC ADR 0084 with graal-api ({args.api}), {datetime.now().isoformat(timespec='seconds')}")

    container_spec = f"graal-api-local-{port}"
    # ── Criterion 5: registration of the JDBC tables of stack A, without copy ─────────────────────
    # graal-api is in "register" mode (poc-k3d.sh up): the periodic pass registers, without a route.
    before = int((DATA / "objects-before").read_text().strip())
    started = sh("docker", "inspect", container_spec, "-f", "{{.State.StartedAt}}")   # 2026-10-19T16:36:10.123456789Z
    startup_time = datetime.fromisoformat(started[:19] + "+00:00").timestamp()
    reg = report(container_spec, startup_time, inverse=False)
    after = rgw_objects()
    # An entry of the JDBC catalog whose metadata file no longer exists in storage (table purged
    # by hand, entry left): Lakekeeper refuses to register it (NotFound): this is the right refusal, the
    # table is already no longer readable by the old catalog. Counted apart, not as a switchover failure.
    # The k3d JDBC catalog is shared by the graal-api of stack A (graal, graal_l07, graal_ml… databases):
    # t_l07_demo, t_ml_demo have NO tenant in THIS graal-api's database: refused, that is point 12 of
    # the security review (register only creates t_<existing tenant>). Counted apart, like the orphans.
    orphans = [f for f in reg["failures"] if "NotFound" in f]
    outside = [f for f in reg["failures"] if "without a tenant" in f]
    real_ones = [f for f in reg["failures"] if "NotFound" not in f and "without a tenant" not in f]
    criterion("5. register of the tables of the JDBC catalog of stack A", not real_ones,
            f"{reg['registered']} registered, {reg['updated']} updated, {reg['unchanged']} unchanged, "
            f"{len(orphans)} orphan(s) of the JDBC (metadata missing from storage), {len(outside)} outside the tenant of this "
            f"graal-api (refused), failures {real_ones}")
    for f in orphans + outside:
        dire("   discarded: " + f[:160])
    criterion("5. number of objects in the bucket unchanged (before graal-api → after the pass)", before == after, f"{before} → {after}")
    two = report(container_spec, startup_time, inverse=False, after=1)
    criterion("5. same metadata_location on both sides (replay: all unchanged)", two["registered"] == 0 and two["updated"] == 0
            and not [f for f in two["failures"] if "NotFound" not in f and "without a tenant" not in f], f"{two['unchanged']} unchanged")

    # ── Criteria 4 and 2: SQL through graal-api, Trino in rest + OPA, EXPLAIN check off ──────────
    api("rest")
    ent_a = claire.find("/datawarehouses", "datawarehouse", name="entrepot-energie")
    ent_p = platform.find("/datawarehouses", "datawarehouse", name="warehouse-lakekeeper-poc")
    if not ent_p:
        ent_p = platform.post("/datawarehouses", "datawarehouse", {"name": "warehouse-lakekeeper-poc", "type": "managed",
                                                                   "description": "POC ADR 0084", "options": {"type": "trino"}})
    tables = [t["name"] for t in (claire.entries(f"/datawarehouses/{ent_a['id']}/tables", "table") or [])] if ent_a else []
    c, r = sql(claire, ent_a["id"], "SELECT count(*) FROM temperature_quotidienne")
    criterion("4. claire (realm energie-demo) reads her table through Trino in rest (vended credentials)", c == 200, f"{c} {str(r)[:160]}")
    c, r = sql(platform, ent_p["id"], "SELECT 1")
    criterion("2. platform-admin (realm admin): its namespace created on use, query served", c == 200, f"{c} {str(r)[:120]}")
    c, r = sql(claire, ent_a["id"], "SELECT * FROM iceberg.t_graal_admin.temperature_quotidienne")
    criterion("4. claire does not read a table of graal-admin (refusal by the ENGINE, EXPLAIN off)", c in (400, 403), f"{c} {str(r)[:200]}")
    c, r = sql(claire, ent_a["id"], "SELECT schema_name FROM iceberg.information_schema.schemata")
    seen_keys = [row[0] for row in (r.get("rows") or [])] if isinstance(r, dict) else []
    criterion("4. the visible schemas are filtered", c == 200 and "t_graal_admin" not in seen_keys and "t_energie_demo" in seen_keys, f"{seen_keys}")
    c, r = sql(claire, ent_a["id"], "SELECT current_user")
    who_id = (r.get("rows") or [[None]])[0][0] if isinstance(r, dict) else None
    criterion("4. the SESSION user is the real user (impersonation by graal-api), no longer graal-query",
            c == 200 and isinstance(who_id, str) and who_id.startswith("energie-demo~"), f"current_user = {who_id}")
    criterion("4. SHOW TABLES of the warehouse (filtered by OPA)", bool(tables), f"{tables[:10]}")

    # ── Criterion 2: tokens ────────────────────────────────────────────────────────────────────
    kc_token = claire._access_token()
    criterion("2. Lakekeeper refuses a tenant-realm Keycloak token presented directly",
            lk_http("GET", "/catalog/v1/config?warehouse=graal", kc_token) == 401)

    # ── Criterion 6: a PyIceberg run in graal-run, run token as credential ────────────────────────
    run_ok = None
    if not args.without_run:
        # The seed job if it exists, otherwise any job of the tenant: we only take from it
        # the identity (the run's service account) and the project.
        model = claire.find("/jobs", "job", name=JOB_NAME) or next(
            (j for j in (claire.entries("/jobs", "job") or []) if j.get("identity_id")), None)
        if not model:
            raise SystemExit("no job in energie-demo: run the seed (dev/seed) first")
        infra = claire.find("/infrastructures", "infrastructure", name=INFRA_NAME)
        identity = model["identity_id"]
        assign_if_permission_missing(ctx_a, CATALOG_CONTRIBUTOR, "client", identity, "tenant", "energie-demo", "/catalog/edit")
        env = {"LK_URI": f"http://{lk_ip}:8181/catalog",
               "LK_OAUTH2": f"http://graal-api-{port}.k3d.internal:8080/iceberg/energie-demo/v1/oauth/tokens",
               "LK_WAIT_S": str(args.wait_s),
               "LK_OPA_URL": f"http://{(DATA / 'opa-ip').read_text().strip()}:8182/v1/data/configuration",
               "LK_FGA_URL": f"http://{(DATA / 'openfga-ip').read_text().strip()}:8080/healthz"}
        script = (HERE / "jobs" / "job_lakekeeper.py").read_bytes()
        # One job per (script, environment): a rebuilt stack (other addresses) or a modified script creates a new one.
        digest = __import__("hashlib").sha256(script + json.dumps(env, sort_keys=True).encode()).hexdigest()[:8]
        item_name = f"job_lakekeeper_{args.wait_s}_{digest}"
        job = claire.find("/jobs", "job", name=item_name)
        if not job:
            code, body = _post_measurement_file(claire, "/libraries", "blobmetadata", "job_lakekeeper.py", script)
            job = claire.post(f"/projects/{model['project_id']}/jobs", "job", {
                "name": item_name, "description": "POC ADR 0084: PyIceberg on Lakekeeper, run token as credential",
                "identity_id": identity, "timeout_seconds": max(900, args.wait_s + 900), "max_retries": 0,
                "libraries": [{"type": "file", "key": body[0]["key"]}], "secrets": [],
                "options": {"type": "python", "file": "job_lakekeeper.py", "instance_type": "Standard_Development_D1_v1",
                            "env": env},
            })
        code, run = claire.status("POST", f"/jobs/{job['id']}/runs", "jobrun", {"name": "POC ADR 0084", "infrastructure_id": infra["id"]})
        t0, state = time.monotonic(), "?"
        while time.monotonic() - t0 < args.wait_s + 900:
            lu = claire.get(f"/jobs/{job['id']}/runs/{run['id']}", "jobrun") or {}
            state = str(lu.get("status") or "?").lower()
            if state in TERMINAL_STATES:
                break
            time.sleep(10)
        journal = sh("kubectl", "--context", "k3d-graal", "-n", "graal-run", "logs", "-l", f"graal.systems/run-id={run['id']}",
                     "--all-containers", "--tail", "200")
        proofs = [l for l in journal.splitlines() if l.startswith("PROOF")]
        for l in proofs:
            dire("   " + l)
        run_ok = criterion(f"6. PyIceberg run of graal-run (waiting {args.wait_s} s) '{state}'", state in ("complete", "completed")
                         and proofs and not any("FAILED" in l for l in proofs), f"{time.monotonic() - t0:.0f} s, run {run['id']}")

    # ── Review of lot 1, blocking 1: the OPA API, seen from its ONLY legitimate client (Trino) ───────
    def opa(http_method: str, file_or_url_path: str, body: str = "") -> str:
        return sh("docker", "exec", "lk-k3d-trino", "curl", "-s", "-o", "/dev/null", "-w", "%{http_code}", "-X", http_method,
                  "-H", "Content-Type: application/json", "--data", body or "{}", f"http://lk-k3d-opa:8182{file_or_url_path}")
    read_count = {"GET /v1/data/configuration": opa("GET", "/v1/data/configuration"),
           "PUT /v1/policies/x": opa("PUT", "/v1/policies/x", "package x\nallow := true"),
           "POST /v1/data": opa("POST", "/v1/data"),
           "POST /v1/data/trino/allow": opa("POST", "/v1/data/trino/allow", '{"input":{}}'),
           "GET /health": opa("GET", "/health")}
    criterion("blocking 1. OPA only exposes its decisions (authz.rego): configuration, policies, /v1/data → 401/403",
            all(read_count[k] in ("401", "403") for k in list(read_count)[:3]) and read_count["POST /v1/data/trino/allow"] == "200" and read_count["GET /health"] == "200",
            json.dumps(read_count))
    # Trino saw its token (10 min) expire during the run: the exchange is refused to it, it asks again by client_credentials.
    c, r = sql(claire, ent_a["id"], "SELECT count(*) FROM temperature_quotidienne")
    criterion("4. Trino still reads after its token expires (client_credentials, exchange refused to technical clients)",
            c == 200, f"{c} {str(r)[:120]}")

    # ── Criterion 8: rollback — reverse reconciliation to the JDBC catalog ────────────────────────
    if run_ok:
        t = api("reverse")
        inv = report(container_spec, t, inverse=True)
        criterion("8. reverse reconciliation (reverse flag): the table written after the switchover enters the JDBC catalog",
                (inv["registered"] + inv["updated"]) >= 1 and not inv["failures"], json.dumps(inv))
        # The row added to the k3d JDBC designates the POC's RGW: removed, the shared catalog stays clean.
        cleaned = ("delete from iceberg_tables where table_namespace = 't_energie_demo' and table_name = 'proof_lakekeeper_run'")
        dire("== cleanup of the k3d JDBC: " + sh("kubectl", "--context", "k3d-graal", "-n", "graal", "exec", "graal-postgres-cluster-0",
                                                  "--", "psql", "-U", "postgres", "-d", "iceberg", "-Atc", cleaned))

    # ── Criterion 7: footprint ──────────────────────────────────────────────────────────────────
    dire("== footprint (docker stats): " + sh("docker", "stats", "--no-stream", "--format", "{{.Name}} {{.CPUPerc}} {{.MemUsage}}",
                                                "lk-k3d-lakekeeper", "lk-k3d-openfga", "lk-k3d-opa", "lk-k3d-trino").replace("\n", " | "))

    ko = [r for r in results if not r[1]]
    dire(f"== {len(results) - len(ko)}/{len(results)} compliant" + (" — MISMATCHES: " + "; ".join(r[0] for r in ko) if ko else ""))
    (DATA / f"criteria-{datetime.now():%Y%m%d-%H%M%S}.txt").write_text("\n".join(lines) + "\n")
    return 1 if ko else 0


if __name__ == "__main__":
    raise SystemExit(main())
