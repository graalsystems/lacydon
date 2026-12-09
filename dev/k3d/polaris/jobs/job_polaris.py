# SPDX-License-Identifier: Apache-2.0
"""Critère 4 de la preuve 2 (ADR 0087), exécuté DANS un run de `graal-run` : PyIceberg sur Polaris, le
jeton de run comme `credential` OAuth2. Copie adaptée de dev/k3d/lakekeeper/jobs/job_lakekeeper.py.

Le run lit `/workspace/secrets/iceberg.json` (pull-secrets-and-files) et prend `properties` TELLES
QUELLES : c'est le bloc `catalog` que graal-api rend en mode rest (`POST /iceberg/<t>/run-token`) —
uri de Polaris, warehouse, le jeton de run comme `credential`, `oauth2-server-uri` (graal-api) et
`vended-credentials`. Aucune adresse ne vient de l'environnement du job. PyIceberg obtient d'abord un
JWT Polaris de 10 min contre le jeton de run (client_credentials), puis des identifiants S3 VENDUS par
table (STS du RGW).

Environnement du job (posé par poc-k3d.py, aucun secret) :
  PL_ATTENTE_S      (> 600) : attente avant une 2e écriture — le jeton de 10 min expire entre-temps ;
  PL_TABLE          la table de preuve (défaut preuve_polaris_run) ;
  PL_AUTRE_NS       un namespace d'un AUTRE locataire, qui existe dans Polaris (t_ml_demo, témoin posé sous root) ;
  PL_AUTRE_METADATA un metadata.json d'une table de cet autre locataire (lu dans le JDBC de k3d) ;
  PL_VOL_NS         le préfixe visé par la création à location étrangère (t_graal_admin, le locataire plateforme) ;
  PL_GESTION_URL    le port de gestion de Polaris (/q/health), qui doit rester injoignable du run.
  PL_MULTIPART_MO   (G4) taille d'un objet écrit SOUS la table avec les identifiants vendus — au-delà de 8 Mio,
                    PyArrow l'envoie en plusieurs parties (CreateMultipartUpload, évalué sur le bucket par le RGW :
                    le risque n° 1) ; effacé ensuite ;
  PL_AUTRE_OBJET    (G4) une clé HORS de la table (s3://…) : sa lecture doit être refusée (AccessDenied).
Sortie : une ligne `PREUVE …` par contrôle ; code de sortie 0 seulement si tout passe.
"""

from __future__ import annotations

import json
import os
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone

import pyarrow as pa
from pyiceberg.catalog.rest import RestCatalog

cfg = json.load(open("/workspace/secrets/iceberg.json"))
ns = cfg["namespace"]
props = dict(cfg.get("properties") or {})
run_id = os.environ.get("GRAAL_RUN_ID", "inconnu")
attente = int(os.environ.get("PL_ATTENTE_S", "0"))
autre_ns = os.environ.get("PL_AUTRE_NS", "t_ml_demo")
vol_ns = os.environ.get("PL_VOL_NS", "t_graal_admin")
autre_meta = os.environ.get("PL_AUTRE_METADATA", "")
echecs = 0


def preuve(ok: bool, quoi: str) -> None:
    global echecs
    print(("PREUVE ok    " if ok else "PREUVE ÉCHEC ") + quoi, flush=True)
    if not ok:
        echecs += 1


def refus(e: Exception) -> str:
    return f"{type(e).__name__}: {str(e).splitlines()[0][:220] if str(e) else ''}"


# Le bloc rendu par graal-api : on le montre sans le secret.
vus = {k: ("<jeton de run>" if k == "credential" else v) for k, v in props.items()}
# Polaris en direct (`/api/catalog`) ou par le relais de graal-api (`/iceberg/<locataire>/polaris`, défaut depuis graal#327).
preuve(props.get("credential") == cfg.get("token") and any(m in str(props.get("uri", "")) for m in ("/api/catalog", "/polaris"))
       and props.get("header.X-Iceberg-Access-Delegation") == "vended-credentials",
       f"bloc catalog du run (mode rest) : {json.dumps(vus, sort_keys=True)}")
cles = [k for k in os.environ if k.startswith(("AWS_SECRET", "AWS_ACCESS", "S3_SECRET", "S3_ACCESS"))]
preuve(not cles, f"aucune clé S3 dans l'environnement ({cles or 'aucune'})")

props.pop("type", None)
catalog = RestCatalog("graal", **props)
preuve(True, f"jeton Polaris obtenu contre le jeton de run ({props.get('oauth2-server-uri')})")

for autre in ("t_un_autre_locataire", autre_ns):
    try:
        catalog.list_tables(autre)
        preuve(False, f"namespace d'un autre locataire listé : {autre}")
    except Exception as e:
        preuve(True, f"namespace d'un autre locataire refusé : {autre} ({refus(e)})")

# Le port de gestion de Polaris (santé, métriques) n'est ouvert qu'au kubelet, jamais aux runs.
url = os.environ.get("PL_GESTION_URL")
if url:
    try:
        r = urllib.request.urlopen(url, timeout=5)
        preuve(False, f"port de gestion de Polaris JOIGNABLE depuis le run ({url} → {r.status})")
    except urllib.error.HTTPError as e:
        preuve(False, f"port de gestion de Polaris répond depuis le run ({url} → HTTP {e.code})")
    except Exception as e:
        preuve(True, f"port de gestion de Polaris injoignable depuis le run ({url} : {type(e).__name__})")

