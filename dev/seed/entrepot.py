# SPDX-License-Identifier: Apache-2.0
"""L'entrepôt SQL de la démonstration (ADR 0020) : un entrepôt `trino` du locataire, et UNE table
Iceberg chargée depuis les Parquet de dev/data — puis la preuve, par l'API, qu'une requête la lit.

Ce que fait le script, dans l'ordre, idempotent :
  1. `claire` crée (ou retrouve) l'entrepôt `entrepot-energie`, de type `trino` : graal-api crée
     le schéma `iceberg.t_<locataire>` dans le Trino de la PLATEFORME (dev/k3d/platform/up.sh) ;
  2. la table `iceberg.t_energie_demo.temperature_quotidienne` est créée et remplie depuis
     dev/data/temperature-quotidienne-regionale/*/data.parquet, si elle est vide. Écrite par
     Trino lui-même (`CREATE TABLE`, `INSERT … VALUES` par lots), sous le principal `graal-api`
     (clé TRINO_JWT_KEY de dev/.env), par un port-forward éphémère vers le Service du chart :
     c'est un geste d'ADMINISTRATION du poste, pas une fonction de l'API, qui est en lecture seule ;
  3. `POST /datawarehouses/{id}/queries` avec `SELECT count(*) …` par le jeton de `claire` :
     code de sortie 0 seulement si des lignes reviennent.

Usage : uv run --project dev/seed --with pyarrow python dev/seed/entrepot.py [--api URL] [--tenant ID]
Prérequis : pile A (dev/api-image.sh avec le Trino k3d branché), seed.py passé.
"""

from __future__ import annotations

import argparse
import base64
import glob
import hashlib
import hmac
import json
import socket
import ssl
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from graal_seed import config  # noqa: E402
from graal_seed.etapes import ETAPES, Options, construire, executer  # noqa: E402

NOM_ENTREPOT = "entrepot-energie"
TABLE = "temperature_quotidienne"
CONTEXTE = "k3d-graal"
LOT = 1000


def b64u(b: bytes) -> str:
    return base64.urlsafe_b64encode(b).rstrip(b"=").decode()


def jeton_trino(cle_b64: str) -> str:
    """HS256, sujet graal-api : le seul principal que le Trino de la plateforme authentifie."""
    cle = base64.b64decode(cle_b64)
    maintenant = int(time.time())
    entete = b64u(json.dumps({"alg": "HS256", "typ": "JWT"}).encode())
    charge = b64u(json.dumps({"sub": "graal-api", "iss": "graal-api", "aud": "trino",
                              "iat": maintenant, "exp": maintenant + 300}).encode())
    signature = b64u(hmac.new(cle, f"{entete}.{charge}".encode(), hashlib.sha256).digest())
    return f"{entete}.{charge}.{signature}"


