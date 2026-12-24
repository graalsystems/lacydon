#!/usr/bin/env -S uv run
# SPDX-License-Identifier: Apache-2.0
# /// script
# requires-python = ">=3.11"
# dependencies = ["httpx>=0.27"]
# ///
"""SAS demo on a real graal project: the official CDC program (2000 growth charts, unchanged)
on NHANES 2017-2018, as a `sas` job of the `previsions` project of the `energie-demo` tenant, through the API, as
the console would do it.

1. the four project files (dev/data/sas-nhanes/, `fetch.sh`) become tenant libraries
   (POST /libraries; a file already present, same name and same size, is reused);
2. the `nhanes-croissance-cdc` job (type sas, program `croissance.sas`, these libraries, project identity)
   is created or replaced, then started;
3. we wait for the final state, reread the log (SAS listing included) and `run.metadata.results`;
4. we query the written Iceberg tables (`nhanes_synthese`) through the tenant's SQL warehouse (Trino).

Code 0 only if the run is `complete`, without ERROR, and the summary readable in SQL.

    dev/demo-data/sas-nhanes/fetch.sh
    uv run dev/demo-data/sas-nhanes/demo.py                       # dev, claire
    uv run dev/demo-data/sas-nhanes/demo.py --case error          # the "never silent" case: code 2, failed

Password: GRAAL_DEMO_PASSWORD (environment, or the repository's dev/.env), never displayed.
"""
from __future__ import annotations

import argparse
import json
import os
import sys
import time
from pathlib import Path

import httpx

HERE = Path(__file__).resolve().parent
DATA_DIR = HERE.parent.parent / "data" / "sas-nhanes"
FILES = ["DEMO_J.xpt", "BMX_J.xpt", "CDCref_d.csv", "cdc-source-code.sas"]
VND = "application/vnd.graal.systems.v1.{}+json"
TERMINAL_STATES = {"complete", "completed", "failed", "error", "killed", "cancelled"}
# Two short variants to show that a wrong or unlisted program FAILS, explicitly, without a new attempt.
CASES = {
    "error": ["data b; set table_absente; run;"],
    "off-list": ["data a; x = 1; y = 2; run;", "proc glm data=a; model y = x; run;"],
}


def password() -> str:
    pw = os.environ.get("GRAAL_DEMO_PASSWORD", "")
    if pw:
        return pw
    for env in (HERE.parent.parent / ".env",):
        if env.is_file():
            for line in env.read_text().splitlines():
                if line.startswith("GRAAL_DEMO_PASSWORD="):
                    return line.split("=", 1)[1].strip().strip("'\"")
    sys.exit("✘ GRAAL_DEMO_PASSWORD missing (environment or dev/.env)")


class Api:
    def __init__(self, origin: str, tenant: str, token: str) -> None:
        self.tenant = tenant
        self.http = httpx.Client(base_url=f"{origin}/api/v1", timeout=120,
                                 headers={"Authorization": f"Bearer {token}", "X-Tenant": tenant})

    def req(self, http_method: str, file_or_url_path: str, type_: str | None = None, body=None, **kw):
        h = {}
        if type_:
            h["Accept"] = VND.format(type_)
            if body is not None:
                h["Content-Type"] = VND.format(type_)
        r = self.http.request(http_method, file_or_url_path, headers=h, json=body, **kw)
        if r.status_code >= 400:
            raise SystemExit(f"✘ {http_method} {file_or_url_path} → {r.status_code} {r.text[:300]}")
        return r.json() if r.content and "json" in r.headers.get("content-type", "") else r.text

    def entries(self, file_or_url_path: str, type_: str, **params) -> list[dict]:
        body = self.req("GET", file_or_url_path, type_, params=params)
        return body.get("content", []) if isinstance(body, dict) else body


