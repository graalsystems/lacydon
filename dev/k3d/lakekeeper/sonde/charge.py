# SPDX-License-Identifier: Apache-2.0
"""Critère 7 (empreinte sous charge) : 10 écritures PyIceberg en parallèle, identifiants vendus."""
import requests, datetime, time, concurrent.futures as cf
import pyarrow as pa
from pyiceberg.catalog.rest import RestCatalog
ISS = "http://10.231.77.20:18555"
tok = requests.get(f"{ISS}/mint/energie-demo~u-a").json()["access_token"]
schema = pa.schema([("jour", pa.date32()), ("valeur", pa.float64())])
def un(i):
    cat = RestCatalog(f"c{i}", **{"uri": "http://10.231.77.40:8181/catalog", "warehouse": "graal", "token": tok, "header.X-Iceberg-Access-Delegation": "vended-credentials"})
    tid = f"t_energie_demo.charge_{i}"
    try: cat.drop_table(tid)
    except Exception: pass
    t = cat.create_table(tid, schema=schema)
    t0 = time.time()
    for k in range(5):
        t.append(pa.table({"jour": [datetime.date(2026, 10, 19)] * 1000, "valeur": [float(k)] * 1000}, schema=schema))
    return i, len(cat.load_table(tid).scan().to_arrow()), round(time.time() - t0, 1)
t0 = time.time()
with cf.ThreadPoolExecutor(10) as ex:
    for r in ex.map(un, range(10)): print("table", r, flush=True)
print("total", round(time.time() - t0, 1), "s")
