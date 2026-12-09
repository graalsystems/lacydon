# SPDX-License-Identifier: Apache-2.0
"""Preuve du lot 0 du catalogue, volet moteurs : les moteurs lisent et écrivent le catalogue Iceberg
`graal` du locataire PAR LE NOM des tables, sans chemin S3 ni clé, par de VRAIS runs sur k3d.

1. l'identité du job de la démo reçoit `Catalog Contributor` sur le locataire (idempotent) ;
2. Spark natif (`spark`) écrit `graal.<schéma>.preuve_spark` (1 000 lignes) puis la relit par son nom ;
3. Trino la relit (`POST /datawarehouses/{id}/queries`, `SELECT count(*), sum(id) FROM preuve_spark`) ;
4. Dask la relit par son nom (`graal.read_table_dask`, workers du LocalCluster) ;
5. Flink la relit par son nom (`GRAAL_FLINK_CATALOG_SQL`, sonde runtime-images/flink/smoke/CatalogueGraal.java,
   jar compilé par `--flink-jar`).
Chaque job (nom `catalogue_<moteur>_sans_secret`, AUCUN secret du coffre : pas de clé S3 dans le run) est créé au premier passage puis réutilisé, dans le projet de la démo, sur
l'infrastructure `ce-cluster`. Rien d'autre n'est touché ; rien n'est écrit dans dev/.env.

Usage : uv run --project dev/seed python dev/seed/catalogue_moteurs.py --api http://localhost:8191 \
            [--flink-jar /chemin/catalogue-graal.jar] [--moteurs spark trino dask flink]
Prérequis : pile A (seed joué), Trino et la façade Iceberg branchés sur ce graal-api (dev/api-image.sh),
images dask/flink du lot importées (GRAAL_RUNTIME_IMAGE_DASK / _FLINK). Sous `dev/verrou.sh pile-a`.
"""

from __future__ import annotations

import argparse
import re
import subprocess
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

CATALOG_CONTRIBUTOR = "0000-0000-0000-0048"
FINAUX = {"complete", "completed", "failed", "error", "killed", "cancelled"}
ICI = Path(__file__).resolve().parent / "jobs" / "catalogue"
INSTANCE = "Standard_Development_D1_v1"
TABLE = "preuve_spark"


def journaux(run_id: str) -> str:
    """Les journaux de TOUS les conteneurs des pods du run (l'API ne les relit qu'en fin de run)."""
    out = subprocess.run(
        ["kubectl", "--context", "k3d-graal", "-n", "graal-run", "logs", "-l", f"graal.systems/run-id={run_id}",
         "--all-containers", "--tail", "-1", "--prefix"],
        capture_output=True, text=True, timeout=60, check=False)
    return out.stdout + out.stderr