class Trino:
    """Un client REST minimal (v1/statement) sur un port-forward éphémère, TLS vérifié par l'autorité du chart."""

    def __init__(self, cle: str) -> None:
        self.cle = cle
        with socket.socket() as s:
            s.bind(("127.0.0.1", 0))
            self.port = s.getsockname()[1]
        ca = subprocess.run(
            ["kubectl", "--context", CONTEXTE, "-n", "graal", "get", "secret", "graal-trino-tls",
             "-o", "jsonpath={.data.ca\\.crt}"], check=True, capture_output=True, text=True).stdout
        self.ca = tempfile.NamedTemporaryFile("wb", suffix=".crt", delete=False)
        self.ca.write(base64.b64decode(ca))
        self.ca.close()
        self.ssl = ssl.create_default_context(cafile=self.ca.name)
        # Le certificat porte le nom du Service, pas 127.0.0.1 : la chaîne est vérifiée, le nom non
        # (graal-api, lui, vérifie les deux).
        self.ssl.check_hostname = False
        self.pf = subprocess.Popen(
            ["kubectl", "--context", CONTEXTE, "-n", "graal", "port-forward", "svc/graal-trino",
             f"{self.port}:8443"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        for _ in range(50):
            try:
                with socket.create_connection(("127.0.0.1", self.port), timeout=0.2):
                    return
            except OSError:
                time.sleep(0.2)
        raise SystemExit("✘ port-forward vers svc/graal-trino impossible (dev/k3d/platform/up.sh ?)")

    def fermer(self) -> None:
        self.pf.terminate()
        Path(self.ca.name).unlink(missing_ok=True)

    def sql(self, requete: str) -> list[list]:
        entetes = {"X-Trino-User": "graal-api", "Authorization": "Bearer " + jeton_trino(self.cle),
                   "X-Trino-Source": "dev-seed-entrepot"}
        req = urllib.request.Request(f"https://127.0.0.1:{self.port}/v1/statement",
                                     data=requete.encode(), headers=entetes, method="POST")
        r = json.load(urllib.request.urlopen(req, timeout=60, context=self.ssl))
        lignes: list[list] = []
        while True:
            lignes += r.get("data") or []
            if "error" in r:
                raise RuntimeError(r["error"].get("message", "erreur Trino"))
            suivant = r.get("nextUri")
            if not suivant:
                return lignes
            suivant = suivant.replace(suivant.split("/v1/")[0], f"https://127.0.0.1:{self.port}")
            r = json.load(urllib.request.urlopen(urllib.request.Request(suivant, headers=entetes),
                                                 timeout=120, context=self.ssl))


def litteral(v) -> str:
    if v is None:
        return "NULL"
    if isinstance(v, (int, float)):
        return repr(float(v)) if isinstance(v, float) else str(v)
    if hasattr(v, "isoformat"):
        return f"DATE '{v.isoformat()}'"
    return "'" + str(v).replace("'", "''") + "'"


def charger_table(trino: Trino, schema: str) -> int:
    import pyarrow.parquet as pq

    cible = f'iceberg."{schema}".{TABLE}'
    trino.sql(f"""CREATE TABLE IF NOT EXISTS {cible} (
        id varchar, date date, code_insee_region bigint, region varchar,
        tmin double, tmax double, tmoy double)""")
    deja = trino.sql(f"SELECT count(*) FROM {cible}")[0][0]
    if deja:
        return deja
    fichiers = sorted(glob.glob(str(config.DATA_DIR / "temperature-quotidienne-regionale" / "*" / "data.parquet")))
    if not fichiers:
        raise SystemExit("✘ aucun Parquet sous dev/data/temperature-quotidienne-regionale (dev/demo-data/fetch.py)")
    colonnes = ["id", "date", "code_insee_region", "region", "tmin", "tmax", "tmoy"]
    total = 0
    for f in fichiers:
        lignes = pq.read_table(f, columns=colonnes).to_pylist()
        for i in range(0, len(lignes), LOT):
            valeurs = ",".join("(" + ",".join(litteral(l[c]) for c in colonnes) + ")" for l in lignes[i:i + LOT])
            trino.sql(f"INSERT INTO {cible} VALUES {valeurs}")
            total += len(lignes[i:i + LOT])
    return total


def main() -> int:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--api", default="http://localhost:8080")
    p.add_argument("--tenant", default="energie-demo")
    args = p.parse_args()

    cfg = config.charger(args.api, args.tenant, None)
    ctx = construire(cfg, Options(), lambda _m: None)
    executer(ctx, "verifier", ETAPES)
    api = ctx.api_user

    entrepot = api.trouver("/datawarehouses", "datawarehouse", name=NOM_ENTREPOT)
    if not entrepot:
        entrepot = api.post("/datawarehouses", "datawarehouse", {
            "name": NOM_ENTREPOT,
            "description": "Entrepôt SQL de la démonstration : un schéma du Trino de la plateforme (ADR 0020)",
            "type": "managed",
            "options": {"type": "trino"},
        })
        print(f"✔ entrepôt {NOM_ENTREPOT} créé ({entrepot['id']}, version {entrepot.get('version')})")
    else:
        print(f"✔ entrepôt {NOM_ENTREPOT} présent ({entrepot['id']})")
    schema = (entrepot.get("metadata") or {}).get("schema") or "t_" + args.tenant.replace("-", "_")

    cle = config.env_get("TRINO_JWT_KEY")
    if not cle:
        print("✘ TRINO_JWT_KEY absent de dev/.env (dev/k3d/platform/up.sh le pose)")
        return 1
    trino = Trino(cle)
    try:
        n = charger_table(trino, schema)
    finally:
        trino.fermer()
    print(f"✔ table iceberg.{schema}.{TABLE} : {n} lignes")

    code, resultat = api.statut("POST", f"/datawarehouses/{entrepot['id']}/queries", "query", {
        "sql": f"SELECT region, count(*) AS jours, round(avg(tmoy), 2) AS tmoy FROM {TABLE} GROUP BY region ORDER BY region",
        "limit": 20,
    })
    if code != 200 or not isinstance(resultat, dict) or not resultat.get("rows"):
        print(f"✘ POST /datawarehouses/{{id}}/queries → {code} {str(resultat)[:300]}")
        return 1
    print(f"✔ requête par l'API : {len(resultat['rows'])} lignes en {resultat.get('elapsed_ms')} ms, "
          f"colonnes {[c['name'] for c in resultat['columns']]}, première : {resultat['rows'][0]}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