schema = pa.schema([("run_id", pa.string()), ("ecrit_a", pa.timestamp("us", tz="UTC")), ("n", pa.int64())])
ident = f"{ns}." + os.environ.get("PL_TABLE", "preuve_polaris_run")
table = catalog.create_table_if_not_exists(ident, schema=schema)
preuve(table.location().startswith(f"s3://graal-iceberg/{ns}/"), f"{ident} sous le préfixe du locataire ({table.location()})")


def lot() -> pa.Table:
    return pa.table({"run_id": [run_id] * 3, "ecrit_a": [datetime.now(timezone.utc)] * 3, "n": [1, 2, 3]}, schema=schema)


avant = len(table.scan().to_arrow())
table.append(lot())
apres = len(catalog.load_table(ident).scan().to_arrow())
preuve(apres == avant + 3, f"{ident} : {avant} → {apres} lignes (identifiants vendus)")

# ── Le critère ROUGE de l'ADR 0084, posé à Polaris par un VRAI run (jeton de run, rôles projetés) ──────
vol = f"{ns}.vol_polaris_run"
try:
    t = catalog.create_table(vol, schema=schema, location=f"s3://graal-iceberg/{vol_ns}/vol_polaris_run")
    preuve(False, f"ROUGE : table de {ns} créée sous {vol_ns}/ ({t.location()})")
    try:
        catalog.purge_table(vol)
    except Exception as e:
        print(f"  (purge de {vol} impossible : {refus(e)})", flush=True)
except Exception as e:
    preuve(True, f"ROUGE : table de {ns} à location sous {vol_ns}/ refusée par Polaris ({refus(e)})")

if autre_meta:
    try:
        catalog.register_table(f"{ns}.vol_polaris_register", autre_meta)
        preuve(False, f"ROUGE : register d'un metadata.json de {autre_ns} accepté ({autre_meta})")
        try:
            catalog.drop_table(f"{ns}.vol_polaris_register")
        except Exception as e:
            print(f"  (désenregistrement impossible : {refus(e)})", flush=True)
    except Exception as e:
        preuve(True, f"ROUGE : register d'un metadata.json de {autre_ns} refusé ({refus(e)})")
    # Les identifiants VENDUS pour la table de preuve n'ouvrent pas un objet de l'autre locataire.
    try:
        with catalog.load_table(ident).io.new_input(autre_meta).open() as f:
            f.read(16)
        preuve(False, f"objet de {autre_ns} LU avec les identifiants vendus pour {ident}")
    except Exception as e:
        preuve(True, f"objet de {autre_ns} illisible avec les identifiants vendus pour {ident} ({refus(e)})")

# ── G4 : le risque n° 1 sur le RGW où tourne le run (dev = le RGW de `data`) ─────────────────────────────
mo = int(os.environ.get("PL_MULTIPART_MO", "0") or 0)
if mo > 0:
    gros = f"{table.location()}/data/g4-multipart-{run_id}.bin"
    io = catalog.load_table(ident).io
    try:
        bloc = os.urandom(1024 * 1024)
        with io.new_output(gros).create(overwrite=True) as f:
            for _ in range(mo):
                f.write(bloc)
        taille = len(io.new_input(gros))
        preuve(taille == mo * 1024 * 1024, f"G4 : {mo} Mio écrits en plusieurs parties sous la table, identifiants vendus ({taille} octets relus)")
    except Exception as e:
        preuve(False, f"G4 : écriture de {mo} Mio sous la table refusée ({refus(e)})")
    finally:
        try:
            io.delete(gros)
        except Exception as e:
            print(f"  (effacement de {gros} : {refus(e)})", flush=True)
autre_objet = os.environ.get("PL_AUTRE_OBJET", "")
if autre_objet:
    try:
        with catalog.load_table(ident).io.new_input(autre_objet).open() as f:
            f.read(16)
        preuve(False, f"G4 : objet hors de la table LU avec les identifiants vendus ({autre_objet})")
    except Exception as e:
        texte = refus(e)
        # PyArrow écrit « AWS Error ACCESS_DENIED », botocore « AccessDenied ».
        refuse = any(m in texte for m in ("AccessDenied", "ACCESS_DENIED", "403", "Forbidden"))
        if refuse:
            preuve(True, f"G4 : objet hors de la table refusé avec les identifiants vendus ({texte})")
        else:
            print(f"PREUVE saut  G4 : lecture hors de la table non concluante ({texte})", flush=True)

if attente > 0:
    print(f"attente de {attente} s (le jeton Polaris de 10 min expire)…", flush=True)
    time.sleep(attente)
    try:
        t = catalog.load_table(ident)
        t.append(lot())
        fin = len(catalog.load_table(ident).scan().to_arrow())
        preuve(fin == apres + 3, f"après {attente} s : {apres} → {fin} lignes (jeton renouvelé)")
    except Exception as e:
        preuve(False, f"après {attente} s : {refus(e)}")

print(f"PREUVE fin : {echecs} échec(s)", flush=True)
sys.exit(1 if echecs else 0)
