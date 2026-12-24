# SPDX-License-Identifier: Apache-2.0
"""The probe of ADR 0084: Lakekeeper v0.14.1 + OpenFGA + RGW 20.2.4, configured like the
deploy/graal chart, put to the test WITHOUT graal-api (its issuer is imitated by issuer.py). Launched by probe.sh,
in a container of the `graal-rgw-poc` network (the vended credentials target the RGW at its address
on that network). Criteria covered: 2 (single issuer, 401 outside the issuer, cross refusal, tenant added
live), 3 (credentials VENDED by Lakekeeper: AssumeRole, 100 MB multipart, refusal outside the table),
5 (register without copy). Idempotent: replayable on the same stack.
"""
import json, os, sys, time, requests, boto3, tempfile
from botocore.config import Config
LK = "http://10.231.77.40:8181"; ISS = "http://10.231.77.20:18555"
RGW = "http://10.231.77.10:7480"
res = []
def ok(label, cond, detail=""):
    res.append((label, "OK" if cond else "FAILED", detail)); print(("✔ " if cond else "✘ ") + label + (" — " + str(detail) if detail else ""), flush=True)
def tok(sub): return requests.get(f"{ISS}/mint/{sub}").json()["access_token"]
def H(t): return {"Authorization": f"Bearer {t}", "Content-Type": "application/json"}
adm = tok("graal-api")
info = requests.get(f"{LK}/management/v1/info", headers=H(adm)).json()
if not info["bootstrapped"]:
    r = requests.post(f"{LK}/management/v1/bootstrap", headers=H(adm), json={"accept-terms-of-use": True, "is-operator": True})
    ok("bootstrap as operator (oidc~graal-api)", r.status_code in (200, 204), r.status_code)
wh = [w for w in requests.get(f"{LK}/management/v1/warehouse", headers=H(adm)).json()["warehouses"] if w["name"] == "graal"]
if not wh:
    body = {"warehouse-name": "graal", "storage-profile": {"type": "s3", "flavor": "s3-compat", "bucket": "graal-iceberg", "region": "us-east-1",
            "endpoint": RGW + "/", "path-style-access": True, "sts-enabled": True, "sts-role-arn": "arn:aws:iam:::role/graal-iceberg-tenant",
            "sts-token-validity-seconds": 900, "remote-signing-enabled": False},
            "storage-credential": {"type": "s3", "credential-type": "access-key", "aws-access-key-id": os.environ["AK"], "aws-secret-access-key": os.environ["SK"]},
            "delete-profile": {"type": "soft", "expiration-seconds": 604800}}
    r = requests.post(f"{LK}/management/v1/warehouse", headers=H(adm), json=body)
    ok("s3-compat + STS warehouse on RGW 20.2.4 (Lakekeeper storage validation included)", r.status_code in (200, 201), r.text[:300])
    wid = r.json().get("warehouse-id") or r.json().get("id")
else:
    wid = wh[0].get("warehouse-id") or wh[0]["id"]
prefix = requests.get(f"{LK}/catalog/v1/config?warehouse=graal", headers=H(adm)).json()["defaults"]["prefix"]
r = requests.post(f"{LK}/management/v1/permissions/warehouse/{wid}/assignments", headers=H(adm), json={"writes": [
    {"type": "modify", "user": "oidc~graal-api"}, {"type": "create", "user": "oidc~graal-api"}, {"type": "select", "user": "oidc~trino-catalog"},
    {"type": "create", "user": "oidc~trino-catalog"}, {"type": "modify", "user": "oidc~trino-catalog"}], "deletes": []})
ok("warehouse permissions (graal-api modify+create, trino-catalog select+create+modify — Trino writes under ITS identity, OPA bounds)", r.status_code in (200, 204, 409), r.text[:200])
r = requests.post(f"{LK}/management/v1/permissions/project/assignments", headers=H(adm), json={"writes": [{"type": "security_admin", "user": "oidc~opa-bridge"}], "deletes": []})
ok("project security_admin for opa-bridge", r.status_code in (200, 204, 409), r.status_code)
def ensure_ns(tenant):
    ns = "t_" + tenant.replace("-", "_")
    g = requests.get(f"{LK}/catalog/v1/{prefix}/namespaces/{ns}?returnUuid=true", headers=H(adm))
    if g.status_code == 404:
        c = requests.post(f"{LK}/catalog/v1/{prefix}/namespaces", headers=H(adm), json={"namespace": [ns], "properties": {"location": f"s3://graal-iceberg/{ns}/", "graal.tenant": tenant}})
        ok(f"namespace {ns} with location s3://graal-iceberg/{ns}/", c.status_code == 200, c.text[:200])
        g = requests.get(f"{LK}/catalog/v1/{prefix}/namespaces/{ns}?returnUuid=true", headers=H(adm))
    j = g.json(); nsid = j.get("namespace-uuid")
    ok(f"{ns}: namespace-uuid returned, location kept", bool(nsid) and j["properties"].get("location") == f"s3://graal-iceberg/{ns}/", j["properties"])
    m = requests.post(f"{LK}/management/v1/permissions/namespace/{nsid}/managed-access", headers=H(adm), json={"managed-access": True})
    ok(f"{ns}: managed access", m.status_code in (200, 204), m.status_code)
    return ns, nsid
