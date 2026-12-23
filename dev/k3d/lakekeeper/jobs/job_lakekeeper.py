# SPDX-License-Identifier: Apache-2.0
"""Criterion 6 of ADR 0084, run INSIDE a `graal-run` run: PyIceberg on Lakekeeper, the run
token as OAuth2 `credential`.

The run reads `/workspace/secrets/iceberg.json` (pull-secrets-and-files): it takes only the RUN
TOKEN from it. The address of Lakekeeper and that of graal-api's token endpoint come from the job
environment (LK_URI, LK_OAUTH2): that is the `catalog` block of `POST /iceberg/<t>/run-token` in rest mode,
which the templates will read when they switch over. PyIceberg first obtains a 10-min Lakekeeper JWT
against the run token (client_credentials), then receives S3 credentials VENDED per table.

LK_WAIT_S (> 600): the run waits that delay then writes again: the 10-min token has expired in the meantime,
PyIceberg must renew it on its own (criterion: "including after 15 min").
Output: one `PROOF …` line per check; exit code 0 only if everything passes.
"""

from __future__ import annotations

import json
import os
import sys
import time
from datetime import datetime, timezone

import pyarrow as pa
from pyiceberg.catalog.rest import RestCatalog

cfg = json.load(open("/workspace/secrets/iceberg.json"))
ns = cfg["namespace"]
run_id = os.environ.get("GRAAL_RUN_ID", "unknown")
wait_s = int(os.environ.get("LK_WAIT_S", "0"))
failures = 0


def proof(ok: bool, what: str) -> None:
    global failures
    print(("PROOF ok    " if ok else "PROOF FAILED ") + what, flush=True)
    if not ok:
        failures += 1


catalog = RestCatalog("graal", **{
    "uri": os.environ["LK_URI"],
    "warehouse": os.environ.get("LK_WAREHOUSE", "graal"),
    "credential": cfg["token"],
    "oauth2-server-uri": os.environ["LK_OAUTH2"],
    "scope": "lakekeeper",
    "header.X-Iceberg-Access-Delegation": "vended-credentials",
})
proof(True, f"Lakekeeper token obtained against the run token ({os.environ['LK_OAUTH2']})")
keys = [k for k in os.environ if k.startswith(("AWS_SECRET", "S3_SECRET"))]
proof(not keys, f"no S3 key in the environment ({keys or 'none'})")

try:
    catalog.list_tables("t_another_tenant")
    proof(False, "namespace of another tenant listed")
except Exception as e:
    proof(True, f"namespace of another tenant refused ({type(e).__name__})")

# Security review of lot 1 (blocking 1, point 9): from graal-run, neither the OPA API (environment and
# secret of opa-bridge, replacement of the rules) nor OpenFGA's HTTP must answer.
import urllib.request
for item_name, url in (("OPA /v1/data/configuration", os.environ.get("LK_OPA_URL")), ("OpenFGA HTTP", os.environ.get("LK_FGA_URL"))):
    if not url:
        continue
    try:
        r = urllib.request.urlopen(url, timeout=5)
        proof(False, f"{item_name} REACHABLE from the run ({url} → {r.status})")
    except urllib.error.HTTPError as e:
        proof(False, f"{item_name} answers from the run ({url} → HTTP {e.code})")
    except Exception as e:
        proof(True, f"{item_name} unreachable from the run ({url}: {type(e).__name__})")

schema = pa.schema([("run_id", pa.string()), ("ecrit_a", pa.timestamp("us", tz="UTC")), ("n", pa.int64())])
ident = f"{ns}." + os.environ.get("LK_TABLE", "proof_lakekeeper_run")
table = catalog.create_table_if_not_exists(ident, schema=schema)
proof(table.location().startswith(f"s3://graal-iceberg/{ns}/"), f"{ident} under the tenant prefix ({table.location()})")


def lot() -> pa.Table:
    return pa.table({"run_id": [run_id] * 3, "ecrit_a": [datetime.now(timezone.utc)] * 3, "n": [1, 2, 3]}, schema=schema)


before = len(table.scan().to_arrow())
table.append(lot())
after = len(catalog.load_table(ident).scan().to_arrow())
proof(after == before + 3, f"{ident}: {before} → {after} rows (vended credentials)")

if wait_s > 0:
    print(f"waiting {wait_s} s (the 10 min Lakekeeper token expires)…", flush=True)
    time.sleep(wait_s)
    try:
        t = catalog.load_table(ident)
        t.append(lot())
        end_at = len(catalog.load_table(ident).scan().to_arrow())
        proof(end_at == after + 3, f"after {wait_s} s: {after} → {end_at} rows (token renewed)")
    except Exception as e:
        proof(False, f"after {wait_s} s: {type(e).__name__} {e}")

print(f"PROOF end: {failures} failure(s)", flush=True)
sys.exit(1 if failures else 0)
