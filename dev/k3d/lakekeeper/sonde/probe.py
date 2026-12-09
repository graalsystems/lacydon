# SPDX-License-Identifier: Apache-2.0
"""La sonde de l'ADR 0084 : Lakekeeper v0.14.1 + OpenFGA + RGW 20.2.4, configurés comme le chart
deploy/graal, éprouvés SANS graal-api (son émetteur est imité par issuer.py). Lancée par sonde.sh,
dans un conteneur du réseau `graal-rgw-poc` (les identifiants vendus visent le RGW à son adresse
de ce réseau). Critères couverts : 2 (émetteur unique, 401 hors émetteur, refus croisé, locataire à
chaud), 3 (identifiants VENDUS par Lakekeeper : AssumeRole, multipart 100 Mo, refus hors table),
5 (register sans copie). Idempotente : rejouable sur la même pile.
"""
import json, os, sys, time, requests, boto3, tempfile
from botocore.config import Config
LK = "http://10.231.77.40:8181"; ISS = "http://10.231.77.20:18555"
RGW = "http://10.231.77.10:7480"
res = []
def ok(label, cond, detail=""):
    res.append((label, "OK" if cond else "ÉCHEC", detail)); print(("✔ " if cond else "✘ ") + label + (" — " + str(detail) if detail else ""), flush=True)
def tok(sub): return requests.get(f"{ISS}/mint/{sub}").json()["access_token"]
def H(t): return {"Authorization": f"Bearer {t}", "Content-Type": "application/json"}
adm = tok("graal-api")
info = requests.get(f"{LK}/management/v1/info", headers=H(adm)).json()
if not info["bootstrapped"]:
    r = requests.post(f"{LK}/management/v1/bootstrap", headers=H(adm), json={"accept-terms-of-use": True, "is-operator": True})
    ok("amorce en operator (oidc~graal-api)", r.status_code in (200, 204), r.status_code)
wh = [w for w in requests.get(f"{LK}/management/v1/warehouse", headers=H(adm)).json()["warehouses"] if w["name"] == "graal"]
if not wh:
    body = {"warehouse-name": "graal", "storage-profile": {"type": "s3", "flavor": "s3-compat", "bucket": "graal-iceberg", "region": "us-east-1",
            "endpoint": RGW + "/", "path-style-access": True, "sts-enabled": True, "sts-role-arn": "arn:aws:iam:::role/graal-iceberg-tenant",
            "sts-token-validity-seconds": 900, "remote-signing-enabled": False},
            "storage-credential": {"type": "s3", "credential-type": "access-key", "aws-access-key-id": os.environ["AK"], "aws-secret-access-key": os.environ["SK"]},
            "delete-profile": {"type": "soft", "expiration-seconds": 604800}}
    r = requests.post(f"{LK}/management/v1/warehouse", headers=H(adm), json=body)
    ok("entrepôt s3-compat + STS sur RGW 20.2.4 (validation de stockage de Lakekeeper comprise)", r.status_code in (200, 201), r.text[:300])
    wid = r.json().get("warehouse-id") or r.json().get("id")
else:
    wid = wh[0].get("warehouse-id") or wh[0]["id"]
prefix = requests.get(f"{LK}/catalog/v1/config?warehouse=graal", headers=H(adm)).json()["defaults"]["prefix"]
r = requests.post(f"{LK}/management/v1/permissions/warehouse/{wid}/assignments", headers=H(adm), json={"writes": [
    {"type": "modify", "user": "oidc~graal-api"}, {"type": "create", "user": "oidc~graal-api"}, {"type": "select", "user": "oidc~trino-catalog"},
    {"type": "create", "user": "oidc~trino-catalog"}, {"type": "modify", "user": "oidc~trino-catalog"}], "deletes": []})
ok("droits de l'entrepôt (graal-api modify+create, trino-catalog select+create+modify — Trino écrit sous SON identité, OPA borne)", r.status_code in (200, 204, 409), r.text[:200])
r = requests.post(f"{LK}/management/v1/permissions/project/assignments", headers=H(adm), json={"writes": [{"type": "security_admin", "user": "oidc~opa-bridge"}], "deletes": []})
ok("security_admin du projet pour opa-bridge", r.status_code in (200, 204, 409), r.status_code)
def ensure_ns(tenant):
    ns = "t_" + tenant.replace("-", "_")
    g = requests.get(f"{LK}/catalog/v1/{prefix}/namespaces/{ns}?returnUuid=true", headers=H(adm))
    if g.status_code == 404:
        c = requests.post(f"{LK}/catalog/v1/{prefix}/namespaces", headers=H(adm), json={"namespace": [ns], "properties": {"location": f"s3://graal-iceberg/{ns}/", "graal.tenant": tenant}})
        ok(f"namespace {ns} avec location s3://graal-iceberg/{ns}/", c.status_code == 200, c.text[:200])
        g = requests.get(f"{LK}/catalog/v1/{prefix}/namespaces/{ns}?returnUuid=true", headers=H(adm))
    j = g.json(); nid = j.get("namespace-uuid")
    ok(f"{ns} : namespace-uuid rendu, location conservée", bool(nid) and j["properties"].get("location") == f"s3://graal-iceberg/{ns}/", j["properties"])
    m = requests.post(f"{LK}/management/v1/permissions/namespace/{nid}/managed-access", headers=H(adm), json={"managed-access": True})
    ok(f"{ns} : accès géré", m.status_code in (200, 204), m.status_code)
    return ns, nid
