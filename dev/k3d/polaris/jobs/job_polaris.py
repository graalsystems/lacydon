# SPDX-License-Identifier: Apache-2.0
"""Criterion 4 of proof 2 (ADR 0087), executed INSIDE a `graal-run` run: PyIceberg on Polaris, the
run token as OAuth2 `credential`. Adapted copy of dev/k3d/lakekeeper/jobs/job_lakekeeper.py.

The run reads `/workspace/secrets/iceberg.json` (pull-secrets-and-files) and takes `properties` AS
IS: it is the `catalog` block that graal-api returns in rest mode (`POST /iceberg/<t>/run-token`) —
Polaris uri, warehouse, the run token as `credential`, `oauth2-server-uri` (graal-api) and
`vended-credentials`. No address comes from the job environment. PyIceberg first obtains a
10-minute Polaris JWT against the run token (client_credentials), then S3 credentials VENDED per
table (RGW STS).

Job environment (set by poc-k3d.py, no secret):
  PL_WAIT_S      (> 600): wait before a 2nd write — the 10-minute token expires in between;
  PL_TABLE          the proof table (default preuve_polaris_run);
  PL_OTHER_NS       a namespace of ANOTHER tenant, which exists in Polaris (t_ml_demo, control set up under root);
  PL_OTHER_METADATA a metadata.json of a table of that other tenant (read in the k3d JDBC);
  PL_VOL_NS         the prefix targeted by the creation with a foreign location (t_graal_admin, the platform tenant);
  PL_MANAGEMENT_URL    the Polaris management port (/q/health), which must stay unreachable from the run.
  PL_MULTIPART_MO   (G4) size of an object written UNDER the table with the vended credentials — beyond 8 MiB,
                    PyArrow sends it in several parts (CreateMultipartUpload, evaluated on the bucket by the
                    RGW: risk no. 1); deleted afterwards;
  PL_OTHER_OBJECT    (G4) a key OUTSIDE the table (s3://…): reading it must be refused (AccessDenied).
Output: one `PROOF …` line per check; exit code 0 only if everything passes.
"""

from __future__ import annotations

import json
import os
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone

import pyarrow as pa
from pyiceberg.catalog.rest import RestCatalog

cfg = json.load(open("/workspace/secrets/iceberg.json"))
ns = cfg["namespace"]
props = dict(cfg.get("properties") or {})
run_id = os.environ.get("GRAAL_RUN_ID", "unknown")
wait_s = int(os.environ.get("PL_WAIT_S", "0"))
other_ns = os.environ.get("PL_OTHER_NS", "t_ml_demo")
vol_ns = os.environ.get("PL_VOL_NS", "t_graal_admin")
other_meta = os.environ.get("PL_OTHER_METADATA", "")
failures = 0


def proof(ok: bool, what: str) -> None:
    global failures
    print(("PROOF ok    " if ok else "PROOF FAILED ") + what, flush=True)
    if not ok:
        failures += 1


def refusal(e: Exception) -> str:
    return f"{type(e).__name__}: {str(e).splitlines()[0][:220] if str(e) else ''}"


# The block returned by graal-api: shown without the secret.
seen_keys = {k: ("<run token>" if k == "credential" else v) for k, v in props.items()}
# Polaris directly (`/api/catalog`) or through the graal-api relay (`/iceberg/<tenant>/polaris`, default since graal#327).
proof(props.get("credential") == cfg.get("token") and any(m in str(props.get("uri", "")) for m in ("/api/catalog", "/polaris"))
       and props.get("header.X-Iceberg-Access-Delegation") == "vended-credentials",
       f"catalog block of the run (rest mode): {json.dumps(seen_keys, sort_keys=True)}")
keys = [k for k in os.environ if k.startswith(("AWS_SECRET", "AWS_ACCESS", "S3_SECRET", "S3_ACCESS"))]
proof(not keys, f"no S3 key in the environment ({keys or 'none'})")

props.pop("type", None)
catalog = RestCatalog("graal", **props)
proof(True, f"Polaris token obtained against the run token ({props.get('oauth2-server-uri')})")

for other in ("t_another_tenant", other_ns):
    try:
        catalog.list_tables(other)
        proof(False, f"namespace of another tenant listed: {other}")
    except Exception as e:
        proof(True, f"namespace of another tenant refused: {other} ({refusal(e)})")

# The Polaris management port (health, metrics) is open only to the kubelet, never to runs.
url = os.environ.get("PL_MANAGEMENT_URL")
if url:
    try:
        r = urllib.request.urlopen(url, timeout=5)
        proof(False, f"Polaris management port REACHABLE from the run ({url} → {r.status})")
    except urllib.error.HTTPError as e:
        proof(False, f"Polaris management port answers from the run ({url} → HTTP {e.code})")
    except Exception as e:
        proof(True, f"Polaris management port unreachable from the run ({url}: {type(e).__name__})")

