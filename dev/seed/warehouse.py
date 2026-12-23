# SPDX-License-Identifier: Apache-2.0
"""The demo SQL warehouse (ADR 0020): a `trino` warehouse of the tenant, and ONE Iceberg
table loaded from the Parquet files of dev/data — then the proof, through the API, that a query reads it.

What the script does, in order, idempotent:
  1. `claire` creates (or finds) the `entrepot-energie` warehouse, of type `trino`: graal-api creates
     the `iceberg.t_<tenant>` schema in the PLATFORM's Trino (dev/k3d/platform/up.sh);
  2. the `iceberg.t_energie_demo.temperature_quotidienne` table is created and filled from
     dev/data/temperature-quotidienne-regionale/*/data.parquet, if it is empty. Written by
     Trino itself (`CREATE TABLE`, `INSERT … VALUES` in batches), under the `graal-api` principal
     (TRINO_JWT_KEY key of dev/.env), through an ephemeral port-forward to the chart's Service:
     it is a workstation ADMINISTRATION gesture, not a function of the API, which is read-only;
  3. `POST /datawarehouses/{id}/queries` with `SELECT count(*) …` with `claire`'s token:
     exit code 0 only if rows come back.

Usage: uv run --project dev/seed --with pyarrow python dev/seed/warehouse.py [--api URL] [--tenant ID]
Prerequisites: stack A (dev/api-image.sh with the k3d Trino plugged in), seed.py done.
"""

from __future__ import annotations

import argparse
import base64
import glob
import hashlib
import hmac
import json
import socket
import ssl
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from graal_seed import config  # noqa: E402
from graal_seed.steps import STEPS, Options, build, execute  # noqa: E402

WAREHOUSE_NAME = "entrepot-energie"
TABLE = "temperature_quotidienne"
CONTEXT = "k3d-graal"
LOT = 1000


def b64u(b: bytes) -> str:
    return base64.urlsafe_b64encode(b).rstrip(b"=").decode()


def trino_token(key_b64: str) -> str:
    """HS256, subject graal-api: the only principal that the platform's Trino authenticates."""
    key_name = base64.b64decode(key_b64)
    now = int(time.time())
    header_row = b64u(json.dumps({"alg": "HS256", "typ": "JWT"}).encode())
    charge = b64u(json.dumps({"sub": "graal-api", "iss": "graal-api", "aud": "trino",
                              "iat": now, "exp": now + 300}).encode())
    signature = b64u(hmac.new(key_name, f"{header_row}.{charge}".encode(), hashlib.sha256).digest())
    return f"{header_row}.{charge}.{signature}"


