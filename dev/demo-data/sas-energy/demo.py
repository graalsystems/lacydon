#!/usr/bin/env -S uv run
# SPDX-License-Identifier: Apache-2.0
# /// script
# requires-python = ">=3.11"
# dependencies = ["httpx>=0.27"]
# ///
"""SAS "real project" demo on dev: the multi-file project "regional electricity balance"
(dev/demo-data/sas-energy/project) run by a `sas` job of the `previsions` project (tenant
`energie-demo`), through the API: the same journey as the console.

1. the project archive (prepare.sh: programs, autocall macros, Excel/CSV reference data, ODRÉ extracts)
   becomes a tenant library (reused if already uploaded, same name and same size);
2. the `bilan-electrique-sas` job is created or replaced: main program `main.sas` in the archive,
   environment variables YEAR / REGION_FOCUS / OUTPUT=iceberg, outputs published under
   s3://<project bucket>/sas-reports;
3. run, wait, log (timestamped steps of the project, SAS listing), `results.outputs` (HTML report,
   Excel workbooks, tables);
4. rereads the tables written to the lake through the tenant's SQL warehouse (Trino).

    dev/demo-data/sas-energy/prepare.sh                  # once: ODRÉ 2024 data + archive
    uv run dev/demo-data/sas-energy/demo.py              # dev, claire
    uv run dev/demo-data/sas-energy/demo.py --region 84  # focus Auvergne-Rhône-Alpes (job variable)

Password: GRAAL_DEMO_PASSWORD (environment, or dev/.env), never displayed.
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
VND = "application/vnd.graal.systems.v1.{}+json"
TERMINAL_STATES = {"complete", "completed", "failed", "error", "killed", "cancelled"}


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
        self.http = httpx.Client(base_url=f"{origin}/api/v1", timeout=300,
                                 headers={"Authorization": f"Bearer {token}", "X-Tenant": tenant})

    def req(self, http_method: str, file_or_url_path: str, type_: str | None = None, body=None, **kw):
        h = {}
        if type_:
            h["Accept"] = VND.format(type_)
            if body is not None:
                h["Content-Type"] = VND.format(type_)
        r = self.http.request(http_method, file_or_url_path, headers=h, json=body, **kw)
        if r.status_code >= 400:
            raise SystemExit(f"✘ {http_method} {file_or_url_path} → {r.status_code} {r.text[:400]}")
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
    p.add_argument("--instance", default="Standard_Development_D2_v1")
    p.add_argument("--archive", type=Path, default=HERE.parent.parent / "data" / "sas-energy" / "energy-project.zip")
    p.add_argument("--year", default="2024")
    p.add_argument("--region", default="44", help="INSEE code of the focus region (variable REGION_FOCUS)")
    p.add_argument("--timeout-s", type=int, default=900)
    a = p.parse_args()
    if not a.archive.is_file():
        sys.exit(f"✘ {a.archive} missing — first run dev/demo-data/sas-energy/prepare.sh")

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
    bucket = next(b for b in api.entries("/buckets", "bucket")
                  if (b.get("labels") or {}).get("graal.systems/project") == project["id"])
    bucket_name = (bucket.get("uri") or {}).get("path", "").removeprefix("s3://").split("/")[0]

    file_content = a.archive.read_bytes()
    existing_ones = {(b["filename"], b.get("size")): b["key"] for b in api.entries("/libraries", "blobmetadata")}
    key_name = existing_ones.get((a.archive.name, len(file_content)))
    if not key_name:
        rendered_output = api.req("POST", "/libraries", "blobmetadata",
                        files={"filename": (a.archive.name, file_content, "application/zip")})
        key_name = (rendered_output[0] if isinstance(rendered_output, list) else rendered_output)["key"]
    print(f"✔ project archive {a.archive.name} ({len(file_content) // 1024} KiB) → library {key_name}", flush=True)

    item_name = "bilan-electrique-sas"
    for j in api.entries(f"/projects/{project['id']}/jobs", "job", size=200):
        if j.get("name") == item_name:
            api.req("DELETE", f"/jobs/{j['id']}")
    output = f"s3://{bucket_name}/sas-reports"
    job = api.req("POST", f"/projects/{project['id']}/jobs", "job", {
        "name": item_name, "identity_id": identity["id"], "timeout_seconds": 1800, "max_retries": 0,
        "description": "Multi-file SAS project: regional electricity balance (ODRÉ), HTML/Excel reports, "
                       "tables to the lake — graal-sas, without SAS license",
        "options": {"type": "sas", "instance_type": a.instance, "program": "main.sas",
                    "archive": {"type": "file", "key": key_name}, "output": output,
                    "env": {"YEAR": a.year, "REGION_FOCUS": a.region, "OUTPUT": "iceberg"}}})
    run = api.req("POST", f"/jobs/{job['id']}/runs", "jobrun", {"name": "SAS project demo",
                                                                  "infrastructure_id": infra["id"]})
    print(f"✔ job {job['id']} ({item_name}), run {run['id']} launched; outputs published under {output}", flush=True)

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
    print("\n".join(l for l in text_value.splitlines() if l.startswith(("NOTE: [balance", "WARNING", "ERROR", "NOTE: Published",
                                                                  "NOTE: Project", "NOTE: graal-sas"))))
    res = (lu.get("metadata") or {}).get("results") or {}
    print(json.dumps({"status": lu.get("status"), "duration_s": duration, "exit_code": res.get("exit_code"),
                      "outputs": res.get("outputs")}, ensure_ascii=False, indent=1))

    names = {o.get("name") for o in res.get("outputs") or []}
    expected_items = {f"rapport_bilan_{a.year}.html", f"bilan_{a.year}.xlsx", f"indicateurs_{a.year}.xlsx", "listing.txt"}
    ok = lu.get("status") in ("complete", "completed") and res.get("errors") == 0 and expected_items <= names
    warehouse = next(x for x in api.entries("/datawarehouses", "datawarehouse") if x["name"] == a.warehouse)
    q = api.req("POST", f"/datawarehouses/{warehouse['id']}/queries", "query",
                {"sql": f"SELECT zone, libelle, conso_twh, production_twh, part_enr FROM bilan_synthese_{a.year} "
                        "ORDER BY conso_twh DESC", "limit": 20})
    lines = q.get("rows") or q.get("data") or []
    print(json.dumps(q, ensure_ascii=False)[:1200])
    ok = ok and len(lines) == 12
    print(("✔" if ok else "✘") + " run complete without ERROR, reports published, summary (12 regions) readable in SQL")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