nsA, idA = ensure_ns("energie-demo"); nsB, idB = ensure_ns("autre")
uA, uB = "energie-demo~u-a", "autre~u-b"
for nid, u, types in [(idA, uA, ["select", "modify", "create"]), (idB, uB, ["select", "modify", "create"])]:
    r = requests.post(f"{LK}/management/v1/permissions/namespace/{nid}/assignments", headers=H(adm), json={"writes": [{"type": t, "user": "oidc~" + u} for t in types], "deletes": []})
    ok(f"grants de oidc~{u} (sujet avec « ~ »)", r.status_code in (200, 204, 409), r.status_code)
tA, tB = tok(uA), tok(uB)
# Critère 2 : refus d'un jeton d'un autre émetteur (un jeton « Keycloak » de realm de locataire)
import jwt as pyjwt
from cryptography.hazmat.primitives.asymmetric import ec
fake = pyjwt.encode({"iss": "http://keycloak/realms/energie-demo", "sub": "u-a", "aud": "lakekeeper", "exp": int(time.time()) + 300, "scope": "lakekeeper"}, ec.generate_private_key(ec.SECP256R1()), algorithm="ES256")
r = requests.get(f"{LK}/catalog/v1/{prefix}/namespaces", headers=H(fake)); ok("jeton d'un realm de locataire présenté directement → 401", r.status_code == 401, r.status_code)
r = requests.get(f"{LK}/catalog/v1/{prefix}/namespaces/{nsB}/tables", headers=H(tA))
ok("utilisateur de A sur le namespace de B → refusé (Lakekeeper rend 404 : il ne dit pas que B existe)", r.status_code in (403, 404), r.status_code)
r = requests.get(f"{LK}/catalog/v1/{prefix}/namespaces", headers=H(tA)); ok("liste des namespaces filtrée pour A", r.status_code == 200 and [nsA] in r.json()["namespaces"] and [nsB] not in r.json()["namespaces"], r.json())
# Nouveau locataire SANS redémarrer Lakekeeper
nsC, idC = ensure_ns("nouveau-locataire"); uC = "nouveau-locataire~u-c"
requests.post(f"{LK}/management/v1/permissions/namespace/{idC}/assignments", headers=H(adm), json={"writes": [{"type": "select", "user": "oidc~" + uC}], "deletes": []})
r = requests.get(f"{LK}/catalog/v1/{prefix}/namespaces/{nsC}/tables", headers=H(tok(uC))); ok("locataire créé à chaud : son jeton marche sans redémarrage", r.status_code == 200, r.status_code)
# PyIceberg, identifiants vendus, écriture puis lecture (critère 3 de bout en bout)
from pyiceberg.catalog.rest import RestCatalog
import pyarrow as pa
cat = RestCatalog("graal", **{"uri": LK + "/catalog", "warehouse": "graal", "token": tA, "header.X-Iceberg-Access-Delegation": "vended-credentials"})
tid = f"{nsA}.preuve_lakekeeper"
try: cat.drop_table(tid)
except Exception: pass
schema = pa.schema([("jour", pa.date32()), ("valeur", pa.float64())])
t = cat.create_table(tid, schema=schema)
ok("table créée sous le préfixe du locataire", t.location().startswith(f"s3://graal-iceberg/{nsA}/"), t.location())
import datetime
t.append(pa.table({"jour": [datetime.date(2026, 10, 19)] * 3, "valeur": [1.0, 2.0, 3.0]}, schema=schema))
t2 = cat.load_table(tid)
n = len(t2.scan().to_arrow()); ok("PyIceberg, identifiants vendus par Lakekeeper : append puis relecture", n == 3, n)
# identifiants vendus pour la table : envoi multipart de 100 Mo, autre table refusée
lt = requests.get(f"{LK}/catalog/v1/{prefix}/namespaces/{nsA}/tables/preuve_lakekeeper", headers={**H(tA), "X-Iceberg-Access-Delegation": "vended-credentials"}).json()
cfg = lt.get("config", {}); creds = (lt.get("storage-credentials") or [{}])[0].get("config", {}) or cfg
ak, sk, st = creds.get("s3.access-key-id"), creds.get("s3.secret-access-key"), creds.get("s3.session-token")
ok("identifiants STS vendus (access key, secret, jeton de session)", bool(ak and sk and st), sorted(k for k in creds if k.startswith("s3.")))
s3 = boto3.client("s3", endpoint_url=RGW, region_name="us-east-1", aws_access_key_id=ak, aws_secret_access_key=sk, aws_session_token=st,
                  config=Config(s3={"addressing_style": "path"}, request_checksum_calculation="when_required", response_checksum_validation="when_required", retries={"max_attempts": 1}))
