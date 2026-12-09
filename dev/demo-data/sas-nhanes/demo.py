#!/usr/bin/env -S uv run
# SPDX-License-Identifier: Apache-2.0
# /// script
# requires-python = ">=3.11"
# dependencies = ["httpx>=0.27"]
# ///
"""Démo SAS sur un vrai projet graal : le programme officiel du CDC (courbes de croissance 2000, inchangé)
sur NHANES 2017-2018, en job `sas` du projet `previsions` du locataire `energie-demo` — par l'API, comme la
console le ferait.

1. les quatre fichiers du projet (dev/data/sas-nhanes/, `fetch.sh`) deviennent des bibliothèques du locataire
   (POST /libraries ; un fichier déjà présent, même nom et même taille, est réutilisé) ;
2. le job `nhanes-croissance-cdc` (type sas, programme `croissance.sas`, ces bibliothèques, identité du projet)
   est créé ou remplacé, puis lancé ;
3. on attend l'état final, on relit le journal (listing SAS compris) et `run.metadata.results` ;
4. on interroge les tables Iceberg écrites (`nhanes_synthese`) par l'entrepôt SQL du locataire (Trino).

Code 0 seulement si le run est `complete`, sans ERROR, et la synthèse lisible en SQL.

    dev/demo-data/sas-nhanes/fetch.sh
    uv run dev/demo-data/sas-nhanes/demo.py                       # dev, claire
    uv run dev/demo-data/sas-nhanes/demo.py --cas erreur          # le « jamais silencieux » : code 2, failed

Mot de passe : GRAAL_DEMO_PASSWORD (environnement, ou dev/.env du dépôt), jamais affiché.
"""
from __future__ import annotations

import argparse
import json
import os
import sys
import time
from pathlib import Path

import httpx

ICI = Path(__file__).resolve().parent
DONNEES = ICI.parent.parent / "data" / "sas-nhanes"
FICHIERS = ["DEMO_J.xpt", "BMX_J.xpt", "CDCref_d.csv", "cdc-source-code.sas"]
VND = "application/vnd.graal.systems.v1.{}+json"
FINAUX = {"complete", "completed", "failed", "error", "killed", "cancelled"}
# Deux variantes courtes pour montrer qu'un programme faux ou hors liste ÉCHOUE, nommé, sans nouvel essai.
CAS = {
    "erreur": ["data b; set table_absente; run;"],
    "hors-liste": ["data a; x = 1; y = 2; run;", "proc glm data=a; model y = x; run;"],
}


def mot_de_passe() -> str:
    pw = os.environ.get("GRAAL_DEMO_PASSWORD", "")
    if pw:
        return pw
    for env in (ICI.parent.parent / ".env",):
        if env.is_file():
            for ligne in env.read_text().splitlines():
                if ligne.startswith("GRAAL_DEMO_PASSWORD="):
                    return ligne.split("=", 1)[1].strip().strip("'\"")
    sys.exit("✘ GRAAL_DEMO_PASSWORD absent (environnement ou dev/.env)")


class Api:
    def __init__(self, origine: str, tenant: str, jeton: str) -> None:
        self.tenant = tenant
        self.http = httpx.Client(base_url=f"{origine}/api/v1", timeout=120,
                                 headers={"Authorization": f"Bearer {jeton}", "X-Tenant": tenant})

    def req(self, methode: str, chemin: str, type_: str | None = None, corps=None, **kw):
        h = {}
        if type_:
            h["Accept"] = VND.format(type_)
            if corps is not None:
                h["Content-Type"] = VND.format(type_)
        r = self.http.request(methode, chemin, headers=h, json=corps, **kw)
        if r.status_code >= 400:
            raise SystemExit(f"✘ {methode} {chemin} → {r.status_code} {r.text[:300]}")
        return r.json() if r.content and "json" in r.headers.get("content-type", "") else r.text

    def liste(self, chemin: str, type_: str, **params) -> list[dict]:
        corps = self.req("GET", chemin, type_, params=params)
        return corps.get("content", []) if isinstance(corps, dict) else corps