def main() -> int:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--origin", default="https://app.dev.graal.systems")
    p.add_argument("--identity-url", default="https://identity.dev.graal.systems")
    p.add_argument("--tenant", default="energie-demo")
    p.add_argument("--user", default="claire")
    p.add_argument("--project", default="previsions")
    p.add_argument("--identity", default="previsions-runner")
    p.add_argument("--infrastructure", default="ce-cluster")
    p.add_argument("--warehouse", default="entrepot-dev")
    p.add_argument("--instance", default="Standard_Development_D1_v1")
    p.add_argument("--case", choices=["nhanes", *CASES], default="nhanes")
    p.add_argument("--timeout-s", type=int, default=600)
    a = p.parse_args()

    realm = httpx.get(f"{a.origin}/api/v1/tenants/{a.tenant}", params={"attribute": "realm"}, timeout=30).json()
    realm = realm.get("realm") if isinstance(realm, dict) else realm
    token = httpx.post(f"{a.identity_url}/realms/{realm}/protocol/openid-connect/token", timeout=30, data={
        "grant_type": "password", "client_id": "graal-ui", "username": a.user,
        "password": password()}).json().get("access_token")
    if not token:
        sys.exit(f"✘ login of {a.user} refused (realm {realm})")
    api = Api(a.origin, a.tenant, token)

    project = next(x for x in api.entries("/projects", "project") if x["name"] == a.project)
    identity = next(x for x in api.entries("/identities", "identity") if x["name"] == a.identity)
    infra = next(x for x in api.entries("/infrastructures", "infrastructure") if x["name"] == a.infrastructure)

    keys = []
    if a.case == "nhanes":
        missing = [f for f in FILES if not (DATA_DIR / f).is_file()]
        if missing:
            sys.exit(f"✘ {missing} missing from {DATA_DIR} — run fetch.sh first")
        existing_ones = {(b["filename"], b.get("size")): b["key"] for b in api.entries("/libraries", "blobmetadata")}
        for f in FILES:
            file_content = (DATA_DIR / f).read_bytes()
            key_name = existing_ones.get((f, len(file_content)))
            if not key_name:
                rendered_output = api.req("POST", "/libraries", "blobmetadata", files={"filename": (f, file_content, "application/octet-stream")})
                key_name = (rendered_output[0] if isinstance(rendered_output, list) else rendered_output)["key"]
            keys.append(key_name)
            print(f"✔ project file {f} ({len(file_content)} B) → library {key_name}", flush=True)
        lines = (HERE / "croissance.sas").read_text().splitlines()
    else:
        lines = CASES[a.case]

    item_name = "nhanes-croissance-cdc" if a.case == "nhanes" else f"sas-{a.case}"
    for j in api.entries(f"/projects/{project['id']}/jobs", "job", size=200):
        if j.get("name") == item_name:
            api.req("DELETE", f"/jobs/{j['id']}")
    job = api.req("POST", f"/projects/{project['id']}/jobs", "job", {
        "name": item_name, "identity_id": identity["id"], "timeout_seconds": 900, "max_retries": 2,
        "description": "CDC SAS program (2000 growth charts, unchanged) on NHANES 2017-2018 — graal-sas, without SAS license"
        if a.case == "nhanes" else f"graal-sas demo: case '{a.case}' (must fail, explicitly, without retry)",
        "libraries": [{"type": "file", "key": k} for k in keys],
        "options": {"type": "sas", "instance_type": a.instance, "lines": lines}})
    run = api.req("POST", f"/jobs/{job['id']}/runs", "jobrun", {"name": f"demo {a.case}", "infrastructure_id": infra["id"]})
    print(f"✔ job {job['id']} ({item_name}), run {run['id']} launched", flush=True)

    t0, lu, finished = time.time(), {}, None
    while time.time() - t0 < a.timeout_s:
        lu = api.req("GET", f"/jobs/{job['id']}/runs/{run['id']}", "jobrun")
        if lu.get("status") in TERMINAL_STATES:
            finished = finished or time.time()
            if (lu.get("metadata") or {}).get("results") is not None or time.time() - finished > 30:
                break
        time.sleep(5)
    duration = round(time.time() - t0)
    journal = api.req("GET", f"/jobs/{job['id']}/runs/{run['id']}/logs", "log")
    text_value = "\n".join(x.get("message", x.get("line", "")) if isinstance(x, dict) else str(x)
                      for x in (journal if isinstance(journal, list) else [journal]))
    print("\n".join(text_value.splitlines()[-60:]))
    results = (lu.get("metadata") or {}).get("results")
    print(json.dumps({"status": lu.get("status"), "duration_s": duration, "results": results}, ensure_ascii=False))

    if a.case != "nhanes":
        expected_value = {"error": 2, "off-list": 3}[a.case]
        ok = lu.get("status") == "failed" and (results or {}).get("exit_code") == expected_value
        print(("✔" if ok else "✘") + f" case {a.case}: expected failed, code {expected_value}")
        return 0 if ok else 1

    ok = lu.get("status") in ("complete", "completed") and (results or {}).get("errors") == 0
    warehouse = next(x for x in api.entries("/datawarehouses", "datawarehouse") if x["name"] == a.warehouse)
    q = api.req("POST", f"/datawarehouses/{warehouse['id']}/queries", "query",
                {"sql": "SELECT tranche, sex, enfants, pct_obesite, bmiz_moyen FROM nhanes_synthese ORDER BY tranche, sex",
                 "limit": 20})
    sql_lines = q.get("rows") or q.get("data") or []
    print(json.dumps(q, ensure_ascii=False)[:1500])
    ok = ok and len(sql_lines) == 6
    print(("✔" if ok else "✘") + " run complete without ERROR, NHANES summary readable in SQL (6 rows expected)")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
