#!/usr/bin/env -S uv run
# SPDX-License-Identifier: Apache-2.0
# /// script
# requires-python = ">=3.11"
# dependencies = ["httpx>=0.27"]
# ///
"""Démo SAS « projet réel » sur dev : le projet multi-fichiers « bilan électrique régional »
(dev/demo-data/sas-energie/projet) exécuté par un job `sas` du projet `previsions` (locataire
`energie-demo`), par l'API — le même parcours que la console.

1. l'archive du projet (prepare.sh : programmes, macros d'autocall, référentiels Excel/CSV, extraits ODRÉ)
   devient une bibliothèque du locataire (réutilisée si déjà déposée, même nom et même taille) ;
2. le job `bilan-electrique-sas` est créé ou remplacé : programme principal `main.sas` dans l'archive,
   variables d'environnement ANNEE / REGION_FOCUS / SORTIE=iceberg, publication des sorties sous
   s3://<bucket du projet>/rapports-sas ;
3. run, attente, journal (étapes horodatées du projet, listing SAS), `results.outputs` (rapport HTML,
   classeurs Excel, tables) ;
4. relecture des tables écrites au lac par l'entrepôt SQL du locataire (Trino).

    dev/demo-data/sas-energie/prepare.sh                  # une fois : données ODRÉ 2024 + archive
    uv run dev/demo-data/sas-energie/demo.py              # dev, claire
    uv run dev/demo-data/sas-energie/demo.py --region 84  # focus Auvergne-Rhône-Alpes (variable du job)

Mot de passe : GRAAL_DEMO_PASSWORD (environnement, ou dev/.env), jamais affiché.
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
VND = "application/vnd.graal.systems.v1.{}+json"
FINAUX = {"complete", "completed", "failed", "error", "killed", "cancelled"}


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
        self.http = httpx.Client(base_url=f"{origine}/api/v1", timeout=300,
                                 headers={"Authorization": f"Bearer {jeton}", "X-Tenant": tenant})

    def req(self, methode: str, chemin: str, type_: str | None = None, corps=None, **kw):
        h = {}
        if type_:
            h["Accept"] = VND.format(type_)
            if corps is not None:
                h["Content-Type"] = VND.format(type_)
        r = self.http.request(methode, chemin, headers=h, json=corps, **kw)
        if r.status_code >= 400:
            raise SystemExit(f"✘ {methode} {chemin} → {r.status_code} {r.text[:400]}")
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
    p.add_argument("--instance", default="Standard_Development_D2_v1")
    p.add_argument("--archive", type=Path, default=ICI.parent.parent / "data" / "sas-energie" / "projet-energie.zip")
    p.add_argument("--annee", default="2024")
    p.add_argument("--region", default="44", help="code INSEE de la région du focus (variable REGION_FOCUS)")
    p.add_argument("--delai", type=int, default=900)
    a = p.parse_args()
    if not a.archive.is_file():
        sys.exit(f"✘ {a.archive} absent — lancer d'abord dev/demo-data/sas-energie/prepare.sh")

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
    bucket = next(b for b in api.liste("/buckets", "bucket")
                  if (b.get("labels") or {}).get("graal.systems/project") == projet["id"])
    nom_bucket = (bucket.get("uri") or {}).get("path", "").removeprefix("s3://").split("/")[0]

    contenu = a.archive.read_bytes()
    existantes = {(b["filename"], b.get("size")): b["key"] for b in api.liste("/libraries", "blobmetadata")}
    cle = existantes.get((a.archive.name, len(contenu)))
    if not cle:
        rendu = api.req("POST", "/libraries", "blobmetadata",
                        files={"filename": (a.archive.name, contenu, "application/zip")})
        cle = (rendu[0] if isinstance(rendu, list) else rendu)["key"]
    print(f"✔ archive du projet {a.archive.name} ({len(contenu) // 1024} Kio) → bibliothèque {cle}", flush=True)

    nom = "bilan-electrique-sas"
    for j in api.liste(f"/projects/{projet['id']}/jobs", "job", size=200):
        if j.get("name") == nom:
            api.req("DELETE", f"/jobs/{j['id']}")
    sortie = f"s3://{nom_bucket}/rapports-sas"
    job = api.req("POST", f"/projects/{projet['id']}/jobs", "job", {
        "name": nom, "identity_id": identite["id"], "timeout_seconds": 1800, "max_retries": 0,
        "description": "Projet SAS multi-fichiers : bilan électrique régional (ODRÉ), rapports HTML/Excel, "
                       "tables au lac — graal-sas, sans licence SAS",
        "options": {"type": "sas", "instance_type": a.instance, "program": "main.sas",
                    "archive": {"type": "file", "key": cle}, "output": sortie,
                    "env": {"ANNEE": a.annee, "REGION_FOCUS": a.region, "SORTIE": "iceberg"}}})
    run = api.req("POST", f"/jobs/{job['id']}/runs", "jobrun", {"name": "démo projet SAS",
                                                                  "infrastructure_id": infra["id"]})
    print(f"✔ job {job['id']} ({nom}), run {run['id']} lancé ; sorties publiées sous {sortie}", flush=True)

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
    print("\n".join(l for l in texte.splitlines() if l.startswith(("NOTE: [bilan", "WARNING", "ERROR", "NOTE: Publié",
                                                                  "NOTE: Projet", "NOTE: graal-sas"))))
    res = (lu.get("metadata") or {}).get("results") or {}
    print(json.dumps({"statut": lu.get("status"), "duree_s": duree, "exit_code": res.get("exit_code"),
                      "outputs": res.get("outputs")}, ensure_ascii=False, indent=1))

    noms = {o.get("name") for o in res.get("outputs") or []}
    attendus = {f"rapport_bilan_{a.annee}.html", f"bilan_{a.annee}.xlsx", f"indicateurs_{a.annee}.xlsx", "listing.txt"}
    ok = lu.get("status") in ("complete", "completed") and res.get("errors") == 0 and attendus <= noms
    entrepot = next(x for x in api.liste("/datawarehouses", "datawarehouse") if x["name"] == a.entrepot)
    q = api.req("POST", f"/datawarehouses/{entrepot['id']}/queries", "query",
                {"sql": f"SELECT zone, libelle, conso_twh, production_twh, part_enr FROM bilan_synthese_{a.annee} "
                        "ORDER BY conso_twh DESC", "limit": 20})
    lignes = q.get("rows") or q.get("data") or []
    print(json.dumps(q, ensure_ascii=False)[:1200])
    ok = ok and len(lignes) == 12
    print(("✔" if ok else "✘") + " run complete sans ERROR, rapports publiés, synthèse (12 régions) lisible en SQL")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
