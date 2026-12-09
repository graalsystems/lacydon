# SPDX-License-Identifier: Apache-2.0
"""Entrepôt GÉRÉ PostgreSQL (ADR 0100) par l'API du binaire natif déployé DANS le cluster : création sur ce-cluster,
attente de `running`, requête SQL par l'API (connexion verify-full épinglée au certificat du StatefulSet), suppression."""
import json, os, sys, time
from pathlib import Path
import httpx
REPO = Path(__file__).resolve().parents[4]
sys.path.insert(0, str(REPO / "dev" / "smoke")); sys.path.insert(0, str(REPO / "dev" / "seed"))
import importlib.util
spec = importlib.util.spec_from_file_location("mk", REPO / "dev" / "smoke" / "mlflow-k3d.py"); mk = importlib.util.module_from_spec(spec); spec.loader.exec_module(mk)
VND = "application/vnd.graal.systems.v1.{}+json"
cfg = mk.config.charger("http://unused", "graal-admin", None)
api_pf, kc_pf = mk.PortForward("svc/graal-api-svc", 80), mk.PortForward("svc/graal-keycloak-http", 80)
try:
    auth = mk.JetonFrais(f"http://127.0.0.1:{kc_pf.local}/realms/admin/protocol/openid-connect/token", cfg.seed_client_id, cfg.seed_client_secret)
    c = httpx.Client(base_url=f"http://127.0.0.1:{api_pf.local}", timeout=120, auth=auth, headers={"X-Tenant": "graal-admin"})
    def api(m, p, t, corps=None, attendu=(200, 201, 202)):
        h = {"Accept": VND.format(t)}
        if corps is not None: h["Content-Type"] = VND.format(t)
        r = c.request(m, p, headers=h, content=json.dumps(corps) if corps is not None else None)
        assert r.status_code in attendu, f"{m} {p} → {r.status_code} {r.text[:500]}"
        return r.json() if r.content and "json" in r.headers.get("content-type", "") else r
    infra = next((i for i in mk.contenu(api("GET", "/api/v1/infrastructures", "infrastructure")) if i["name"] == "preuve-privee"), None) or api(
        "POST", "/api/v1/infrastructures", "infrastructure", {"name": "preuve-privee", "type": "private", "country": "fr",
        "location": "k3d graal-natif, namespace client-preuve", "description": "infrastructure privée et fiable (preuve du binaire natif)",
        "target": {"type": "kubernetes", "mode": "in-cluster", "namespace": "client-preuve"},
        "allowed_instance_types": ["Standard_Development_D0_v1", "Standard_Development_D1_v1", "Standard_Development_D2_v1"]})
    print("✔ infrastructure", infra["id"], "type", infra.get("type"), "fiable", infra.get("trusted"), flush=True)
    projet = next(p for p in mk.contenu(api("GET", "/api/v1/projects", "project")) if p["name"] == "preuve")
    for ancien in mk.contenu(api("GET", "/api/v1/datawarehouses", "datawarehouse")):
        if ancien.get("name") == "natif-pg-gere":
            api("DELETE", f"/api/v1/datawarehouses/{ancien['id']}", "datawarehouse")
    dw = api("POST", "/api/v1/datawarehouses", "datawarehouse", {"name": "natif-pg-gere", "type": "managed", "description": "preuve du binaire natif",
             "infrastructure_id": infra["id"], "owner": cfg.seed_client_id, "options": {"type": "postgresql", "instance_type": "Standard_Development_D1_v1", "storage_class": "local-path"}, "labels": {"graal.systems/project": projet["id"]}})
    print("✔ créé", dw["id"], dw.get("status"), flush=True)
    t0 = time.time(); etat = None
    while time.time() - t0 < 400:
        etat = api("GET", f"/api/v1/datawarehouses/{dw['id']}", "datawarehouse").get("status")
        if str(etat).lower() in ("running", "ready", "started"): break
        time.sleep(5)
    print(f"✔ état {etat} en {round(time.time() - t0)} s", flush=True)
    r = c.post(f"/api/v1/datawarehouses/{dw['id']}/queries", headers={"Accept": VND.format("query"), "Content-Type": VND.format("query")},
               content=json.dumps({"sql": "select 40 + 2 as reponse, current_setting('ssl') as ssl"}))
    print(("✔" if r.status_code in (200, 201) else "✘") + f" requête → {r.status_code} {r.text[:300]}", flush=True)
    api("DELETE", f"/api/v1/datawarehouses/{dw['id']}", "datawarehouse")
    print("✔ supprimé", flush=True)
finally:
    api_pf.close(); kc_pf.close()
