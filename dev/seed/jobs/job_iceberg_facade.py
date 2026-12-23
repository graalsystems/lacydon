# SPDX-License-Identifier: Apache-2.0
"""Proof of the Iceberg REST façade (ADR 0029), executed INSIDE a `graal-run` run.

The run reads and writes Iceberg tables of the tenant without any S3 or PostgreSQL key, through the catalog
designated by `properties` of `/workspace/secrets/iceberg.json` (`pull-secrets-and-files` init container):
  - jdbc mode: the facade `/iceberg/<tenant>/v1/**` (run token), files SIGNED by graal-api;
  - rest mode (ADR 0087): Polaris, the run token as OAuth2 `credential`, S3 credentials VENDED per
    table. The top-level `uri` remains the facade, READ only after the switchover (503 on write):
    a script that uses it to write breaks when moving to rest — hence `properties`.
  - never PostgreSQL: the attempt to connect to the JDBC catalog must fail.
Output: one `PROOF …` line per check; exit code 0 only if everything passes.
"""

from __future__ import annotations

import json
import os
import socket
import sys
from datetime import datetime, timezone

import time

import pyarrow as pa
from pyiceberg.catalog.rest import RestCatalog
from pyiceberg.schema import Schema
from pyiceberg.types import LongType, NestedField, StringType, TimestamptzType

cfg = json.load(open("/workspace/secrets/iceberg.json"))
ns = cfg["namespace"]
run_id = os.environ.get("GRAAL_RUN_ID", "unknown")
failures = 0


def proof(ok: bool, what: str) -> None:
    global failures
    print(("PROOF ok    " if ok else "PROOF FAIL  ") + what, flush=True)
    if not ok:
        failures += 1


# 1. The JDBC catalog (PostgreSQL) is NOT reachable from the run.
for host_name, port in (("graal-postgres-cluster.graal.svc", 5432), ("k3d-graal-server-0", 30432)):
    try:
        with socket.create_connection((host_name, port), timeout=3):
            proof(False, f"PostgreSQL {host_name}:{port} reachable from the run")
    except OSError as e:
        proof(True, f"PostgreSQL {host_name}:{port} unreachable from the run ({type(e).__name__})")

# 2. No S3 key in the run's environment.
keys = [k for k in os.environ if k.startswith(("AWS_SECRET", "S3_SECRET", "LOWCODE_S3"))]
proof(not keys, f"no S3 key in the environment ({keys or 'none'})")

# `properties` (both modes); failing that, the previous shape (façade and run token).
props = {k: v for k, v in (cfg.get("properties") or {"uri": cfg["uri"], "token": cfg["token"]}).items() if k != "type"}
print(f"catalogue : {props['uri']}", flush=True)
catalog = RestCatalog("graal", **props)

# 3. Isolation: another tenant's namespace is refused.
try:
    catalog.list_tables("t_another_tenant")
    proof(False, "namespace of another tenant listed")
except Exception as e:  # ForbiddenError
    # Façade: 403. Polaris: 404 for an absent namespace, 403 for an existing namespace without permission.
    proof(type(e).__name__ in ("ForbiddenError", "NoSuchNamespaceError") or "403" in str(e),
           f"namespace of another tenant refused ({type(e).__name__})")

# 4. Write: a table created and fed through the catalog (signed façade or vended credentials).
schema = Schema(
    NestedField(1, "run_id", StringType(), required=False),
    NestedField(2, "ecrit_a", TimestamptzType(), required=False),
    NestedField(3, "n", LongType(), required=False),
)
ident = f"{ns}." + os.environ.get("ICEBERG_TABLE", "proof_facade")
table = catalog.create_table_if_not_exists(ident, schema=schema)
before = len(table.scan().to_arrow())
lot = pa.table({
    "run_id": pa.array([run_id] * 3, pa.string()),
    "ecrit_a": pa.array([datetime.now(timezone.utc)] * 3, pa.timestamp("us", tz="UTC")),
    "n": pa.array([1, 2, 3], pa.int64()),
})
table.append(lot)
after = len(catalog.load_table(ident).scan().to_arrow())
proof(after == before + 3, f"{ident}: {before} → {after} rows after append")

# 5. Read of a table written by Trino (CTAS of dev/seed/warehouse.py), through the same catalog.
try:
    if os.environ.get("ICEBERG_WITHOUT_TRINO") == "1":
        raise KeyError("reading of the Trino table skipped (ICEBERG_WITHOUT_TRINO=1: other S3 storage)")
    t = catalog.load_table(f"{ns}.temperature_quotidienne")
    n = len(t.scan(limit=10).to_arrow())
    proof(n > 0, f"{ns}.temperature_quotidienne (written by Trino) read through the catalog: {n} rows")
except KeyError as e:
    print(f"PROOF skip  {e}", flush=True)
except Exception as e:
    proof(False, f"reading of the Trino table: {type(e).__name__}: {e}")

# 6. LONG run (ADR 0029): the SAME catalog client writes again after ICEBERG_WAIT_S seconds.
#    With the Keycloak token of the identity (5 min), this write fell into a 401; the run token
#    stays valid as long as the run is running.
wait_s = int(os.environ.get("ICEBERG_WAIT_S", "0") or 0)
if wait_s > 0:
    print(f"PROOF waiting {wait_s} s before the last write", flush=True)
    time.sleep(wait_s)
    try:
        before = len(catalog.load_table(ident).scan().to_arrow())
        catalog.load_table(ident).append(lot)
        after = len(catalog.load_table(ident).scan().to_arrow())
        proof(after == before + 3, f"after {wait_s} s, write by the same client: {before} → {after} rows")
    except Exception as e:
        proof(False, f"write after {wait_s} s: {type(e).__name__}: {e}")

print(f"PROOF summary: {failures} failure(s)", flush=True)
sys.exit(1 if failures else 0)
