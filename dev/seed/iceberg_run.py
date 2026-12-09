# SPDX-License-Identifier: Apache-2.0
"""Preuve de la façade REST Iceberg (ADR 0029) par un VRAI run python sur k3d.

1. l'identité du job de la démo reçoit `Catalog Contributor` sur le locataire (lire et écrire le
   catalogue Iceberg par la façade) ;
2. le job `job_iceberg_facade` (code : dev/seed/jobs/job_iceberg_facade.py, même identité et mêmes
   secrets que `job_conso_temp`, donc le même init-container `pull-secrets-and-files`) est créé s'il
   manque, puis lancé sur l'infrastructure `ce-cluster` ;
3. on attend son état final, on relit ses journaux (`PREUVE …`), puis on interroge Trino par
   `POST /datawarehouses/{id}/queries` : la table écrite par le run est lisible par le moteur SQL.

Usage : uv run --project dev/seed python dev/seed/iceberg_run.py [--api URL] [--tenant ID]
Prérequis : seed.py, dev/seed/entrepot.py, pile A avec Trino et la façade branchés (dev/api-image.sh).
"""

from __future__ import annotations

import argparse
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from graal_seed import config  # noqa: E402
from graal_seed.etapes import (  # noqa: E402
    ETAPES,
    NOM_INFRA,
    NOM_JOB,
    Options,
    _post_fichier_mesure,
    affecter_si_permission_manquante,
    construire,
    executer,
)

NOM = "job_iceberg_facade"
FICHIER = "job_iceberg_facade.py"
CATALOG_CONTRIBUTOR = "0000-0000-0000-0048"
FINAUX = {"complete", "completed", "failed", "error", "killed", "cancelled"}


def main() -> int:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--api", default="http://localhost:8080")
    p.add_argument("--tenant", default="energie-demo")
    p.add_argument("--delai", type=int, default=400)
    p.add_argument("--table", default="",
                   help="table écrite par le run (défaut preuve_facade) ; job distinct")
    p.add_argument("--sans-trino", action="store_true",
                   help="ne relit pas la table Trino (stockage S3 de la façade différent de celui de Trino)")
    p.add_argument("--attente", type=int, default=0,
                   help="run LONG (ADR 0029) : le job attend ATTENTE s puis écrit encore ; job distinct")
    args = p.parse_args()

    cfg = config.charger(args.api, args.tenant, None)
    ctx = construire(cfg, Options(), lambda _m: None)
    executer(ctx, "verifier", ETAPES)
    api = ctx.api_user

    modele = api.trouver("/jobs", "job", name=NOM_JOB)
    infra = api.trouver("/infrastructures", "infrastructure", name=NOM_INFRA)
    if not modele or not infra:
        print(f"✘ job {NOM_JOB} ou infrastructure {NOM_INFRA} absent — seed.py d'abord")
        return 1
    identite = modele["identity_id"]
    if affecter_si_permission_manquante(ctx, CATALOG_CONTRIBUTOR, "client", identite, "tenant", args.tenant, "/catalog/edit"):
        print(f"✔ Catalog Contributor posé pour l'identité {identite} sur le locataire {args.tenant}")
    else:
        print(f"✔ l'identité {identite} écrit déjà le catalogue")

    nom = NOM if args.attente <= 0 else f"{NOM}_longue_{args.attente}"
    if args.table or args.sans_trino:
        nom = f"{nom}_{args.table or 'defaut'}{'_sans_trino' if args.sans_trino else ''}"
    env = {}
    if args.attente > 0:
        env["ICEBERG_ATTENTE_S"] = str(args.attente)
    if args.table:
        env["ICEBERG_TABLE"] = args.table
    if args.sans_trino:
        env["ICEBERG_SANS_TRINO"] = "1"
    if args.attente > 0:
        args.delai = max(args.delai, args.attente + 400)
    job = api.trouver("/jobs", "job", name=nom)
    if not job:
        code, corps = _post_fichier_mesure(api, "/libraries", "blobmetadata", FICHIER,
                                           (Path(__file__).resolve().parent / "jobs" / FICHIER).read_bytes())
        if code not in (200, 201) or not corps:
            print(f"✘ POST /libraries → {code} {str(corps)[:200]}")
            return 1
        job = api.post(f"/projects/{modele['project_id']}/jobs", "job", {
            "name": nom,
            "description": "Preuve de la façade REST Iceberg (ADR 0029) : écrit et lit des tables Iceberg sans clé S3 ni PostgreSQL",
            "identity_id": identite,
            "timeout_seconds": max(600, args.attente + 600),
            "max_retries": 0,
            "libraries": [{"type": "file", "key": corps[0]["key"]}],
            "secrets": modele.get("secrets") or [],
            "options": {"type": "python", "file": FICHIER, "instance_type": "Standard_Development_D1_v1",
                        **({"env": env} if env else {})},
        })
        print(f"✔ job {nom} créé ({job['id']})")

    code, run = api.statut("POST", f"/jobs/{job['id']}/runs", "jobrun",
                           {"name": "preuve façade Iceberg", "infrastructure_id": infra["id"]})
    if code not in (200, 201) or not isinstance(run, dict) or not run.get("id"):
        print(f"✘ POST /jobs/{{id}}/runs → {code} {str(run)[:300]}")
        return 1
    t0, etat = time.monotonic(), "?"
    while time.monotonic() - t0 < args.delai:
        lu = api.get(f"/jobs/{job['id']}/runs/{run['id']}", "jobrun") or {}
        etat = str(lu.get("status") or lu.get("state") or "?").lower()
        if etat in FINAUX:
            break
        time.sleep(5)
    print(f"{'✔' if etat in ('complete', 'completed') else '✘'} run {run['id']} « {etat} » en {time.monotonic() - t0:.0f} s")
    print(f"   journaux : kubectl --context k3d-graal -n graal-run logs -l graal.systems/run-id={run['id']} --all-containers")

    entrepot = api.trouver("/datawarehouses", "datawarehouse", name="entrepot-energie")
    if entrepot and not args.sans_trino:
        c, r = api.statut("POST", f"/datawarehouses/{entrepot['id']}/queries", "query",
                          {"sql": "SELECT count(*) AS lignes, count(DISTINCT run_id) AS runs FROM preuve_facade", "limit": 1})
        print(f"{'✔' if c == 200 else '✘'} Trino lit la table écrite par le run : {c} {r.get('rows') if isinstance(r, dict) else str(r)[:200]}")
    return 0 if etat in ("complete", "completed") else 1


if __name__ == "__main__":
    raise SystemExit(main())
