# SPDX-License-Identifier: Apache-2.0
"""Les questions de la revue de sécurité du lot 1 (ADR 0084), posées à Lakekeeper v0.14.1 lui-même sur la
pile de la sonde (sonde.sh) — on MESURE ce que l'amont fait, graal décide ensuite du contrôle à ajouter.

    dev/k3d/lakekeeper/sonde.sh --securite

1. Le créateur d'une table, d'une vue, d'un sous-namespace en reçoit-il l'ownership ? Où le lit-on ?
2. À la CRÉATION, une `location` hors du namespace, ou qui recouvre une table existante, est-elle refusée ?
3. Au REGISTER, le metadata.json d'une table de t_B enregistré dans t_A est-il refusé ?
4. Le principal des jobs SQL (select+create+modify, sans ownership) peut-il CTAS puis DROP sa table ?
Chaque ligne dit ce qui est OBSERVÉ (pas « conforme ») : la conclusion est dans le handoff.
"""
import json, os, time, uuid, requests

LK = "http://10.231.77.40:8181"; ISS = "http://10.231.77.20:18555"
def tok(sub): return requests.get(f"{ISS}/mint/{sub}").json()["access_token"]
def H(t): return {"Authorization": f"Bearer {t}", "Content-Type": "application/json"}
def dire(q, r): print(f"• {q} → {r}", flush=True)

adm = tok("graal-api")
prefix = requests.get(f"{LK}/catalog/v1/config?warehouse=graal", headers=H(adm)).json()["defaults"]["prefix"]
C = f"{LK}/catalog/v1/{prefix}"
def nsid(ns): return requests.get(f"{C}/namespaces/{ns}?returnUuid=true", headers=H(adm)).json()["namespace-uuid"]
WID = [w.get("warehouse-id") or w["id"] for w in requests.get(f"{LK}/management/v1/warehouse", headers=H(adm)).json()["warehouses"]
       if w["name"] == "graal"][0]
def chemin(kind, oid):
    # v0.14 : tables et vues sous l'entrepôt (/permissions/warehouse/<wid>/table/<id>), mesuré ; namespaces à la racine.
    return f"{LK}/management/v1/permissions/warehouse/{WID}/{kind}/{oid}/assignments" if kind in ("table", "view") \
        else f"{LK}/management/v1/permissions/{kind}/{oid}/assignments"
def grants(kind, oid):
    r = requests.get(chemin(kind, oid), headers=H(adm))
    return r.status_code, sorted(f"{a['type']}|{a.get('user') or a.get('role')}" for a in (r.json().get("assignments") or [])) if r.ok else r.text[:200]
def grant(kind, oid, user, types):
    return requests.post(chemin(kind, oid), headers=H(adm),
                         json={"writes": [{"type": t, "user": "oidc~" + user} for t in types], "deletes": []}).status_code

nsA, nsB = "t_energie_demo", "t_autre"
idA, idB = nsid(nsA), nsid(nsB)
uA = "energie-demo~u-a"; tA = tok(uA)
SCHEMA = {"type": "struct", "schema-id": 0, "fields": [{"id": 1, "name": "x", "type": "long", "required": False}]}
suffixe = uuid.uuid4().hex[:6]

# 1. Ownership du créateur
t1 = f"own_{suffixe}"
r = requests.post(f"{C}/namespaces/{nsA}/tables", headers=H(tA), json={"name": t1, "schema": SCHEMA})
dire(f"A (select+create+modify sur {nsA}) crée {t1}", r.status_code)
meta = r.json().get("metadata", {}) if r.ok else {}
tid = meta.get("table-uuid")
dire(f"assignations de la table {t1} (id = table-uuid {tid})", grants("table", tid) if tid else "pas d'id")
v1 = f"vue_{suffixe}"
r = requests.post(f"{C}/namespaces/{nsA}/views", headers=H(tA), json={"name": v1, "schema": SCHEMA, "view-version": {
    "version-id": 1, "timestamp-ms": int(time.time() * 1000), "schema-id": 0, "summary": {"engine-name": "sonde"},
    "default-namespace": [nsA], "representations": [{"type": "sql", "sql": f"SELECT x FROM {nsA}.{t1}", "dialect": "trino"}]}, "properties": {}})
vid = r.json().get("metadata", {}).get("view-uuid") if r.ok else None
dire(f"A crée la vue {v1}", f"{r.status_code} ; assignations {grants('view', vid) if vid else r.text[:160]}")
sub = f"sous_{suffixe}"
r = requests.post(f"{C}/namespaces", headers=H(tA), json={"namespace": [nsA, sub], "properties": {}})
dire(f"A crée le sous-namespace {nsA}.{sub}", r.status_code)
if r.ok:
    sid = requests.get(f"{C}/namespaces/{nsA}%1F{sub}?returnUuid=true", headers=H(adm)).json().get("namespace-uuid")
    dire(f"assignations de {nsA}.{sub}", grants("namespace", sid))
dire(f"assignations de {nsA} (namespace parent)", grants("namespace", idA))

# 2. Location à la création
r = requests.post(f"{C}/namespaces/{nsA}/tables", headers=H(tA), json={"name": f"hors_{suffixe}", "schema": SCHEMA,
                  "location": f"s3://graal-iceberg/{nsB}/vol_{suffixe}"})
dire(f"A crée une table de {nsA} avec location sous {nsB}/", f"{r.status_code} {r.text[:200] if not r.ok else r.json()['metadata']['location']}")
loc1 = meta.get("location")
r = requests.post(f"{C}/namespaces/{nsA}/tables", headers=H(tA), json={"name": f"recouvre_{suffixe}", "schema": SCHEMA,
                  "location": loc1 + "/dedans"})
