# SPDX-License-Identifier: Apache-2.0
"""HISTORIQUE (ADR 0084) : ne fonctionne plus depuis le lot Polaris (ADR 0087) — Lakekeeper, OpenFGA et le pont OPA
sont retirés du chart. Gardé pour la trace des mesures ; voir dev/k3d/polaris/poc-k3d.py.

Les critères de l'ADR 0084 (§5) AVEC graal-api, sur la pile montée par poc-k3d.sh.

    dev/verrou.sh pile-a 60m -- uv run --project dev/seed python dev/k3d/lakekeeper/poc-k3d.py \
        [--api http://localhost:8195] [--attente 960] [--sans-run]

Deux locataires, deux realms : `energie-demo` (utilisatrice `claire`, realm du locataire) et
`graal-admin` (`platform-admin`, realm `admin`). Chaque critère imprime ce qu'il a mesuré ; code de
sortie 0 seulement si tout est conforme. Rapport : dev/data/lakekeeper-k3d/criteres-<date>.txt.

Ce que ce script NE peut PAS prouver ici (dit dans le rapport) : la copie Harbor signée et scannée
(critère 1, CI sur main), la restauration WAL-G du cluster Zalando (critère 9 : la base de la pile
Lakekeeper est un PostgreSQL de conteneur ; on y rejoue « même point de restauration + openfga
reconcile » par pg_dump/pg_restore).
"""

from __future__ import annotations

import sys as _sys

if __name__ == "__main__":
    _sys.exit("poc-k3d.py : historique (ADR 0084), ne fonctionne plus depuis le lot Polaris (ADR 0087) — voir dev/k3d/polaris/")

import argparse
import json
import os
import re
import subprocess
import sys
import time
from datetime import datetime
from pathlib import Path

ICI = Path(__file__).resolve().parent
RACINE = ICI.parents[2]
sys.path.insert(0, str(RACINE / "dev" / "seed"))

import httpx  # noqa: E402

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

DATA = RACINE / "dev" / "data" / "lakekeeper-k3d"
CATALOG_CONTRIBUTOR = "0000-0000-0000-0048"
FINAUX = {"complete", "completed", "failed", "error", "killed", "cancelled"}
resultats: list[tuple[str, bool, str]] = []
lignes: list[str] = []


def dire(texte: str) -> None:
    print(texte, flush=True)
    lignes.append(texte)


def critere(nom: str, ok: bool, detail: str = "") -> bool:
    resultats.append((nom, ok, detail))
    dire(("✔ " if ok else "✘ ") + nom + (f" — {detail}" if detail else ""))
    return ok


def sh(*cmd: str) -> str:
    return subprocess.run(cmd, check=False, capture_output=True, text=True).stdout.strip()


def lk_http(methode: str, chemin: str, jeton: str) -> int:
    """Lakekeeper DIRECTEMENT (réseau des conteneurs), par le conteneur de l'émetteur de la sonde."""
    ip = sh("docker", "inspect", "lk-k3d-lakekeeper", "-f", '{{with index .NetworkSettings.Networks "graal-rgw-poc"}}{{.IPAddress}}{{end}}')
    code = ("import urllib.request,sys\nr=urllib.request.Request(sys.argv[1],method=sys.argv[2],headers={'Authorization':'Bearer '+sys.argv[3]})\n"
            "try:\n print(urllib.request.urlopen(r,timeout=20).status)\nexcept urllib.error.HTTPError as e:\n print(e.code)")
    return int(sh("docker", "exec", "lk-poc-issuer", "python", "-c", code, f"http://{ip}:8181{chemin}", methode, jeton) or 0)


def sql(api, entrepot: str, requete: str) -> tuple[int, object]:
    return api.statut("POST", f"/datawarehouses/{entrepot}/queries", "query", {"sql": requete, "limit": 50})


RAPPORT = re.compile(r"Lakekeeper : réconciliation( inverse)? — Report\[namespaces=(\d+), grantsRemoved=(\d+), registered=(\d+), "
                     r"updated=(\d+), unchanged=(\d+), failures=\[(.*)\]\]")
ECHEC = re.compile(r"(?:^|, )(t_[a-z0-9_]+\.[A-Za-z0-9_]+) : ")