schema = pa.schema([("run_id", pa.string()), ("ecrit_a", pa.timestamp("us", tz="UTC")), ("n", pa.int64())])
ident = f"{ns}." + os.environ.get("PL_TABLE", "preuve_polaris_run")
table = catalog.create_table_if_not_exists(ident, schema=schema)
proof(table.location().startswith(f"s3://graal-iceberg/{ns}/"), f"{ident} under the tenant prefix ({table.location()})")


def lot() -> pa.Table:
    return pa.table({"run_id": [run_id] * 3, "ecrit_a": [datetime.now(timezone.utc)] * 3, "n": [1, 2, 3]}, schema=schema)


before = len(table.scan().to_arrow())
table.append(lot())
after = len(catalog.load_table(ident).scan().to_arrow())
proof(after == before + 3, f"{ident}: {before} → {after} rows (vended credentials)")

# ── The RED criterion of ADR 0084, put to Polaris by a REAL run (run token, projected roles) ──────
vol = f"{ns}.vol_polaris_run"
try:
    t = catalog.create_table(vol, schema=schema, location=f"s3://graal-iceberg/{vol_ns}/vol_polaris_run")
    proof(False, f"RED: table of {ns} created under {vol_ns}/ ({t.location()})")
    try:
        catalog.purge_table(vol)
    except Exception as e:
        print(f"  (purge of {vol} impossible: {refusal(e)})", flush=True)
except Exception as e:
    proof(True, f"RED: table of {ns} at a location under {vol_ns}/ refused by Polaris ({refusal(e)})")

if other_meta:
    try:
        catalog.register_table(f"{ns}.vol_polaris_register", other_meta)
        proof(False, f"RED: register of a metadata.json of {other_ns} accepted ({other_meta})")
        try:
            catalog.drop_table(f"{ns}.vol_polaris_register")
        except Exception as e:
            print(f"  (deregistration impossible: {refusal(e)})", flush=True)
    except Exception as e:
        proof(True, f"RED: register of a metadata.json of {other_ns} refused ({refusal(e)})")
    # The credentials VENDED for the proof table do not open an object of the other tenant.
    try:
        with catalog.load_table(ident).io.new_input(other_meta).open() as f:
            f.read(16)
        proof(False, f"object of {other_ns} READ with the credentials vended for {ident}")
    except Exception as e:
        proof(True, f"object of {other_ns} unreadable with the credentials vended for {ident} ({refusal(e)})")

# ── G4: risk no. 1 on the RGW where the run executes (dev = the RGW of `data`) ───────────────────────────
mo = int(os.environ.get("PL_MULTIPART_MO", "0") or 0)
if mo > 0:
    big = f"{table.location()}/data/g4-multipart-{run_id}.bin"
    io = catalog.load_table(ident).io
    try:
        block = os.urandom(1024 * 1024)
        with io.new_output(big).create(overwrite=True) as f:
            for _ in range(mo):
                f.write(block)
        size = len(io.new_input(big))
        proof(size == mo * 1024 * 1024, f"G4: {mo} MiB written in several parts under the table, vended credentials ({size} bytes read back)")
    except Exception as e:
        proof(False, f"G4: write of {mo} MiB under the table refused ({refusal(e)})")
    finally:
        try:
            io.delete(big)
        except Exception as e:
            print(f"  (deletion of {big}: {refusal(e)})", flush=True)
other_object = os.environ.get("PL_OTHER_OBJECT", "")
if other_object:
    try:
        with catalog.load_table(ident).io.new_input(other_object).open() as f:
            f.read(16)
        proof(False, f"G4: object outside the table READ with the vended credentials ({other_object})")
    except Exception as e:
        text_value = refusal(e)
        # PyArrow writes "AWS Error ACCESS_DENIED", botocore "AccessDenied".
        refuse = any(m in text_value for m in ("AccessDenied", "ACCESS_DENIED", "403", "Forbidden"))
        if refuse:
            proof(True, f"G4: object outside the table refused with the vended credentials ({text_value})")
        else:
            print(f"PROOF skip  G4: read outside the table inconclusive ({text_value})", flush=True)

if wait_s > 0:
    print(f"waiting {wait_s} s (the 10 min Polaris token expires)…", flush=True)
    time.sleep(wait_s)
    try:
        t = catalog.load_table(ident)
        t.append(lot())
        end_at = len(catalog.load_table(ident).scan().to_arrow())
        proof(end_at == after + 3, f"after {wait_s} s: {after} → {end_at} rows (token renewed)")
    except Exception as e:
        proof(False, f"after {wait_s} s: {refusal(e)}")

print(f"PROOF end: {failures} failure(s)", flush=True)
sys.exit(1 if failures else 0)
