# SPDX-License-Identifier: Apache-2.0
"""The questions of the lot 1 security review (ADR 0084), put to Lakekeeper v0.14.1 itself on the
probe stack (probe.sh): we MEASURE what upstream does, graal then decides which control to add.

    dev/k3d/lakekeeper/probe.sh --security

1. Does the creator of a table, a view, a sub-namespace receive its ownership? Where is it read?
2. At CREATION, is a `location` outside the namespace, or one that overlaps an existing table, refused?
3. At REGISTER, is the metadata.json of a table of t_B registered in t_A refused?
4. Can the SQL jobs principal (select+create+modify, without ownership) CTAS then DROP its table?
Each line says what is OBSERVED (not "conforms"): the conclusion is in the handoff.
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
def file_or_url_path(kind, oid):
    # v0.14: tables and views under the warehouse (/permissions/warehouse/<wid>/table/<id>), measured; namespaces at the root.
    return f"{LK}/management/v1/permissions/warehouse/{WID}/{kind}/{oid}/assignments" if kind in ("table", "view") \
        else f"{LK}/management/v1/permissions/{kind}/{oid}/assignments"
def grants(kind, oid):
    r = requests.get(file_or_url_path(kind, oid), headers=H(adm))
    return r.status_code, sorted(f"{a['type']}|{a.get('user') or a.get('role')}" for a in (r.json().get("assignments") or [])) if r.ok else r.text[:200]
def grant(kind, oid, user, types):
    return requests.post(file_or_url_path(kind, oid), headers=H(adm),
                         json={"writes": [{"type": t, "user": "oidc~" + user} for t in types], "deletes": []}).status_code

nsA, nsB = "t_energie_demo", "t_other"
idA, idB = nsid(nsA), nsid(nsB)
uA = "energie-demo~u-a"; tA = tok(uA)
SCHEMA = {"type": "struct", "schema-id": 0, "fields": [{"id": 1, "name": "x", "type": "long", "required": False}]}
suffix = uuid.uuid4().hex[:6]

# 1. Ownership of the creator
t1 = f"own_{suffix}"
r = requests.post(f"{C}/namespaces/{nsA}/tables", headers=H(tA), json={"name": t1, "schema": SCHEMA})
dire(f"A (select+create+modify on {nsA}) creates {t1}", r.status_code)
meta = r.json().get("metadata", {}) if r.ok else {}
tid = meta.get("table-uuid")
dire(f"assignments of the table {t1} (id = table-uuid {tid})", grants("table", tid) if tid else "no id")
v1 = f"vue_{suffix}"
r = requests.post(f"{C}/namespaces/{nsA}/views", headers=H(tA), json={"name": v1, "schema": SCHEMA, "view-version": {
    "version-id": 1, "timestamp-ms": int(time.time() * 1000), "schema-id": 0, "summary": {"engine-name": "probe"},
    "default-namespace": [nsA], "representations": [{"type": "sql", "sql": f"SELECT x FROM {nsA}.{t1}", "dialect": "trino"}]}, "properties": {}})
vid = r.json().get("metadata", {}).get("view-uuid") if r.ok else None
dire(f"A creates the view {v1}", f"{r.status_code} ; assignments {grants('view', vid) if vid else r.text[:160]}")
sub = f"sub_{suffix}"
r = requests.post(f"{C}/namespaces", headers=H(tA), json={"namespace": [nsA, sub], "properties": {}})
dire(f"A creates the sub-namespace {nsA}.{sub}", r.status_code)
if r.ok:
    sid = requests.get(f"{C}/namespaces/{nsA}%1F{sub}?returnUuid=true", headers=H(adm)).json().get("namespace-uuid")
    dire(f"assignments of {nsA}.{sub}", grants("namespace", sid))
dire(f"assignments of {nsA} (namespace parent)", grants("namespace", idA))

# 2. Location at creation
r = requests.post(f"{C}/namespaces/{nsA}/tables", headers=H(tA), json={"name": f"outside_{suffix}", "schema": SCHEMA,
                  "location": f"s3://graal-iceberg/{nsB}/vol_{suffix}"})
dire(f"A creates a table of {nsA} with location under {nsB}/", f"{r.status_code} {r.text[:200] if not r.ok else r.json()['metadata']['location']}")
loc1 = meta.get("location")
r = requests.post(f"{C}/namespaces/{nsA}/tables", headers=H(tA), json={"name": f"recouvre_{suffix}", "schema": SCHEMA,
                  "location": loc1 + "/dedans"})
dire(f"A creates a table whose location is UNDER that of {t1}", f"{r.status_code} {r.text[:200] if not r.ok else r.json()['metadata']['location']}")
r = requests.post(f"{C}/namespaces/{nsA}/tables", headers=H(tA), json={"name": f"meme_{suffix}", "schema": SCHEMA, "location": loc1})
dire(f"A creates a table at the SAME location as {t1}", f"{r.status_code} {r.text[:200] if not r.ok else r.json()['metadata']['location']}")

# 3. Cross register: a table of t_B (created by the administrator) registered in t_A
tb = f"de_b_{suffix}"
r = requests.post(f"{C}/namespaces/{nsB}/tables", headers=H(adm), json={"name": tb, "schema": SCHEMA})
mlB = r.json().get("metadata-location") if r.ok else None
dire(f"table {nsB}.{tb} created (metadata-location)", mlB)
for who_id, t in [("A (create on t_A)", tA), ("graal-api (operator)", adm)]:
    r = requests.post(f"{C}/namespaces/{nsA}/register", headers=H(t), json={"name": f"vole_{suffix}_{who_id[0]}", "metadata-location": mlB})
    dire(f"{who_id} registers in {nsA} the metadata.json of {nsB}.{tb}", f"{r.status_code} {r.text[:200]}")

# 4. SQL jobs principal: select+create+modify on its namespace, no ownership
sj = "energie-demo~graal-sql-jobs"
dire(f"grants of {sj} (select, create, modify)", grant("namespace", idA, sj, ["select", "create", "modify"]))
tj = tok(sj)
tc = f"ctas_{suffix}"
r = requests.post(f"{C}/namespaces/{nsA}/tables", headers=H(tj), json={"name": tc, "schema": SCHEMA})
dire(f"{sj} creates {tc}", r.status_code)
cid = r.json().get("metadata", {}).get("table-uuid") if r.ok else None
dire(f"assignments of {tc}", grants("table", cid) if cid else "-")
if cid:
    # the ownership it would have received, removed (what graal's reconciliation will do)
    a = [x for x in requests.get(file_or_url_path("table", cid), headers=H(adm)).json()["assignments"] if x["type"] == "ownership"]
    if a:
        dire("removal of its ownership", requests.post(file_or_url_path("table", cid), headers=H(adm), json={"writes": [], "deletes": a}).status_code)
    r = requests.delete(f"{C}/namespaces/{nsA}/tables/{tc}", headers=H(tj))
    dire(f"{sj}, WITHOUT ownership on {tc}, drops it (DROP)", r.status_code)

# 3 bis. Register of a metadata.json that Lakekeeper does NOT know (table from the JDBC era, never registered),
# stored under t_B: can A register it in t_A, and thus read B's objects through vended credentials?
import boto3, copy
from botocore.config import Config
s3 = boto3.client("s3", endpoint_url="http://10.231.77.10:7480", region_name="us-east-1", aws_access_key_id=os.environ["AK"],
                  aws_secret_access_key=os.environ["SK"], config=Config(s3={"addressing_style": "path"}))
key_name = mlB.split("s3://graal-iceberg/", 1)[1]
import gzip
raw = s3.get_object(Bucket="graal-iceberg", Key=key_name)["Body"].read()
m = json.loads(gzip.decompress(raw) if key_name.endswith(".gz.metadata.json") else raw)
forge = copy.deepcopy(m); forge["table-uuid"] = str(uuid.uuid4()); forge["location"] = f"s3://graal-iceberg/{nsB}/jdbc_{suffix}"
second_key = f"{nsB}/jdbc_{suffix}/metadata/00000-{uuid.uuid4()}.metadata.json"
s3.put_object(Bucket="graal-iceberg", Key=second_key, Body=json.dumps(forge).encode())
s3.put_object(Bucket="graal-iceberg", Key=f"{nsB}/jdbc_{suffix}/data/secret-of-b.txt", Body=b"data of B")
r = requests.post(f"{C}/namespaces/{nsA}/register", headers=H(tA), json={"name": f"vole_jdbc_{suffix}", "metadata-location": f"s3://graal-iceberg/{second_key}"})
dire(f"A registers in {nsA} a metadata.json UNKNOWN to Lakekeeper stored under {nsB}/", f"{r.status_code} {r.text[:200]}")
if r.ok:
    cfg = r.json().get("config", {})
    if "s3.access-key-id" in cfg:
        s3a = boto3.client("s3", endpoint_url="http://10.231.77.10:7480", region_name="us-east-1", aws_access_key_id=cfg["s3.access-key-id"],
                           aws_secret_access_key=cfg["s3.secret-access-key"], aws_session_token=cfg.get("s3.session-token"),
                           config=Config(s3={"addressing_style": "path"}))
        try:
            lu = s3a.get_object(Bucket="graal-iceberg", Key=f"{nsB}/jdbc_{suffix}/data/secret-of-b.txt")["Body"].read()
            dire("A reads an object of B with the credentials vended for ITS registered table", lu)
        except Exception as e:
            dire("A reads an object of B with the vended credentials", f"refused ({type(e).__name__})")
    else:
        dire("vended credentials at register", "none (config without key)")