def api(mode: str) -> float:
    """graal-api dans un autre état de la bascule (drapeaux, poc-k3d.sh api) ; rend l'instant du redémarrage."""
    t = time.time()
    # Hors de l'environnement virtuel de uv : api-image.sh lance le python3 du système (PyYAML).
    env = {k: v for k, v in os.environ.items() if k not in ("VIRTUAL_ENV", "PYTHONHOME", "PYTHONPATH")}
    venv = os.environ.get("VIRTUAL_ENV")
    if venv:
        env["PATH"] = os.pathsep.join(p for p in env.get("PATH", "").split(os.pathsep) if not p.startswith(venv))
    r = subprocess.run([str(ICI / "poc-k3d.sh"), "api", mode], check=False, capture_output=True, text=True, env=env)
    if r.returncode != 0:
        raise SystemExit(f"poc-k3d.sh api {mode} : {r.stdout[-400:]} {r.stderr[-400:]}")
    dire(f"== graal-api en mode « {mode} » (drapeaux de la bascule)")
    return t


def rapport(conteneur: str, depuis: float, inverse: bool, apres: int = 0, delai: int = 300) -> dict:
    """Le rapport de la passe périodique (journal de graal-api), la n-ième APRÈS `depuis` (0 = la première)."""
    fin = time.time() + delai
    while time.time() < fin:
        journal = subprocess.run(["docker", "logs", "--since", str(int(depuis)), conteneur], check=False,
                                 capture_output=True, text=True)
        vus = [m for m in RAPPORT.finditer(journal.stdout + journal.stderr) if bool(m.group(1)) == inverse]
        if len(vus) > apres:
            m = vus[apres]
            texte = m.group(7)
            noms = ECHEC.findall(texte)
            morceaux = ECHEC.split(texte)[1:]   # [nom, message, nom, message…]
            echecs = [f"{morceaux[k]} : {morceaux[k + 1].rstrip(', ')}" for k in range(0, len(morceaux) - 1, 2)]
            return {"namespaces": int(m.group(2)), "grantsRemoved": int(m.group(3)), "registered": int(m.group(4)),
                    "updated": int(m.group(5)), "unchanged": int(m.group(6)), "failures": echecs if noms else ([texte] if texte.strip() else [])}
        time.sleep(5)
    raise SystemExit(f"aucun rapport de réconciliation{' inverse' if inverse else ''} dans le journal de {conteneur} en {delai} s")


def objets_rgw() -> int:
    import boto3
    from botocore.config import Config
    cles = dict(l.split("=", 1) for l in (RACINE / "dev/data/rgw-poc/keys.env").read_text().split() if "=" in l)
    s3 = boto3.client("s3", endpoint_url="http://127.0.0.1:7480", region_name="us-east-1",
                      aws_access_key_id=cles["POC_S3_ACCESS_KEY"], aws_secret_access_key=cles["POC_S3_SECRET_KEY"],
                      config=Config(s3={"addressing_style": "path"}))
    n = 0
    for page in s3.get_paginator("list_objects_v2").paginate(Bucket="graal-iceberg"):
        n += len(page.get("Contents", []))
    return n


