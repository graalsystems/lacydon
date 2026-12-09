# SPDX-License-Identifier: Apache-2.0
"""Types de run du BINAIRE natif (ADR 0107, « Banc complet du binaire », 2026-11-08) : un run réel `complete` par
type — dbt, spark, flink (mode local) — par l'API du binaire, sur un cluster k3d JETABLE. Dérivé de
dev/smoke/runtimes-v1-1/runs.py : même bibliothèque du seed (claire crée les jobs, l'identité du job de démo les exécute),
mêmes sondes dbt et Flink ; Spark en plus (types/spark_natif.py, résultat relu). Python à bibliothèque : dev/seed/acte4.py.

Prérequis (--state) : graal-natif-api.kubeconfig (SA graal-api du cluster, write_sa_kubeconfig_lib, contexte
k3d-graal-natif-graal-api), pg.ip et pg.pw (le PostgreSQL de dbt sur le réseau du cluster), graal-sonde.jar (compilé
comme le fait runtimes-v1-1.sh) ; le seed joué (energie-demo) ; images de runtime importées dans le cluster.
Usage : uv run --project dev/seed python backend/tools/native/types-natif.py --api URL --state DOSSIER --seed dev/seed spark dbt flink
Flink : SANS number_task_managers (avec, c'est le mode standalone du lot L04 : 5 vCPU, refusé au quota de 4).
"""
from __future__ import annotations

import argparse
import base64
import io
import json
import sys
import tarfile
import time
from pathlib import Path

ASSETS = Path(__file__).resolve().parents[3] / "dev" / "smoke" / "runtimes-v1-1"
SCRIPTS = Path(__file__).resolve().parent / "types"
NOM_INFRA = "k3d-graal-natif (preuve du binaire natif)"
INSTANCE = "Standard_Development_D2_v1"
FINAUX = {"complete", "completed", "failed", "error", "killed", "cancelled"}
NOMS_JOBS = {"dbt": "dbt_energie_demo_v11", "dask": "dask_demo_v11", "ray": "ray_demo_v11",
             "flink": "flink_sonde_adr0044", "spark": "spark_natif"}
# Valeurs hostiles de la preuve Flink : chacune créerait /tmp/graal-pwned si un shell l'interprétait.
HOSTILE_CONF = "$(touch /tmp/graal-pwned)'; touch /tmp/graal-pwned; '"
HOSTILE_PARAMS = ["--sonde", "$(touch /tmp/graal-pwned)", "; touch /tmp/graal-pwned #", "`touch /tmp/graal-pwned`"]


