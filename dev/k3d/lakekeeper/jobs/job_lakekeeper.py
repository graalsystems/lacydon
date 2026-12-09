# SPDX-License-Identifier: Apache-2.0
"""Critère 6 de l'ADR 0084, exécuté DANS un run de `graal-run` : PyIceberg sur Lakekeeper, le jeton de
run comme `credential` OAuth2.

Le run lit `/workspace/secrets/iceberg.json` (pull-secrets-and-files) : il n'en prend que le JETON DE
RUN. L'adresse de Lakekeeper et celle de l'endpoint de jeton de graal-api viennent de l'environnement
du job (LK_URI, LK_OAUTH2) — c'est le bloc `catalog` de `POST /iceberg/<t>/run-token` en mode rest,
que les gabarits liront quand ils basculeront. PyIceberg obtient d'abord un JWT Lakekeeper de 10 min
contre le jeton de run (client_credentials), puis reçoit des identifiants S3 VENDUS par table.

LK_ATTENTE_S (> 600) : le run attend ce délai puis écrit encore — le jeton de 10 min a expiré entre-temps,
PyIceberg doit le renouveler seul (critère : « y compris après 15 min »).
Sortie : une ligne `PREUVE …` par contrôle ; code de sortie 0 seulement si tout passe.
"""

from __future__ import annotations

import json
import os
import sys
import time
from datetime import datetime, timezone

import pyarrow as pa
from pyiceberg.catalog.rest import RestCatalog

cfg = json.load(open("/workspace/secrets/iceberg.json"))
ns = cfg["namespace"]
run_id = os.environ.get("GRAAL_RUN_ID", "inconnu")
attente = int(os.environ.get("LK_ATTENTE_S", "0"))
echecs = 0


def preuve(ok: bool, quoi: str) -> None:
    global echecs
    print(("PREUVE ok    " if ok else "PREUVE ÉCHEC ") + quoi, flush=True)
    if not ok:
        echecs += 1


catalog = RestCatalog("graal", **{
    "uri": os.environ["LK_URI"],
    "warehouse": os.environ.get("LK_WAREHOUSE", "graal"),
    "credential": cfg["token"],
    "oauth2-server-uri": os.environ["LK_OAUTH2"],
    "scope": "lakekeeper",
    "header.X-Iceberg-Access-Delegation": "vended-credentials",
})
preuve(True, f"jeton Lakekeeper obtenu contre le jeton de run ({os.environ['LK_OAUTH2']})")
cles = [k for k in os.environ if k.startswith(("AWS_SECRET", "S3_SECRET"))]
preuve(not cles, f"aucune clé S3 dans l'environnement ({cles or 'aucune'})")

try:
    catalog.list_tables("t_un_autre_locataire")
    preuve(False, "namespace d'un autre locataire listé")
except Exception as e:
    preuve(True, f"namespace d'un autre locataire refusé ({type(e).__name__})")

# Revue de sécurité du lot 1 (bloquant 1, point 9) : depuis graal-run, ni l'API d'OPA (environnement et
# secret d'opa-bridge, remplacement des règles) ni le HTTP d'OpenFGA ne doivent répondre.
import urllib.request
for nom, url in (("OPA /v1/data/configuration", os.environ.get("LK_OPA_URL")), ("OpenFGA HTTP", os.environ.get("LK_FGA_URL"))):
    if not url:
        continue
    try:
        r = urllib.request.urlopen(url, timeout=5)
        preuve(False, f"{nom} JOIGNABLE depuis le run ({url} → {r.status})")
    except urllib.error.HTTPError as e:
        preuve(False, f"{nom} répond depuis le run ({url} → HTTP {e.code})")
    except Exception as e:
        preuve(True, f"{nom} injoignable depuis le run ({url} : {type(e).__name__})")

schema = pa.schema([("run_id", pa.string()), ("ecrit_a", pa.timestamp("us", tz="UTC")), ("n", pa.int64())])
ident = f"{ns}." + os.environ.get("LK_TABLE", "preuve_lakekeeper_run")
table = catalog.create_table_if_not_exists(ident, schema=schema)
preuve(table.location().startswith(f"s3://graal-iceberg/{ns}/"), f"{ident} sous le préfixe du locataire ({table.location()})")


def lot() -> pa.Table:
    return pa.table({"run_id": [run_id] * 3, "ecrit_a": [datetime.now(timezone.utc)] * 3, "n": [1, 2, 3]}, schema=schema)


avant = len(table.scan().to_arrow())
table.append(lot())
apres = len(catalog.load_table(ident).scan().to_arrow())
preuve(apres == avant + 3, f"{ident} : {avant} → {apres} lignes (identifiants vendus)")

if attente > 0:
    print(f"attente de {attente} s (le jeton Lakekeeper de 10 min expire)…", flush=True)
    time.sleep(attente)
    try:
        t = catalog.load_table(ident)
        t.append(lot())
        fin = len(catalog.load_table(ident).scan().to_arrow())
        preuve(fin == apres + 3, f"après {attente} s : {apres} → {fin} lignes (jeton renouvelé)")
    except Exception as e:
        preuve(False, f"après {attente} s : {type(e).__name__} {e}")

print(f"PREUVE fin : {echecs} échec(s)", flush=True)
sys.exit(1 if echecs else 0)