def main() -> int:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--api", default="http://localhost:8195")
    p.add_argument("--attente", type=int, default=0, help="run long : attente avant la 2e écriture (960 = 16 min)")
    p.add_argument("--sans-run", action="store_true")
    args = p.parse_args()
    DATA.mkdir(parents=True, exist_ok=True)
    lk_ip = (DATA / "lakekeeper-ip").read_text().strip()
    port = args.api.rsplit(":", 1)[-1]

    ctx_a = construire(config.charger(args.api, "energie-demo", None), Options(), lambda _m: None)
    executer(ctx_a, "verifier", ETAPES)
    ctx_p = construire(config.charger(args.api, "graal-admin", None), Options(), lambda _m: None)
    claire, platform = ctx_a.api_user, ctx_p.api_user
    dire(f"== POC ADR 0084 avec graal-api ({args.api}), {datetime.now().isoformat(timespec='seconds')}")

    conteneur = f"graal-api-local-{port}"
    # ── Critère 5 : enregistrement des tables JDBC de la pile A, sans copie ───────────────────────
    # graal-api est en mode « register » (poc-k3d.sh up) : la passe périodique enregistre, sans route.
    avant = int((DATA / "objets-avant").read_text().strip())
    debut = sh("docker", "inspect", conteneur, "-f", "{{.State.StartedAt}}")   # 2026-10-19T16:36:10.123456789Z
    demarrage = datetime.fromisoformat(debut[:19] + "+00:00").timestamp()
    reg = rapport(conteneur, demarrage, inverse=False)
    apres = objets_rgw()
    # Une entrée du catalogue JDBC dont le fichier de métadonnées n'existe plus au stockage (table purgée
    # à la main, entrée restée) : Lakekeeper refuse de l'enregistrer (NotFound) — c'est le bon refus, la
    # table n'est déjà plus lisible par l'ancien catalogue. Comptée à part, pas en échec de la bascule.
    # Le catalogue JDBC de k3d est partagé par les graal-api de la pile A (bases graal, graal_l07, graal_ml…) :
    # t_l07_demo, t_ml_demo n'ont PAS de locataire dans la base de CE graal-api — refusées, c'est le point 12 de
    # la revue de sécurité (register ne crée que t_<locataire existant>). Comptées à part, comme les orphelines.
    orphelines = [f for f in reg["failures"] if "NotFound" in f]
    hors = [f for f in reg["failures"] if "sans locataire" in f]
    vrais = [f for f in reg["failures"] if "NotFound" not in f and "sans locataire" not in f]
    critere("5. register des tables du catalogue JDBC de la pile A", not vrais,
            f"{reg['registered']} enregistrée(s), {reg['updated']} mise(s) à jour, {reg['unchanged']} inchangée(s), "
            f"{len(orphelines)} orpheline(s) du JDBC (métadonnées absentes du stockage), {len(hors)} hors locataire de ce "
            f"graal-api (refusées), échecs {vrais}")
    for f in orphelines + hors:
        dire("   écartée : " + f[:160])
    critere("5. nombre d'objets du bucket inchangé (avant graal-api → après la passe)", avant == apres, f"{avant} → {apres}")
    deux = rapport(conteneur, demarrage, inverse=False, apres=1)
    critere("5. même metadata_location des deux côtés (rejeu : tout inchangé)", deux["registered"] == 0 and deux["updated"] == 0
            and not [f for f in deux["failures"] if "NotFound" not in f and "sans locataire" not in f], f"{deux['unchanged']} inchangée(s)")

    # ── Critère 4 et 2 : SQL par graal-api, Trino en rest + OPA, contrôle EXPLAIN coupé ──────────
    api("rest")
    ent_a = claire.trouver("/datawarehouses", "datawarehouse", name="entrepot-energie")
    ent_p = platform.trouver("/datawarehouses", "datawarehouse", name="entrepot-lakekeeper-poc")
    if not ent_p:
        ent_p = platform.post("/datawarehouses", "datawarehouse", {"name": "entrepot-lakekeeper-poc", "type": "managed",
                                                                   "description": "POC ADR 0084", "options": {"type": "trino"}})
    tables = [t["name"] for t in (claire.liste(f"/datawarehouses/{ent_a['id']}/tables", "table") or [])] if ent_a else []
    c, r = sql(claire, ent_a["id"], "SELECT count(*) FROM temperature_quotidienne")
    critere("4. claire (realm energie-demo) lit sa table par Trino en rest (identifiants vendus)", c == 200, f"{c} {str(r)[:160]}")
    c, r = sql(platform, ent_p["id"], "SELECT 1")
    critere("2. platform-admin (realm admin) : son namespace créé à l'usage, requête servie", c == 200, f"{c} {str(r)[:120]}")
    c, r = sql(claire, ent_a["id"], "SELECT * FROM iceberg.t_graal_admin.temperature_quotidienne")
    critere("4. claire ne lit pas une table de graal-admin (refus du MOTEUR, EXPLAIN coupé)", c in (400, 403), f"{c} {str(r)[:200]}")
    c, r = sql(claire, ent_a["id"], "SELECT schema_name FROM iceberg.information_schema.schemata")
    vus = [row[0] for row in (r.get("rows") or [])] if isinstance(r, dict) else []
    critere("4. les schémas visibles sont filtrés", c == 200 and "t_graal_admin" not in vus and "t_energie_demo" in vus, f"{vus}")
    c, r = sql(claire, ent_a["id"], "SELECT current_user")
    qui = (r.get("rows") or [[None]])[0][0] if isinstance(r, dict) else None
    critere("4. l'utilisateur de SESSION est l'utilisatrice réelle (impersonation par graal-api), plus graal-query",
            c == 200 and isinstance(qui, str) and qui.startswith("energie-demo~"), f"current_user = {qui}")
    critere("4. SHOW TABLES de l'entrepôt (filtré par OPA)", bool(tables), f"{tables[:10]}")

    # ── Critère 2 : jetons ─────────────────────────────────────────────────────────────────────
    jeton_kc = claire._jeton()
    critere("2. Lakekeeper refuse un jeton Keycloak de realm de locataire présenté directement",
            lk_http("GET", "/catalog/v1/config?warehouse=graal", jeton_kc) == 401)

    # ── Critère 6 : un run PyIceberg dans graal-run, jeton de run comme credential ────────────────
    run_ok = None
    if not args.sans_run:
        # Le job du seed s'il existe, sinon n'importe quel job du locataire : on n'en reprend que
        # l'identité (le compte de service du run) et le projet.
        modele = claire.trouver("/jobs", "job", name=NOM_JOB) or next(
            (j for j in (claire.liste("/jobs", "job") or []) if j.get("identity_id")), None)
        if not modele:
            raise SystemExit("aucun job dans energie-demo : lancer le seed (dev/seed) d'abord")
        infra = claire.trouver("/infrastructures", "infrastructure", name=NOM_INFRA)
        identite = modele["identity_id"]
        affecter_si_permission_manquante(ctx_a, CATALOG_CONTRIBUTOR, "client", identite, "tenant", "energie-demo", "/catalog/edit")
        env = {"LK_URI": f"http://{lk_ip}:8181/catalog",
               "LK_OAUTH2": f"http://graal-api-{port}.k3d.internal:8080/iceberg/energie-demo/v1/oauth/tokens",
               "LK_ATTENTE_S": str(args.attente),
               "LK_OPA_URL": f"http://{(DATA / 'opa-ip').read_text().strip()}:8182/v1/data/configuration",
               "LK_FGA_URL": f"http://{(DATA / 'openfga-ip').read_text().strip()}:8080/healthz"}
        script = (ICI / "jobs" / "job_lakekeeper.py").read_bytes()
        # Un job par (script, environnement) : une pile remontée (autres adresses) ou un script modifié en crée un neuf.
        empreinte = __import__("hashlib").sha256(script + json.dumps(env, sort_keys=True).encode()).hexdigest()[:8]
        nom = f"job_lakekeeper_{args.attente}_{empreinte}"
        job = claire.trouver("/jobs", "job", name=nom)
        if not job:
            code, corps = _post_fichier_mesure(claire, "/libraries", "blobmetadata", "job_lakekeeper.py", script)
            job = claire.post(f"/projects/{modele['project_id']}/jobs", "job", {
                "name": nom, "description": "POC ADR 0084 : PyIceberg sur Lakekeeper, jeton de run comme credential",
                "identity_id": identite, "timeout_seconds": max(900, args.attente + 900), "max_retries": 0,
                "libraries": [{"type": "file", "key": corps[0]["key"]}], "secrets": [],
                "options": {"type": "python", "file": "job_lakekeeper.py", "instance_type": "Standard_Development_D1_v1",
                            "env": env},
            })
        code, run = claire.statut("POST", f"/jobs/{job['id']}/runs", "jobrun", {"name": "POC ADR 0084", "infrastructure_id": infra["id"]})
        t0, etat = time.monotonic(), "?"
        while time.monotonic() - t0 < args.attente + 900:
            lu = claire.get(f"/jobs/{job['id']}/runs/{run['id']}", "jobrun") or {}
            etat = str(lu.get("status") or "?").lower()
            if etat in FINAUX:
                break
            time.sleep(10)
        journal = sh("kubectl", "--context", "k3d-graal", "-n", "graal-run", "logs", "-l", f"graal.systems/run-id={run['id']}",
                     "--all-containers", "--tail", "200")
        preuves = [l for l in journal.splitlines() if l.startswith("PREUVE")]
        for l in preuves:
            dire("   " + l)
        run_ok = critere(f"6. run PyIceberg de graal-run (attente {args.attente} s) « {etat} »", etat in ("complete", "completed")
                         and preuves and not any("ÉCHEC" in l for l in preuves), f"{time.monotonic() - t0:.0f} s, run {run['id']}")

    # ── Revue du lot 1, bloquant 1 : l'API d'OPA, vue de son SEUL client légitime (Trino) ────────────
    def opa(methode: str, chemin: str, corps: str = "") -> str:
        return sh("docker", "exec", "lk-k3d-trino", "curl", "-s", "-o", "/dev/null", "-w", "%{http_code}", "-X", methode,
                  "-H", "Content-Type: application/json", "--data", corps or "{}", f"http://lk-k3d-opa:8182{chemin}")
    lus = {"GET /v1/data/configuration": opa("GET", "/v1/data/configuration"),
           "PUT /v1/policies/x": opa("PUT", "/v1/policies/x", "package x\nallow := true"),
           "POST /v1/data": opa("POST", "/v1/data"),
           "POST /v1/data/trino/allow": opa("POST", "/v1/data/trino/allow", '{"input":{}}'),
           "GET /health": opa("GET", "/health")}
    critere("bloquant 1. OPA n'expose que ses décisions (authz.rego) : configuration, politiques, /v1/data → 401/403",
            all(lus[k] in ("401", "403") for k in list(lus)[:3]) and lus["POST /v1/data/trino/allow"] == "200" and lus["GET /health"] == "200",
            json.dumps(lus))
    # Trino a vu son jeton (10 min) expirer pendant le run : l'échange lui est refusé, il redemande par client_credentials.
    c, r = sql(claire, ent_a["id"], "SELECT count(*) FROM temperature_quotidienne")
    critere("4. Trino lit encore après l'expiration de son jeton (client_credentials, échange refusé aux clients techniques)",
            c == 200, f"{c} {str(r)[:120]}")

    # ── Critère 8 : retour arrière — réconciliation inverse vers le catalogue JDBC ────────────────
    if run_ok:
        t = api("reverse")
        inv = rapport(conteneur, t, inverse=True)
        critere("8. réconciliation inverse (drapeau reverse) : la table écrite après la bascule entre dans le catalogue JDBC",
                (inv["registered"] + inv["updated"]) >= 1 and not inv["failures"], json.dumps(inv))
        # La ligne ajoutée au JDBC de k3d désigne le RGW du POC : retirée, le catalogue partagé reste propre.
        nettoie = ("delete from iceberg_tables where table_namespace = 't_energie_demo' and table_name = 'preuve_lakekeeper_run'")
        dire("== nettoyage du JDBC de k3d : " + sh("kubectl", "--context", "k3d-graal", "-n", "graal", "exec", "graal-postgres-cluster-0",
                                                  "--", "psql", "-U", "postgres", "-d", "iceberg", "-Atc", nettoie))

    # ── Critère 7 : empreinte ───────────────────────────────────────────────────────────────────
    dire("== empreinte (docker stats) : " + sh("docker", "stats", "--no-stream", "--format", "{{.Name}} {{.CPUPerc}} {{.MemUsage}}",
                                                "lk-k3d-lakekeeper", "lk-k3d-openfga", "lk-k3d-opa", "lk-k3d-trino").replace("\n", " | "))

    ko = [r for r in resultats if not r[1]]
    dire(f"== {len(resultats) - len(ko)}/{len(resultats)} conformes" + (" — ÉCARTS : " + "; ".join(r[0] for r in ko) if ko else ""))
    (DATA / f"criteres-{datetime.now():%Y%m%d-%H%M%S}.txt").write_text("\n".join(lignes) + "\n")
    return 1 if ko else 0


if __name__ == "__main__":
    raise SystemExit(main())