def main() -> int:
    p = argparse.ArgumentParser()
    p.add_argument("--api", default="http://localhost:8181")
    p.add_argument("--tenant", default="energie-demo")
    p.add_argument("--state", required=True, type=Path)
    p.add_argument("--seed", required=True, type=Path)
    p.add_argument("--delai", type=int, default=420)
    p.add_argument("types", nargs="*", default=["dbt", "dask", "ray"])
    a = p.parse_args()
    sys.path.insert(0, str(a.seed))
    from graal_seed import config
    from graal_seed.etapes import (ETAPES, ROLE_INFRASTRUCTURE_READER, ROLE_SECRET_READER, EtapeJob,
                                   Options, _post_fichier_mesure, affecter_si_permission_manquante,
                                   construire, executer)

    cfg = config.charger(a.api, a.tenant, None)
    ctx = construire(cfg, Options(), lambda _m: None)
    executer(ctx, "verifier", ETAPES)
    identite = EtapeJob._identite(ctx, creer=False)
    assert identite, "identité du job de démo absente : seed.py d'abord"

    infra = ctx.api_user.trouver("/infrastructures", "infrastructure", name=NOM_INFRA)
    if not infra:
        kubeconfig = (a.state / "graal-natif-api.kubeconfig").read_text()
        infra = ctx.api_seed.post("/infrastructures", "infrastructure", {
            "name": NOM_INFRA, "type": "kubernetes", "country": "fr", "location": "poste local (k3d graal-rt)",
            "description": "cluster k3d distinct, preuve dbt/dask/ray v1.1 (dev/smoke/runtimes-v1-1.sh)",
            "target": {"type": "kubernetes", "mode": "kubeconfig", "context": "k3d-graal-natif-graal-api",
                       "kubeconfig": "base64:" + base64.b64encode(kubeconfig.encode()).decode()},
            "allowed_instance_types": [INSTANCE, "Standard_General_G0_v1"],
        })
    affecter_si_permission_manquante(ctx, ROLE_INFRASTRUCTURE_READER, "client", identite["id"],
                                     "infrastructure", infra["id"], "/infrastructure/read")
    print(f"infrastructure {infra['id']} ({NOM_INFRA}), identité {identite['id']}", flush=True)

    def librairie(nom: str, contenu: bytes) -> dict:
        code, corps = _post_fichier_mesure(ctx.api_user, "/libraries", "blobmetadata", nom, contenu)
        assert code in (200, 201) and corps and corps[0].get("key"), (code, corps)
        return {"type": "file", "key": corps[0]["key"]}

    def secret(nom: str, valeur: str) -> str:
        s = ctx.api_user.trouver("/secrets", "secret", name=nom) or ctx.api_user.post(
            "/secrets", "secret", {"name": nom, "data": valeur, "description": "preuve dbt v1.1 (k3d graal-rt)"})
        affecter_si_permission_manquante(ctx, ROLE_SECRET_READER, "client", identite["id"], "secret", s["id"], "/secret/read")
        return s["id"]

    def job(type_: str, corps: dict) -> dict:
        nom = NOMS_JOBS[type_]
        existant = ctx.api_user.trouver(f"/projects/{ctx.ids['projet']}/jobs", "job", name=nom)
        if existant:
            ctx.api_user.statut("DELETE", f"/jobs/{existant['id']}")
        return ctx.api_user.post(f"/projects/{ctx.ids['projet']}/jobs", "job", corps | {
            "name": nom, "identity_id": identite["id"], "timeout_seconds": 900, "max_retries": 0,
            "description": "D1 v1.1, mode local (dev/smoke/runtimes-v1-1.sh)"})

    jobs = {}
    if "dbt" in a.types:
        buf = io.BytesIO()
        with tarfile.open(fileobj=buf, mode="w:gz") as t:
            t.add(ASSETS / "dbt" / "energie_demo", arcname="energie_demo")
        # Hôte et base par l'environnement du job ; identifiants par les SECRETS du job
        # (unseal.properties -> env_var() du profiles.yml), jamais dans la spec du pod.
        jobs["dbt"] = job("dbt", {
            "libraries": [librairie("energie_demo.tar.gz", buf.getvalue())],
            "secrets": [secret("DBT_PG_USER", "demo"), secret("DBT_PG_PASSWORD", (a.state / "pg.pw").read_text().strip())],
            "options": {"type": "dbt", "instance_type": INSTANCE, "adapter": "postgres", "command": "seed run test",
                        "target": "demo", "env": {"DBT_PG_HOST": (a.state / "pg.ip").read_text().strip(), "DBT_PG_DBNAME": "demo"}}})
    if "dask" in a.types:
        jobs["dask"] = job("dask", {
            "parameters": ["regions"],
            "libraries": [librairie("dask_demo.py", (ASSETS / "dask_demo.py").read_bytes())],
            # number_workers et worker_instance_type : acceptés et ignorés en mode local.
            "options": {"type": "dask", "instance_type": INSTANCE, "module_name": "dask_demo", "function_name": "run",
                        "number_workers": 4, "worker_instance_type": "Standard_General_G0_v1"}})
    if "ray" in a.types:
        jobs["ray"] = job("ray", {
            "parameters": ["essai"],
            "libraries": [librairie("ray_demo.py", (ASSETS / "ray_demo.py").read_bytes())],
            "options": {"type": "ray", "instance_type": INSTANCE, "module_name": "ray_demo", "number_workers": 3}})

    if "spark" in a.types:
        principal = librairie("spark_natif.py", (SCRIPTS / "spark_natif.py").read_bytes())
        jobs["spark"] = job("spark", {"libraries": [principal],
            "options": {"type": "spark", "instance_type": INSTANCE, "main_library": principal}})
    if "flink" in a.types:
        jobs["flink"] = job("flink", {
            "parameters": HOSTILE_PARAMS,
            "libraries": [],
            # job_manager/task_manager_instance_type, number_task_managers : acceptés et ignorés (ADR 0044).
            # execution.target et kubernetes.* : écartés par le run.sh (nommés dans son journal).
            "options": {"type": "flink", "instance_type": INSTANCE,
                        "main_library": librairie("graal-sonde.jar", (a.state / "graal-sonde.jar").read_bytes()),
                        "main_class_name": "GraalSonde",
                        "job_manager_instance_type": "Standard_General_G0_v1",
                        "task_manager_instance_type": "Standard_General_G0_v1",
                        "conf": {"graal.sonde": HOSTILE_CONF, "execution.target": "kubernetes-application",
                                 "kubernetes.namespace": "kube-system"}}})

    bilan, ok = {}, True
    for type_, j in jobs.items():
        code, run = ctx.api_user.statut("POST", f"/jobs/{j['id']}/runs", "jobrun",
                                        {"name": f"preuve v1.1 {type_}", "infrastructure_id": infra["id"]})
        assert code in (200, 201), (code, run)
        t0, final_vu, lu = time.time(), None, {}
        while time.time() - t0 < a.delai:
            lu = ctx.api_user.get(f"/jobs/{j['id']}/runs/{run['id']}", "jobrun") or {}
            if lu.get("status") in FINAUX:
                final_vu = final_vu or time.time()
                # Les résultats arrivent avec l'événement de fin : on leur laisse 20 s.
                if (lu.get("metadata") or {}).get("results") is not None or time.time() - final_vu > 20:
                    break
            time.sleep(5)
        results = (lu.get("metadata") or {}).get("results")
        bilan[type_] = {"job": j["id"], "run": run["id"], "status": lu.get("status"),
                        "duree_s": round(time.time() - t0), "results": results}
        attendu = lu.get("status") == "complete"
        if type_ == "dbt":
            commandes = {c.get("command"): c for c in (results or {}).get("commands", [])}
            attendu = attendu and {"seed", "run", "test"} <= set(commandes) and all(
                c.get("exit_code") == 0 for c in commandes.values()) and not (
                set(commandes["test"].get("counts", {})) - {"pass"})
        elif type_ == "spark":
            attendu = attendu and (results or {}).get("sum") == 9999900000
        elif type_ == "dask":
            attendu = attendu and (results or {}).get("type") == "dask"
        ok = ok and attendu
        print(("✔ " if attendu else "✘ ") + json.dumps(bilan[type_], ensure_ascii=False), flush=True)
    (a.state / "bilan.json").write_text(json.dumps(bilan, ensure_ascii=False, indent=2))
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
