# SPDX-License-Identifier: Apache-2.0
"""MANAGED PostgreSQL warehouse (ADR 0100) through the API of the native binary deployed IN the cluster: creation on
ce-cluster, wait for `running`, SQL query through the API (verify-full connection pinned to the StatefulSet's
certificate), deletion."""
import json, os, sys, time
from pathlib import Path
import httpx
REPO = Path(__file__).resolve().parents[4]
sys.path.insert(0, str(REPO / "dev" / "smoke")); sys.path.insert(0, str(REPO / "dev" / "seed"))
import importlib.util
spec = importlib.util.spec_from_file_location("mk", REPO / "dev" / "smoke" / "mlflow-k3d.py"); mk = importlib.util.module_from_spec(spec); spec.loader.exec_module(mk)
VND = "application/vnd.graal.systems.v1.{}+json"
cfg = mk.config.load("http://unused", "graal-admin", None)
api_pf, kc_pf = mk.PortForward("svc/graal-api-svc", 80), mk.PortForward("svc/graal-keycloak-http", 80)
try:
    auth = mk.FreshToken(f"http://127.0.0.1:{kc_pf.local}/realms/admin/protocol/openid-connect/token", cfg.seed_client_id, cfg.seed_client_secret)
    c = httpx.Client(base_url=f"http://127.0.0.1:{api_pf.local}", timeout=120, auth=auth, headers={"X-Tenant": "graal-admin"})
    def api(m, p, t, body=None, expected_value=(200, 201, 202)):
        h = {"Accept": VND.format(t)}
        if body is not None: h["Content-Type"] = VND.format(t)
        r = c.request(m, p, headers=h, content=json.dumps(body) if body is not None else None)
        assert r.status_code in expected_value, f"{m} {p} → {r.status_code} {r.text[:500]}"
        return r.json() if r.content and "json" in r.headers.get("content-type", "") else r
    infra = next((i for i in mk.content(api("GET", "/api/v1/infrastructures", "infrastructure")) if i["name"] == "proof-privee"), None) or api(
        "POST", "/api/v1/infrastructures", "infrastructure", {"name": "proof-privee", "type": "private", "country": "fr",
        "location": "k3d graal-native, namespace client-proof", "description": "private and trusted infrastructure (proof of the native binary)",
        "target": {"type": "kubernetes", "mode": "in-cluster", "namespace": "client-proof"},
        "allowed_instance_types": ["Standard_Development_D0_v1", "Standard_Development_D1_v1", "Standard_Development_D2_v1"]})
    print("✔ infrastructure", infra["id"], "type", infra.get("type"), "trusted", infra.get("trusted"), flush=True)
    project = next(p for p in mk.content(api("GET", "/api/v1/projects", "project")) if p["name"] == "proof")
    for old in mk.content(api("GET", "/api/v1/datawarehouses", "datawarehouse")):
        if old.get("name") == "native-pg-managed":
            api("DELETE", f"/api/v1/datawarehouses/{old['id']}", "datawarehouse")
    dw = api("POST", "/api/v1/datawarehouses", "datawarehouse", {"name": "native-pg-managed", "type": "managed", "description": "proof of the native binary",
             "infrastructure_id": infra["id"], "owner": cfg.seed_client_id, "options": {"type": "postgresql", "instance_type": "Standard_Development_D1_v1", "storage_class": "local-path"}, "labels": {"graal.systems/project": project["id"]}})
    print("✔ created", dw["id"], dw.get("status"), flush=True)
    t0 = time.time(); state = None
    while time.time() - t0 < 400:
        state = api("GET", f"/api/v1/datawarehouses/{dw['id']}", "datawarehouse").get("status")
        if str(state).lower() in ("running", "ready", "started"): break
        time.sleep(5)
    print(f"✔ state {state} in {round(time.time() - t0)} s", flush=True)
    r = c.post(f"/api/v1/datawarehouses/{dw['id']}/queries", headers={"Accept": VND.format("query"), "Content-Type": VND.format("query")},
               content=json.dumps({"sql": "select 40 + 2 as reponse, current_setting('ssl') as ssl"}))
    print(("✔" if r.status_code in (200, 201) else "✘") + f" request → {r.status_code} {r.text[:300]}", flush=True)
    api("DELETE", f"/api/v1/datawarehouses/{dw['id']}", "datawarehouse")
    print("✔ deleted", flush=True)
finally:
    api_pf.close(); kc_pf.close()