class Trino:
    """A minimal REST client (v1/statement) on an ephemeral port-forward, TLS verified by the chart's CA."""

    def __init__(self, key_name: str) -> None:
        self.key_name = key_name
        with socket.socket() as s:
            s.bind(("127.0.0.1", 0))
            self.port = s.getsockname()[1]
        ca = subprocess.run(
            ["kubectl", "--context", CONTEXT, "-n", "graal", "get", "secret", "graal-trino-tls",
             "-o", "jsonpath={.data.ca\\.crt}"], check=True, capture_output=True, text=True).stdout
        self.ca = tempfile.NamedTemporaryFile("wb", suffix=".crt", delete=False)
        self.ca.write(base64.b64decode(ca))
        self.ca.close()
        self.ssl = ssl.create_default_context(cafile=self.ca.name)
        # The certificate carries the Service name, not 127.0.0.1: the chain is verified, the name is not
        # (graal-api, for its part, verifies both).
        self.ssl.check_hostname = False
        self.pf = subprocess.Popen(
            ["kubectl", "--context", CONTEXT, "-n", "graal", "port-forward", "svc/graal-trino",
             f"{self.port}:8443"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        for _ in range(50):
            try:
                with socket.create_connection(("127.0.0.1", self.port), timeout=0.2):
                    return
            except OSError:
                time.sleep(0.2)
        raise SystemExit("✘ port-forward to svc/graal-trino impossible (dev/k3d/platform/up.sh?)")

    def close_connection(self) -> None:
        self.pf.terminate()
        Path(self.ca.name).unlink(missing_ok=True)

    def sql(self, query_text: str) -> list[list]:
        headers = {"X-Trino-User": "graal-api", "Authorization": "Bearer " + trino_token(self.key_name),
                   "X-Trino-Source": "dev-seed-warehouse"}
        req = urllib.request.Request(f"https://127.0.0.1:{self.port}/v1/statement",
                                     data=query_text.encode(), headers=headers, method="POST")
        r = json.load(urllib.request.urlopen(req, timeout=60, context=self.ssl))
        lines: list[list] = []
        while True:
            lines += r.get("data") or []
            if "error" in r:
                raise RuntimeError(r["error"].get("message", "Trino error"))
            next_one = r.get("nextUri")
            if not next_one:
                return lines
            next_one = next_one.replace(next_one.split("/v1/")[0], f"https://127.0.0.1:{self.port}")
            r = json.load(urllib.request.urlopen(urllib.request.Request(next_one, headers=headers),
                                                 timeout=120, context=self.ssl))


def sql_literal(v) -> str:
    if v is None:
        return "NULL"
    if isinstance(v, (int, float)):
        return repr(float(v)) if isinstance(v, float) else str(v)
    if hasattr(v, "isoformat"):
        return f"DATE '{v.isoformat()}'"
    return "'" + str(v).replace("'", "''") + "'"


def charger_table(trino: Trino, schema: str) -> int:
    import pyarrow.parquet as pq

    target = f'iceberg."{schema}".{TABLE}'
    trino.sql(f"""CREATE TABLE IF NOT EXISTS {target} (
        id varchar, date date, code_insee_region bigint, region varchar,
        tmin double, tmax double, tmoy double)""")
    already = trino.sql(f"SELECT count(*) FROM {target}")[0][0]
    if already:
        return already
    file_list = sorted(glob.glob(str(config.DATA_DIR / "temperature-quotidienne-regionale" / "*" / "data.parquet")))
    if not file_list:
        raise SystemExit("✘ no Parquet under dev/data/temperature-quotidienne-regionale (dev/demo-data/fetch.py)")
    cols = ["id", "date", "code_insee_region", "region", "tmin", "tmax", "tmoy"]
    total = 0
    for f in file_list:
        lines = pq.read_table(f, columns=cols).to_pylist()
        for i in range(0, len(lines), LOT):
            values = ",".join("(" + ",".join(sql_literal(l[c]) for c in cols) + ")" for l in lines[i:i + LOT])
            trino.sql(f"INSERT INTO {target} VALUES {values}")
            total += len(lines[i:i + LOT])
    return total


def main() -> int:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--api", default="http://localhost:8080")
    p.add_argument("--tenant", default="energie-demo")
    args = p.parse_args()

    cfg = config.load(args.api, args.tenant, None)
    ctx = build(cfg, Options(), lambda _m: None)
    execute(ctx, "verify", STEPS)
    api = ctx.api_user

    warehouse = api.find("/datawarehouses", "datawarehouse", name=WAREHOUSE_NAME)
    if not warehouse:
        warehouse = api.post("/datawarehouses", "datawarehouse", {
            "name": WAREHOUSE_NAME,
            "description": "SQL warehouse of the demo: a schema of the platform's Trino (ADR 0020)",
            "type": "managed",
            "options": {"type": "trino"},
        })
        print(f"✔ warehouse {WAREHOUSE_NAME} created ({warehouse['id']}, version {warehouse.get('version')})")
    else:
        print(f"✔ warehouse {WAREHOUSE_NAME} present ({warehouse['id']})")
    schema = (warehouse.get("metadata") or {}).get("schema") or "t_" + args.tenant.replace("-", "_")

    key_name = config.env_get("TRINO_JWT_KEY")
    if not key_name:
        print("✘ TRINO_JWT_KEY missing from dev/.env (dev/k3d/platform/up.sh sets it)")
        return 1
    trino = Trino(key_name)
    try:
        n = charger_table(trino, schema)
    finally:
        trino.close_connection()
    print(f"✔ table iceberg.{schema}.{TABLE}: {n} rows")

    code, result = api.status("POST", f"/datawarehouses/{warehouse['id']}/queries", "query", {
        "sql": f"SELECT region, count(*) AS days, round(avg(tmoy), 2) AS tmoy FROM {TABLE} GROUP BY region ORDER BY region",
        "limit": 20,
    })
    if code != 200 or not isinstance(result, dict) or not result.get("rows"):
        print(f"✘ POST /datawarehouses/{{id}}/queries → {code} {str(result)[:300]}")
        return 1
    print(f"✔ query through the API: {len(result['rows'])} rows in {result.get('elapsed_ms')} ms, "
          f"columns {[c['name'] for c in result['columns']]}, first: {result['rows'][0]}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