nsA, idA = ensure_ns("energie-demo"); nsB, idB = ensure_ns("other")
uA, uB = "energie-demo~u-a", "other~u-b"
for nsid, u, types in [(idA, uA, ["select", "modify", "create"]), (idB, uB, ["select", "modify", "create"])]:
    r = requests.post(f"{LK}/management/v1/permissions/namespace/{nsid}/assignments", headers=H(adm), json={"writes": [{"type": t, "user": "oidc~" + u} for t in types], "deletes": []})
    ok(f"grants of oidc~{u} (subject with '~')", r.status_code in (200, 204, 409), r.status_code)
tA, tB = tok(uA), tok(uB)
# Criterion 2: refusal of a token from another issuer (a "Keycloak" token of a tenant realm)
import jwt as pyjwt
from cryptography.hazmat.primitives.asymmetric import ec
fake = pyjwt.encode({"iss": "http://keycloak/realms/energie-demo", "sub": "u-a", "aud": "lakekeeper", "exp": int(time.time()) + 300, "scope": "lakekeeper"}, ec.generate_private_key(ec.SECP256R1()), algorithm="ES256")
r = requests.get(f"{LK}/catalog/v1/{prefix}/namespaces", headers=H(fake)); ok("token of a tenant realm presented directly → 401", r.status_code == 401, r.status_code)
r = requests.get(f"{LK}/catalog/v1/{prefix}/namespaces/{nsB}/tables", headers=H(tA))
ok("user of A on B's namespace → refused (Lakekeeper returns 404: it does not say that B exists)", r.status_code in (403, 404), r.status_code)
r = requests.get(f"{LK}/catalog/v1/{prefix}/namespaces", headers=H(tA)); ok("namespace list filtered for A", r.status_code == 200 and [nsA] in r.json()["namespaces"] and [nsB] not in r.json()["namespaces"], r.json())
# New tenant WITHOUT restarting Lakekeeper
nsC, idC = ensure_ns("new-tenant"); uC = "new-tenant~u-c"
requests.post(f"{LK}/management/v1/permissions/namespace/{idC}/assignments", headers=H(adm), json={"writes": [{"type": "select", "user": "oidc~" + uC}], "deletes": []})
r = requests.get(f"{LK}/catalog/v1/{prefix}/namespaces/{nsC}/tables", headers=H(tok(uC))); ok("tenant created on the fly: its token works without restart", r.status_code == 200, r.status_code)
# PyIceberg, vended credentials, write then read (criterion 3 end to end)
from pyiceberg.catalog.rest import RestCatalog
import pyarrow as pa
cat = RestCatalog("graal", **{"uri": LK + "/catalog", "warehouse": "graal", "token": tA, "header.X-Iceberg-Access-Delegation": "vended-credentials"})
tid = f"{nsA}.proof_lakekeeper"
try: cat.drop_table(tid)
except Exception: pass
schema = pa.schema([("day", pa.date32()), ("value", pa.float64())])
t = cat.create_table(tid, schema=schema)
ok("table created under the tenant prefix", t.location().startswith(f"s3://graal-iceberg/{nsA}/"), t.location())
import datetime
t.append(pa.table({"day": [datetime.date(2026, 10, 19)] * 3, "value": [1.0, 2.0, 3.0]}, schema=schema))
t2 = cat.load_table(tid)
n = len(t2.scan().to_arrow()); ok("PyIceberg, credentials vended by Lakekeeper: append then read back", n == 3, n)
# credentials vended for the table: 100 MB multipart upload, other table refused
lt = requests.get(f"{LK}/catalog/v1/{prefix}/namespaces/{nsA}/tables/proof_lakekeeper", headers={**H(tA), "X-Iceberg-Access-Delegation": "vended-credentials"}).json()
cfg = lt.get("config", {}); creds = (lt.get("storage-credentials") or [{}])[0].get("config", {}) or cfg
ak, sk, st = creds.get("s3.access-key-id"), creds.get("s3.secret-access-key"), creds.get("s3.session-token")
ok("vended STS credentials (access key, secret, session token)", bool(ak and sk and st), sorted(k for k in creds if k.startswith("s3.")))
s3 = boto3.client("s3", endpoint_url=RGW, region_name="us-east-1", aws_access_key_id=ak, aws_secret_access_key=sk, aws_session_token=st,
                  config=Config(s3={"addressing_style": "path"}, request_checksum_calculation="when_required", response_checksum_validation="when_required", retries={"max_attempts": 1}))