dire(f"A crée une table dont la location est SOUS celle de {t1}", f"{r.status_code} {r.text[:200] if not r.ok else r.json()['metadata']['location']}")
r = requests.post(f"{C}/namespaces/{nsA}/tables", headers=H(tA), json={"name": f"meme_{suffixe}", "schema": SCHEMA, "location": loc1})
dire(f"A crée une table à la MÊME location que {t1}", f"{r.status_code} {r.text[:200] if not r.ok else r.json()['metadata']['location']}")

# 3. Register croisé : une table de t_B (créée par l'administrateur) enregistrée dans t_A
tb = f"de_b_{suffixe}"
r = requests.post(f"{C}/namespaces/{nsB}/tables", headers=H(adm), json={"name": tb, "schema": SCHEMA})
mlB = r.json().get("metadata-location") if r.ok else None
dire(f"table {nsB}.{tb} créée (metadata-location)", mlB)
for qui, t in [("A (create sur t_A)", tA), ("graal-api (operator)", adm)]:
    r = requests.post(f"{C}/namespaces/{nsA}/register", headers=H(t), json={"name": f"vole_{suffixe}_{qui[0]}", "metadata-location": mlB})
    dire(f"{qui} enregistre dans {nsA} le metadata.json de {nsB}.{tb}", f"{r.status_code} {r.text[:200]}")

# 4. Principal des jobs SQL : select+create+modify sur son namespace, pas d'ownership
sj = "energie-demo~graal-sql-jobs"
dire(f"grants de {sj} (select, create, modify)", grant("namespace", idA, sj, ["select", "create", "modify"]))
tj = tok(sj)
tc = f"ctas_{suffixe}"
r = requests.post(f"{C}/namespaces/{nsA}/tables", headers=H(tj), json={"name": tc, "schema": SCHEMA})
dire(f"{sj} crée {tc}", r.status_code)
cid = r.json().get("metadata", {}).get("table-uuid") if r.ok else None
dire(f"assignations de {tc}", grants("table", cid) if cid else "-")
if cid:
    # l'ownership qu'il aurait reçue, retirée (ce que fera la réconciliation de graal)
    a = [x for x in requests.get(chemin("table", cid), headers=H(adm)).json()["assignments"] if x["type"] == "ownership"]
    if a:
        dire("retrait de son ownership", requests.post(chemin("table", cid), headers=H(adm), json={"writes": [], "deletes": a}).status_code)
    r = requests.delete(f"{C}/namespaces/{nsA}/tables/{tc}", headers=H(tj))
    dire(f"{sj}, SANS ownership sur {tc}, la supprime (DROP)", r.status_code)

# 3 bis. Register d'un metadata.json que Lakekeeper ne connaît PAS (table de l'ère JDBC, jamais enregistrée),
# rangé sous t_B : A peut-il l'enregistrer dans t_A, et lire ainsi les objets de B par identifiants vendus ?
import boto3, copy
from botocore.config import Config
s3 = boto3.client("s3", endpoint_url="http://10.231.77.10:7480", region_name="us-east-1", aws_access_key_id=os.environ["AK"],
                  aws_secret_access_key=os.environ["SK"], config=Config(s3={"addressing_style": "path"}))
cle = mlB.split("s3://graal-iceberg/", 1)[1]
import gzip
brut = s3.get_object(Bucket="graal-iceberg", Key=cle)["Body"].read()
m = json.loads(gzip.decompress(brut) if cle.endswith(".gz.metadata.json") else brut)
forge = copy.deepcopy(m); forge["table-uuid"] = str(uuid.uuid4()); forge["location"] = f"s3://graal-iceberg/{nsB}/jdbc_{suffixe}"
cle2 = f"{nsB}/jdbc_{suffixe}/metadata/00000-{uuid.uuid4()}.metadata.json"
s3.put_object(Bucket="graal-iceberg", Key=cle2, Body=json.dumps(forge).encode())
s3.put_object(Bucket="graal-iceberg", Key=f"{nsB}/jdbc_{suffixe}/data/secret-de-b.txt", Body=b"donnees de B")
r = requests.post(f"{C}/namespaces/{nsA}/register", headers=H(tA), json={"name": f"vole_jdbc_{suffixe}", "metadata-location": f"s3://graal-iceberg/{cle2}"})
dire(f"A enregistre dans {nsA} un metadata.json INCONNU de Lakekeeper rangé sous {nsB}/", f"{r.status_code} {r.text[:200]}")
if r.ok:
    cfg = r.json().get("config", {})
    if "s3.access-key-id" in cfg:
        s3a = boto3.client("s3", endpoint_url="http://10.231.77.10:7480", region_name="us-east-1", aws_access_key_id=cfg["s3.access-key-id"],
                           aws_secret_access_key=cfg["s3.secret-access-key"], aws_session_token=cfg.get("s3.session-token"),
                           config=Config(s3={"addressing_style": "path"}))
        try:
            lu = s3a.get_object(Bucket="graal-iceberg", Key=f"{nsB}/jdbc_{suffixe}/data/secret-de-b.txt")["Body"].read()
            dire("A lit un objet de B avec les identifiants vendus pour SA table enregistrée", lu)
        except Exception as e:
            dire("A lit un objet de B avec les identifiants vendus", f"refusé ({type(e).__name__})")
    else:
        dire("identifiants vendus au register", "aucun (config sans clé)")