def main() -> int:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--api", default="http://localhost:8191")
    p.add_argument("--tenant", default="energie-demo")
    p.add_argument("--delai", type=int, default=900)
    p.add_argument("--flink-jar", type=Path)
    p.add_argument("--moteurs", nargs="+", default=["spark", "trino", "dask", "flink"])
    args = p.parse_args()

    cfg = config.charger(args.api, args.tenant, None)
    ctx = construire(cfg, Options(), lambda _m: None)
    executer(ctx, "verifier", ETAPES)
    api = ctx.api_user
    jobs_du_projet = f"/projects/{ctx.ids.get('projet')}/jobs"
    modele = api.trouver(jobs_du_projet, "job", {"size": 200}, name=NOM_JOB)
    infra = api.trouver("/infrastructures", "infrastructure", name=NOM_INFRA)
    if not modele or not infra:
        print(f"✘ job {NOM_JOB} ou infrastructure {NOM_INFRA} absent — seed.py d'abord")
        return 1
    identite = modele["identity_id"]
    if affecter_si_permission_manquante(ctx, CATALOG_CONTRIBUTOR, "client", identite, "tenant", args.tenant, "/catalog/edit"):
        print(f"✔ Catalog Contributor posé pour l'identité {identite} sur {args.tenant}")

    def librairie(nom: str, contenu: bytes) -> dict:
        code, corps = _post_fichier_mesure(api, "/libraries", "blobmetadata", nom, contenu)
        assert code in (200, 201) and corps and corps[0].get("key"), (code, corps)
        return {"type": "file", "key": corps[0]["key"]}

    def job(moteur: str, corps: dict) -> dict:
        # Sans aucun secret du coffre : le run n'a AUCUNE clé S3, seulement le jeton de run du catalogue.
        nom = f"catalogue_{moteur}_sans_secret"
        existant = api.trouver(jobs_du_projet, "job", {"size": 200}, name=nom)
        if existant:  # même code d'un passage à l'autre ; supprimer un job balaie le cluster (lent)
            return existant
        return api.post(f"/projects/{modele['project_id']}/jobs", "job", corps | {
            "name": nom, "identity_id": identite, "timeout_seconds": args.delai, "max_retries": 0,
            "description": "Lot 0 du catalogue : le moteur lit le catalogue Iceberg graal par le nom (dev/seed/catalogue_moteurs.py)"})

    def lancer(moteur: str, j: dict, motif: str) -> tuple[bool, str]:
        code, run = api.statut("POST", f"/jobs/{j['id']}/runs", "jobrun",
                               {"name": f"catalogue {moteur}", "infrastructure_id": infra["id"]})
        if code not in (200, 201) or not isinstance(run, dict):
            return False, f"POST /runs → {code} {str(run)[:300]}"
        t0, etat, logs = time.monotonic(), "?", ""
        while time.monotonic() - t0 < args.delai:
            lu = api.get(f"/jobs/{j['id']}/runs/{run['id']}", "jobrun") or {}
            etat = str(lu.get("status") or "?").lower()
            logs = journaux(run["id"]) or logs
            if etat in FINAUX:
                break
            time.sleep(5)
        lignes = [l for l in logs.splitlines() if re.search(motif, l)]
        ok = etat in ("complete", "completed") and bool(lignes)
        print(f"{'✔' if ok else '✘'} {moteur} : run {run['id']} « {etat} » en {time.monotonic() - t0:.0f} s")
        for l in lignes:
            print(f"     {l}")
        if not ok:
            print("\n".join("     | " + l for l in logs.splitlines()[-60:]))
        catalogue = [l for l in logs.splitlines() if "Catalogue Iceberg" in l]
        for l in catalogue[:3]:
            print(f"     {l}")
        return ok, "\n".join(lignes)

    bilan = {}
    if "spark" in args.moteurs:
        j = job("spark", {"parameters": [TABLE], "libraries": [], "options": {
            "type": "spark", "instance_type": INSTANCE,
            "main_library": librairie("preuve_spark.py", (ICI / "preuve_spark.py").read_bytes())}})
        bilan["spark"] = lancer("spark", j, r"GRAAL_SPARK_")[0]
    if "trino" in args.moteurs:
        entrepot = api.trouver("/datawarehouses", "datawarehouse", name="entrepot-energie")
        if not entrepot:
            print("✘ trino : entrepôt entrepot-energie absent (dev/seed/entrepot.py)")
            bilan["trino"] = False
        else:
            c, r = api.statut("POST", f"/datawarehouses/{entrepot['id']}/queries", "query",
                              {"sql": f"SELECT count(*) AS lignes, sum(id) AS somme FROM {TABLE}", "limit": 1})
            lignes = r.get("rows") if isinstance(r, dict) else None
            bilan["trino"] = c == 200 and bool(lignes) and list(lignes[0].values() if isinstance(lignes[0], dict) else lignes[0]) == [1000, sum(range(1000))]
            print(f"{'✔' if bilan['trino'] else '✘'} trino : {c} {lignes if lignes is not None else str(r)[:300]}")
    if "dask" in args.moteurs:
        j = job("dask", {"parameters": [TABLE], "libraries": [
            librairie("preuve_dask.py", (ICI / "preuve_dask.py").read_bytes())], "options": {
            "type": "dask", "instance_type": INSTANCE, "module_name": "preuve_dask", "function_name": "run"}})
        bilan["dask"] = lancer("dask", j, r"GRAAL_DASK_|GRAAL_RUN_RESULTS")[0]
    if "flink" in args.moteurs:
        if not args.flink_jar or not args.flink_jar.is_file():
            print("✘ flink : --flink-jar absent (compiler runtime-images/flink/smoke/CatalogueGraal.java)")
            bilan["flink"] = False
        else:
            j = job("flink", {"parameters": [TABLE], "libraries": [], "options": {
                "type": "flink", "instance_type": INSTANCE, "main_class_name": "CatalogueGraal",
                "main_library": librairie("catalogue-graal.jar", args.flink_jar.read_bytes())}})
            bilan["flink"] = lancer("flink", j, r"GRAAL_FLINK_")[0]
    print("BILAN " + " ".join(f"{k}={'ok' if v else 'ECHEC'}" for k, v in bilan.items()))
    return 0 if bilan and all(bilan.values()) else 1


if __name__ == "__main__":
    raise SystemExit(main())