key = t2.location().replace("s3://graal-iceberg/", "") + "/data/large-100mo.bin"
from boto3.s3.transfer import TransferConfig
with tempfile.NamedTemporaryFile() as f:
    f.write(os.urandom(1024 * 1024) * 100); f.flush()
    try:
        s3.upload_file(f.name, "graal-iceberg", key, Config=TransferConfig(multipart_threshold=8 << 20, multipart_chunksize=8 << 20)); ok("100 MB MULTIPART upload with the vended credentials of the table", True)
    except Exception as e: ok("100 MB MULTIPART upload with the vended credentials of the table", False, e)
def code(fn):
    try: fn(); return "OK"
    except Exception as e: return str(getattr(e, "response", {}).get("ResponseMetadata", {}).get("HTTPStatusCode", e))
c = code(lambda: s3.list_objects_v2(Bucket="graal-iceberg", Prefix=f"{nsB}/")); ok("table credentials: list at B refused", c == "403", c)
c = code(lambda: s3.put_object(Bucket="graal-iceberg", Key=f"{nsA}/other-table/x", Body=b"x")); ok("table credentials: write outside the table refused", c == "403", c)
c = code(lambda: s3.put_object(Bucket="graal-iceberg", Key=key + ".acl", Body=b"x", ACL="public-read")); ok("table credentials: public ACL refused", c == "403", c)
s3.delete_object(Bucket="graal-iceberg", Key=key)
# register without copy: a table written OUTSIDE Lakekeeper (like those of the JDBC catalog), then registered
from pyiceberg.catalog.sql import SqlCatalog
ext = SqlCatalog("graal", **{"uri": "sqlite:////tmp/jdbc.db", "warehouse": "s3://graal-iceberg/", "s3.endpoint": RGW,
        "s3.access-key-id": os.environ["AK"], "s3.secret-access-key": os.environ["SK"], "s3.path-style-access": "true", "s3.region": "us-east-1"})
try: ext.create_namespace(nsA)
except Exception: pass
try: ext.drop_table(f"{nsA}.temperature_quotidienne")
except Exception: pass
et = ext.create_table(f"{nsA}.temperature_quotidienne", schema=schema, location=f"s3://graal-iceberg/{nsA}/temperature_quotidienne")
et.append(pa.table({"day": [datetime.date(2026, 10, d) for d in range(1, 6)], "value": [1.0, 2.0, 3.0, 4.0, 5.0]}, schema=schema))
et = ext.load_table(f"{nsA}.temperature_quotidienne")
adm_s3 = boto3.client("s3", endpoint_url=RGW, region_name="us-east-1", aws_access_key_id=os.environ["AK"], aws_secret_access_key=os.environ["SK"], config=Config(s3={"addressing_style": "path"}))
def count():
    n = 0
    for p in adm_s3.get_paginator("list_objects_v2").paginate(Bucket="graal-iceberg"): n += len(p.get("Contents", []))
    return n
before = count(); ml = et.metadata_location
r = requests.post(f"{LK}/catalog/v1/{prefix}/namespaces/{nsA}/register", headers=H(adm), json={"name": "temperature_quotidienne", "metadata-location": ml})
ok("register of a table written outside Lakekeeper (metadata-location of the 'JDBC')", r.status_code == 200, r.text[:200])
reg = cat.load_table(f"{nsA}.temperature_quotidienne")
ok("registered table: same current snapshot, same rows (read by user A, vended credentials)",
   reg.current_snapshot().snapshot_id == et.current_snapshot().snapshot_id and len(reg.scan().to_arrow()) == 5, reg.current_snapshot().snapshot_id)
ok("number of objects in the bucket unchanged by register", count() == before, f"{before} → {count()}")
r = requests.delete(f"{LK}/catalog/v1/{prefix}/namespaces/{nsA}/tables/temperature_quotidienne?purgeRequested=false", headers=H(adm))
ok("deregistration without purge: objects intact", r.status_code in (200, 204) and count() == before, r.status_code)
ok("the 'JDBC' still reads the table after deregistration", len(ext.load_table(f"{nsA}.temperature_quotidienne").scan().to_arrow()) == 5)
ko = [r for r in res if r[1] != "OK"]
print(f"{len(res) - len(ko)}/{len(res)} compliant" + (" — MISMATCHES: " + "; ".join(r[0] for r in ko) if ko else ""))
sys.exit(1 if ko else 0)
