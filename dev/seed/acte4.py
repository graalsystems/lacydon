# SPDX-License-Identifier: Apache-2.0
"""L'acte 4 de la démonstration, joué pour de vrai : `claire` lance `job_conso_temp` et on attend son
état final. Code de sortie 0 seulement si le run finit `complete`.

Pourquoi ce contrôle existe (2026-09-28) : le run R1 du smoke fait tourner un job de SMOKE, pas le
job de la démo. Le jour où le job de démo est passé par le coffre (dette 28), il sortait en
`AWS Error ACCESS_DENIED` pendant que le preflight restait VERT — quatre défauts empilés sur le
chemin `pull-secrets-and-files`, qu'aucun contrôle ne regardait.

Usage : uv run --project dev/seed python dev/seed/acte4.py [--api URL] [--tenant ID] [--delai S]
Le run créé est conservé : c'est lui que montre l'écran des runs.
"""

from __future__ import annotations

import argparse
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from graal_seed import config  # noqa: E402
from graal_seed.etapes import ETAPES, NOM_INFRA, Options, construire, executer  # noqa: E402

FINAUX = {"complete", "completed", "failed", "error", "killed", "cancelled"}


def main() -> int:
    p = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter
    )
    p.add_argument("--api", default="http://localhost:8080")
    p.add_argument("--tenant", default="energie-demo")
    p.add_argument(
        "--delai", type=int, default=300, help="attente maximale du run, en secondes (défaut 300)"
    )
    args = p.parse_args()

    cfg = config.charger(args.api, args.tenant, None)
    ctx = construire(cfg, Options(), lambda _m: None)
    # --check remplit ctx.ids (projet, job…) sans rien créer.
    executer(ctx, "verifier", ETAPES)
    job = ctx.api_user.trouver("/jobs", "job", name="job_conso_temp")
    infra = ctx.api_user.trouver("/infrastructures", "infrastructure", name=NOM_INFRA)
    if not job or not infra:
        print(
            f"✘ acte 4 : job ({bool(job)}) ou infrastructure {NOM_INFRA} ({bool(infra)}) absent — seed.py d'abord"
        )
        return 1
    code, run = ctx.api_user.statut(
        "POST",
        f"/jobs/{job['id']}/runs",
        "jobrun",
        {
            "name": "preflight acte 4",
            "description": "run du preflight",
            "infrastructure_id": infra["id"],
        },
    )
    if code not in (200, 201) or not isinstance(run, dict) or not run.get("id"):
        print(f"✘ acte 4 : POST /jobs/{{id}}/runs → {code} {str(run)[:200]}")
        return 1
    t0 = time.monotonic()
    etat = "?"
    while time.monotonic() - t0 < args.delai:
        lu = ctx.api_user.get(f"/jobs/{job['id']}/runs/{run['id']}", "jobrun") or {}
        etat = str(lu.get("status") or lu.get("state") or "?").lower()
        if etat in FINAUX:
            break
        time.sleep(5)
    duree = time.monotonic() - t0
    # Le run écrit sous curated/ : on le constate (preuve que le job a produit), puis on PURGE — la
    # démonstration doit partir d'un curated/ vide (EtapeDonnees), et ce contrôle tourne à T-15.
    ecrits = [o for o in ctx.stockage.lister(ctx.cfg.bucket, "curated/") if o.cle.endswith(".parquet")]
    purges = ctx.stockage.supprimer_prefixe(ctx.cfg.bucket, "curated/")
    if etat in ("complete", "completed") and ecrits:
        print(
            f"✔ acte 4 : run {run['id']} « {etat} » en {duree:.0f} s (claire, job_conso_temp, {NOM_INFRA}), "
            f"{len(ecrits)} Parquet sous curated/ — purgé ({purges} objet(s)), la démo repart de vide"
        )
        return 0
    if etat in ("complete", "completed"):
        print(f"✘ acte 4 : run {run['id']} « {etat} » mais AUCUN Parquet sous curated/ — le job n'a rien écrit")
        return 1
    print(
        f"✘ acte 4 : run {run['id']} « {etat} » après {duree:.0f} s — "
        f"kubectl --context k3d-graal -n graal-run logs <pod> --all-containers"
    )
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