key = t2.location().replace("s3://graal-iceberg/", "") + "/data/gros-100mo.bin"
from boto3.s3.transfer import TransferConfig
with tempfile.NamedTemporaryFile() as f:
    f.write(os.urandom(1024 * 1024) * 100); f.flush()
    try:
        s3.upload_file(f.name, "graal-iceberg", key, Config=TransferConfig(multipart_threshold=8 << 20, multipart_chunksize=8 << 20)); ok("envoi MULTIPART de 100 Mo avec les identifiants vendus de la table", True)
    except Exception as e: ok("envoi MULTIPART de 100 Mo avec les identifiants vendus de la table", False, e)
def code(fn):
    try: fn(); return "OK"
    except Exception as e: return str(getattr(e, "response", {}).get("ResponseMetadata", {}).get("HTTPStatusCode", e))
c = code(lambda: s3.list_objects_v2(Bucket="graal-iceberg", Prefix=f"{nsB}/")); ok("identifiants de la table : liste chez B refusée", c == "403", c)
c = code(lambda: s3.put_object(Bucket="graal-iceberg", Key=f"{nsA}/autre-table/x", Body=b"x")); ok("identifiants de la table : écriture hors de la table refusée", c == "403", c)
c = code(lambda: s3.put_object(Bucket="graal-iceberg", Key=key + ".acl", Body=b"x", ACL="public-read")); ok("identifiants de la table : ACL publique refusée", c == "403", c)
s3.delete_object(Bucket="graal-iceberg", Key=key)
# register sans copie : une table écrite HORS de Lakekeeper (comme celles du catalogue JDBC), puis enregistrée
from pyiceberg.catalog.sql import SqlCatalog
ext = SqlCatalog("graal", **{"uri": "sqlite:////tmp/jdbc.db", "warehouse": "s3://graal-iceberg/", "s3.endpoint": RGW,
        "s3.access-key-id": os.environ["AK"], "s3.secret-access-key": os.environ["SK"], "s3.path-style-access": "true", "s3.region": "us-east-1"})
try: ext.create_namespace(nsA)
except Exception: pass
try: ext.drop_table(f"{nsA}.temperature_quotidienne")
except Exception: pass
et = ext.create_table(f"{nsA}.temperature_quotidienne", schema=schema, location=f"s3://graal-iceberg/{nsA}/temperature_quotidienne")
et.append(pa.table({"jour": [datetime.date(2026, 10, d) for d in range(1, 6)], "valeur": [1.0, 2.0, 3.0, 4.0, 5.0]}, schema=schema))
et = ext.load_table(f"{nsA}.temperature_quotidienne")
adm_s3 = boto3.client("s3", endpoint_url=RGW, region_name="us-east-1", aws_access_key_id=os.environ["AK"], aws_secret_access_key=os.environ["SK"], config=Config(s3={"addressing_style": "path"}))
def count():
    n = 0
    for p in adm_s3.get_paginator("list_objects_v2").paginate(Bucket="graal-iceberg"): n += len(p.get("Contents", []))
    return n
before = count(); ml = et.metadata_location
r = requests.post(f"{LK}/catalog/v1/{prefix}/namespaces/{nsA}/register", headers=H(adm), json={"name": "temperature_quotidienne", "metadata-location": ml})
ok("register d'une table écrite hors de Lakekeeper (metadata-location du « JDBC »)", r.status_code == 200, r.text[:200])
reg = cat.load_table(f"{nsA}.temperature_quotidienne")
ok("table enregistrée : même snapshot courant, mêmes lignes (lues par l'utilisateur A, identifiants vendus)",
   reg.current_snapshot().snapshot_id == et.current_snapshot().snapshot_id and len(reg.scan().to_arrow()) == 5, reg.current_snapshot().snapshot_id)
ok("nombre d'objets du bucket inchangé par register", count() == before, f"{before} → {count()}")
r = requests.delete(f"{LK}/catalog/v1/{prefix}/namespaces/{nsA}/tables/temperature_quotidienne?purgeRequested=false", headers=H(adm))
ok("désenregistrement sans purge : objets intacts", r.status_code in (200, 204) and count() == before, r.status_code)
ok("le « JDBC » relit toujours la table après le désenregistrement", len(ext.load_table(f"{nsA}.temperature_quotidienne").scan().to_arrow()) == 5)
ko = [r for r in res if r[1] != "OK"]
print(f"{len(res) - len(ko)}/{len(res)} conformes" + (" — ÉCARTS : " + "; ".join(r[0] for r in ko) if ko else ""))
sys.exit(1 if ko else 0)
