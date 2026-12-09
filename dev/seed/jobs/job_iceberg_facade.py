# SPDX-License-Identifier: Apache-2.0
"""Preuve de la façade REST Iceberg (ADR 0029), exécutée DANS un run de `graal-run`.

Le run lit et écrit des tables Iceberg du locataire sans aucune clé S3 ni PostgreSQL, par le catalogue
que désigne `properties` de `/workspace/secrets/iceberg.json` (init-container `pull-secrets-and-files`) :
  - mode jdbc : la façade `/iceberg/<locataire>/v1/**` (jeton de run), fichiers SIGNÉS par graal-api ;
  - mode rest (ADR 0087) : Polaris, le jeton de run comme `credential` OAuth2, identifiants S3 VENDUS par
    table. L'`uri` de premier niveau reste la façade, en LECTURE seule après la bascule (503 en écriture) :
    un script qui l'utilise pour écrire casse au passage en rest — d'où `properties`.
  - jamais PostgreSQL : la tentative de connexion au catalogue JDBC doit échouer.
Sortie : une ligne `PREUVE …` par contrôle ; code de sortie 0 seulement si tout passe.
"""

from __future__ import annotations

import json
import os
import socket
import sys
from datetime import datetime, timezone

import time

import pyarrow as pa
from pyiceberg.catalog.rest import RestCatalog
from pyiceberg.schema import Schema
from pyiceberg.types import LongType, NestedField, StringType, TimestamptzType

cfg = json.load(open("/workspace/secrets/iceberg.json"))
ns = cfg["namespace"]
run_id = os.environ.get("GRAAL_RUN_ID", "inconnu")
echecs = 0


def preuve(ok: bool, quoi: str) -> None:
    global echecs
    print(("PREUVE ok    " if ok else "PREUVE ÉCHEC ") + quoi, flush=True)
    if not ok:
        echecs += 1


# 1. Le catalogue JDBC (PostgreSQL) n'est PAS joignable depuis le run.
for hote, port in (("graal-postgres-cluster.graal.svc", 5432), ("k3d-graal-server-0", 30432)):
    try:
        with socket.create_connection((hote, port), timeout=3):
            preuve(False, f"PostgreSQL {hote}:{port} joignable depuis le run")
    except OSError as e:
        preuve(True, f"PostgreSQL {hote}:{port} injoignable depuis le run ({type(e).__name__})")

# 2. Aucune clé S3 dans l'environnement du run.
cles = [k for k in os.environ if k.startswith(("AWS_SECRET", "S3_SECRET", "LOWCODE_S3"))]
preuve(not cles, f"aucune clé S3 dans l'environnement ({cles or 'aucune'})")

# `properties` (les deux modes) ; à défaut, la forme d'avant (façade et jeton de run).
props = {k: v for k, v in (cfg.get("properties") or {"uri": cfg["uri"], "token": cfg["token"]}).items() if k != "type"}
print(f"catalogue : {props['uri']}", flush=True)
catalog = RestCatalog("graal", **props)

# 3. Isolation : le namespace d'un autre locataire est refusé.
try:
    catalog.list_tables("t_un_autre_locataire")
    preuve(False, "namespace d'un autre locataire listé")
except Exception as e:  # ForbiddenError
    # Façade : 403. Polaris : 404 pour un namespace absent, 403 pour un namespace existant sans droit.
    preuve(type(e).__name__ in ("ForbiddenError", "NoSuchNamespaceError") or "403" in str(e),
           f"namespace d'un autre locataire refusé ({type(e).__name__})")

# 4. Écriture : une table créée et alimentée par le catalogue (façade signée ou identifiants vendus).
schema = Schema(
    NestedField(1, "run_id", StringType(), required=False),
    NestedField(2, "ecrit_a", TimestamptzType(), required=False),
    NestedField(3, "n", LongType(), required=False),
)
ident = f"{ns}." + os.environ.get("ICEBERG_TABLE", "preuve_facade")
table = catalog.create_table_if_not_exists(ident, schema=schema)
avant = len(table.scan().to_arrow())
lot = pa.table({
    "run_id": pa.array([run_id] * 3, pa.string()),
    "ecrit_a": pa.array([datetime.now(timezone.utc)] * 3, pa.timestamp("us", tz="UTC")),
    "n": pa.array([1, 2, 3], pa.int64()),
})
table.append(lot)
apres = len(catalog.load_table(ident).scan().to_arrow())
preuve(apres == avant + 3, f"{ident} : {avant} → {apres} lignes après append")

# 5. Lecture d'une table écrite par Trino (CTAS de dev/seed/entrepot.py), par le même catalogue.
try:
    if os.environ.get("ICEBERG_SANS_TRINO") == "1":
        raise KeyError("lecture de la table Trino sautée (ICEBERG_SANS_TRINO=1 : autre stockage S3)")
    t = catalog.load_table(f"{ns}.temperature_quotidienne")
    n = len(t.scan(limit=10).to_arrow())
    preuve(n > 0, f"{ns}.temperature_quotidienne (écrite par Trino) lue par le catalogue : {n} lignes")
except KeyError as e:
    print(f"PREUVE saut  {e}", flush=True)
except Exception as e:
    preuve(False, f"lecture de la table Trino : {type(e).__name__}: {e}")

# 6. Run LONG (ADR 0029) : le MÊME client de catalogue écrit encore après ICEBERG_ATTENTE_S secondes.
#    Avec le jeton Keycloak de l'identité (5 min), cette écriture tombait en 401 ; le jeton de run
#    vaut tant que le run tourne.
attente = int(os.environ.get("ICEBERG_ATTENTE_S", "0") or 0)
if attente > 0:
    print(f"PREUVE attente de {attente} s avant la dernière écriture", flush=True)
    time.sleep(attente)
    try:
        avant = len(catalog.load_table(ident).scan().to_arrow())
        catalog.load_table(ident).append(lot)
        apres = len(catalog.load_table(ident).scan().to_arrow())
        preuve(apres == avant + 3, f"après {attente} s, écriture par le même client : {avant} → {apres} lignes")
    except Exception as e:
        preuve(False, f"écriture après {attente} s : {type(e).__name__}: {e}")

print(f"PREUVE bilan : {echecs} échec(s)", flush=True)
sys.exit(1 if echecs else 0)