def main() -> int:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--origine", default="https://app.dev.graal.systems")
    p.add_argument("--identite-url", default="https://identity.dev.graal.systems")
    p.add_argument("--tenant", default="energie-demo")
    p.add_argument("--utilisateur", default="claire")
    p.add_argument("--projet", default="previsions")
    p.add_argument("--identite", default="previsions-runner")
    p.add_argument("--infrastructure", default="ce-cluster")
    p.add_argument("--entrepot", default="entrepot-dev")
    p.add_argument("--instance", default="Standard_Development_D1_v1")
    p.add_argument("--cas", choices=["nhanes", *CAS], default="nhanes")
    p.add_argument("--delai", type=int, default=600)
    a = p.parse_args()

    realm = httpx.get(f"{a.origine}/api/v1/tenants/{a.tenant}", params={"attribute": "realm"}, timeout=30).json()
    realm = realm.get("realm") if isinstance(realm, dict) else realm
    jeton = httpx.post(f"{a.identite_url}/realms/{realm}/protocol/openid-connect/token", timeout=30, data={
        "grant_type": "password", "client_id": "graal-ui", "username": a.utilisateur,
        "password": mot_de_passe()}).json().get("access_token")
    if not jeton:
        sys.exit(f"✘ connexion de {a.utilisateur} refusée (realm {realm})")
    api = Api(a.origine, a.tenant, jeton)

    projet = next(x for x in api.liste("/projects", "project") if x["name"] == a.projet)
    identite = next(x for x in api.liste("/identities", "identity") if x["name"] == a.identite)
    infra = next(x for x in api.liste("/infrastructures", "infrastructure") if x["name"] == a.infrastructure)

    cles = []
    if a.cas == "nhanes":
        manquants = [f for f in FICHIERS if not (DONNEES / f).is_file()]
        if manquants:
            sys.exit(f"✘ {manquants} absents de {DONNEES} — lancer d'abord fetch.sh")
        existantes = {(b["filename"], b.get("size")): b["key"] for b in api.liste("/libraries", "blobmetadata")}
        for f in FICHIERS:
            contenu = (DONNEES / f).read_bytes()
            cle = existantes.get((f, len(contenu)))
            if not cle:
                rendu = api.req("POST", "/libraries", "blobmetadata", files={"filename": (f, contenu, "application/octet-stream")})
                cle = (rendu[0] if isinstance(rendu, list) else rendu)["key"]
            cles.append(cle)
            print(f"✔ fichier du projet {f} ({len(contenu)} o) → bibliothèque {cle}", flush=True)
        lignes = (ICI / "croissance.sas").read_text().splitlines()
    else:
        lignes = CAS[a.cas]

    nom = "nhanes-croissance-cdc" if a.cas == "nhanes" else f"sas-{a.cas}"
    for j in api.liste(f"/projects/{projet['id']}/jobs", "job", size=200):
        if j.get("name") == nom:
            api.req("DELETE", f"/jobs/{j['id']}")
    job = api.req("POST", f"/projects/{projet['id']}/jobs", "job", {
        "name": nom, "identity_id": identite["id"], "timeout_seconds": 900, "max_retries": 2,
        "description": "Programme SAS du CDC (courbes de croissance 2000, inchangé) sur NHANES 2017-2018 — graal-sas, sans licence SAS"
        if a.cas == "nhanes" else f"Démo graal-sas : cas « {a.cas} » (doit échouer, nommé, sans nouvel essai)",
        "libraries": [{"type": "file", "key": k} for k in cles],
        "options": {"type": "sas", "instance_type": a.instance, "lines": lignes}})
    run = api.req("POST", f"/jobs/{job['id']}/runs", "jobrun", {"name": f"démo {a.cas}", "infrastructure_id": infra["id"]})
    print(f"✔ job {job['id']} ({nom}), run {run['id']} lancé", flush=True)

    t0, lu, fini = time.time(), {}, None
    while time.time() - t0 < a.delai:
        lu = api.req("GET", f"/jobs/{job['id']}/runs/{run['id']}", "jobrun")
        if lu.get("status") in FINAUX:
            fini = fini or time.time()
            if (lu.get("metadata") or {}).get("results") is not None or time.time() - fini > 30:
                break
        time.sleep(5)
    duree = round(time.time() - t0)
    journal = api.req("GET", f"/jobs/{job['id']}/runs/{run['id']}/logs", "log")
    texte = "\n".join(x.get("message", x.get("line", "")) if isinstance(x, dict) else str(x)
                      for x in (journal if isinstance(journal, list) else [journal]))
    print("\n".join(texte.splitlines()[-60:]))
    resultats = (lu.get("metadata") or {}).get("results")
    print(json.dumps({"statut": lu.get("status"), "duree_s": duree, "results": resultats}, ensure_ascii=False))

    if a.cas != "nhanes":
        attendu = {"erreur": 2, "hors-liste": 3}[a.cas]
        ok = lu.get("status") == "failed" and (resultats or {}).get("exit_code") == attendu
        print(("✔" if ok else "✘") + f" cas {a.cas} : failed attendu, code {attendu}")
        return 0 if ok else 1

    ok = lu.get("status") in ("complete", "completed") and (resultats or {}).get("errors") == 0
    entrepot = next(x for x in api.liste("/datawarehouses", "datawarehouse") if x["name"] == a.entrepot)
    q = api.req("POST", f"/datawarehouses/{entrepot['id']}/queries", "query",
                {"sql": "SELECT tranche, sex, enfants, pct_obesite, bmiz_moyen FROM nhanes_synthese ORDER BY tranche, sex",
                 "limit": 20})
    lignes_sql = q.get("rows") or q.get("data") or []
    print(json.dumps(q, ensure_ascii=False)[:1500])
    ok = ok and len(lignes_sql) == 6
    print(("✔" if ok else "✘") + " run complete sans ERROR, synthèse NHANES lisible en SQL (6 lignes attendues)")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
