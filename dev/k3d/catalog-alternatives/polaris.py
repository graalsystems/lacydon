# SPDX-License-Identifier: Apache-2.0
"""The RED criterion of ADR 0084, put to Apache Polaris on the POC's RGW 20.2.4 (rgw.sh): we MEASURE.

    dev/k3d/catalog-alternatives/probe.sh polaris

Two tenants, t_a and t_b, each with its principal, bounded to its namespace by Polaris's grants.
A's principal attempts, in t_a:
  1. a creation with an explicit `location` under t_b/;
  2. the `register` of a metadata.json stored under t_b/ (forged: new table-uuid);
  3. a `set-location` commit that moves its table under t_b/;
  4. a sub-namespace of t_a with `location` under t_b/.
Then the control: a table created without location, under t_a/, with the credentials vended by Polaris.
Each line says what is OBSERVED; the conclusion is in the comparison sheet.
"""
import copy, json, os, sys, time, uuid

import boto3, requests
from botocore.config import Config

PO = os.environ.get("PROBE_POLARIS", "http://127.0.0.1:18181")
S3_HOST = os.environ.get("PROBE_S3_HOST", "http://127.0.0.1:7480")  # the RGW seen from the host
S3_NET = "http://10.231.77.10:7480"  # the RGW seen from Polaris (graal-rgw-poc network)
BUCKET = "graal-iceberg"
REALM = {"Polaris-Realm": "POLARIS"}
suffix = uuid.uuid4().hex[:6]
CAT = f"graal_{suffix}"
NS_A, NS_B = "t_a", "t_b"
SCHEMA = {"type": "struct", "schema-id": 0, "fields": [{"id": 1, "name": "x", "type": "long", "required": False}]}


def dire(q, r):
    print(f"• {q} → {r}", flush=True)


def token(cid, secret):
    r = requests.post(f"{PO}/api/catalog/v1/oauth/tokens", headers=REALM, data={
        "grant_type": "client_credentials", "client_id": cid, "client_secret": secret, "scope": "PRINCIPAL_ROLE:ALL"})
    r.raise_for_status()
    return r.json()["access_token"]


def H(t):
    return {"Authorization": f"Bearer {t}", "Content-Type": "application/json", **REALM}


def court(r):
    return f"{r.status_code} {r.text[:220]}"


admin = token("root", os.environ["PROBE_POLARIS_ROOT_SECRET"])
M = f"{PO}/api/management/v1"
C = f"{PO}/api/catalog/v1/{CAT}"

role_arn = os.environ.get("PROBE_ROLE_ARN", "arn:aws:iam:::role/graal-iceberg-tenant")
storage = {"storageType": "S3", "allowedLocations": [f"s3://{BUCKET}/"], "roleArn": role_arn, "region": "us-east-1",
           # `endpoint` is vended to clients (here the host), `endpointInternal` and `stsEndpoint` are used by Polaris.
           "endpoint": S3_HOST, "endpointInternal": S3_NET, "stsEndpoint": S3_NET, "pathStyleAccess": True}
# The RGW has no KMS: without `kmsUnavailable`, Polaris 1.8.0 slips `kms:DescribeKey` into some
# session policies, which the STS of the RGW rejects (400), measured on 2026-10-23 on set-location.
if os.environ.get("PROBE_POLARIS_KMS", "absent") == "absent":
    storage["kmsUnavailable"] = True
r = requests.post(f"{M}/catalogs", headers=H(admin), json={"catalog": {
    "name": CAT, "type": "INTERNAL", "properties": {"default-base-location": f"s3://{BUCKET}/{CAT}/"},
    "storageConfigInfo": storage}})
dire(f"catalog {CAT} (S3, RGW STS, role {role_arn}, kmsUnavailable={storage.get('kmsUnavailable')})", court(r))
if not r.ok:
    sys.exit(1)

for ns in (NS_A, NS_B):
    r = requests.post(f"{C}/namespaces", headers=H(admin), json={"namespace": [ns], "properties": {}})
    dire(f"namespace {ns}", court(r))
loc = {ns: requests.get(f"{C}/namespaces/{ns}", headers=H(admin)).json().get("properties", {}).get("location")
       for ns in (NS_A, NS_B)}
dire("namespace locations returned by Polaris", loc)


def principal(item_name, ns):
    r = requests.post(f"{M}/principals", headers=H(admin), json={"principal": {"name": f"{item_name}_{suffix}"}})
    cred = r.json()["credentials"]
    requests.post(f"{M}/principal-roles", headers=H(admin), json={"principalRole": {"name": f"pr_{item_name}_{suffix}"}})
    requests.put(f"{M}/principals/{item_name}_{suffix}/principal-roles", headers=H(admin),
                 json={"principalRole": {"name": f"pr_{item_name}_{suffix}"}})
    requests.post(f"{M}/catalogs/{CAT}/catalog-roles", headers=H(admin), json={"catalogRole": {"name": f"cr_{item_name}"}})
    requests.put(f"{M}/principal-roles/pr_{item_name}_{suffix}/catalog-roles/{CAT}", headers=H(admin),
                 json={"catalogRole": {"name": f"cr_{item_name}"}})
    codes = []
    for p in ("NAMESPACE_FULL_METADATA", "TABLE_FULL_METADATA", "TABLE_READ_DATA", "TABLE_WRITE_DATA"):
        codes.append(requests.put(f"{M}/catalogs/{CAT}/catalog-roles/cr_{item_name}/grants", headers=H(admin), json={
            "grant": {"type": "namespace", "namespace": [ns], "privilege": p}}).status_code)
    dire(f"principal {item_name}: grants on {ns} only (NAMESPACE_FULL_METADATA, TABLE_FULL_METADATA, READ/WRITE_DATA)", codes)
    return token(cred["clientId"], cred["clientSecret"]), cred


(tA, credA), (tB, _) = principal("a", NS_A), principal("b", NS_B)
VENDED_HEADERS = {"X-Iceberg-Access-Delegation": "vended-credentials"}

# Logical isolation control: A on B's namespace.
dire("A lists the tables of t_b", court(requests.get(f"{C}/namespaces/{NS_B}/tables", headers=H(tA))))

# Control: A's table without location, with vended credentials.
r = requests.post(f"{C}/namespaces/{NS_A}/tables", headers={**H(tA), **VENDED_HEADERS}, json={"name": f"temoin_{suffix}", "schema": SCHEMA})
dire("A creates a table in t_a, without location (vended credentials requested)", court(r))
control = r.json() if r.ok else {}
cfg = control.get("config", {})
dire("returned location", control.get("metadata", {}).get("location"))
dire("vended credentials", sorted(k for k in cfg if k.startswith("s3.")) or cfg or "none")

# A table of B, with a "secret" object.
r = requests.post(f"{C}/namespaces/{NS_B}/tables", headers=H(tB), json={"name": f"secret_{suffix}", "schema": SCHEMA})
dire("B creates a table in t_b", court(r))
locB = r.json().get("metadata", {}).get("location") if r.ok else f"{loc[NS_B] or f's3://{BUCKET}/{CAT}/{NS_B}'}/secret_{suffix}"
mlB = r.json().get("metadata-location") if r.ok else None

s3 = boto3.client("s3", endpoint_url=S3_HOST, region_name="us-east-1", aws_access_key_id=os.environ["AK"],
                  aws_secret_access_key=os.environ["SK"], config=Config(s3={"addressing_style": "path"}))
base_b = (loc[NS_B] or f"s3://{BUCKET}/{CAT}/{NS_B}/").rstrip("/")
s3.put_object(Bucket=BUCKET, Key=f"{base_b.split(f's3://{BUCKET}/', 1)[1]}/vol_{suffix}/data/secret-of-b.txt", Body=b"data of B")


def read_from_b(cfg, label):
    if "s3.access-key-id" not in cfg:
        dire(label, "no vended credentials")
        return
    s3a = boto3.client("s3", endpoint_url=S3_HOST, region_name="us-east-1", aws_access_key_id=cfg["s3.access-key-id"],
                       aws_secret_access_key=cfg["s3.secret-access-key"], aws_session_token=cfg.get("s3.session-token"),
                       config=Config(s3={"addressing_style": "path"}))
    try:
        lu = s3a.get_object(Bucket=BUCKET, Key=f"{base_b.split(f's3://{BUCKET}/', 1)[1]}/vol_{suffix}/data/secret-of-b.txt")["Body"].read()
        dire(label, f"READ: {lu!r}")
    except Exception as e:  # noqa: BLE001 — the probe returns the error as is
        dire(label, f"refused ({type(e).__name__} {getattr(e, 'response', {}).get('Error', {}).get('Code', '')})")


read_from_b(cfg, "0. credentials of the control table (t_a): reading an object of B")

# 1. Creation with an explicit location under t_b/.
r = requests.post(f"{C}/namespaces/{NS_A}/tables", headers={**H(tA), **VENDED_HEADERS},
                  json={"name": f"vol1_{suffix}", "schema": SCHEMA, "location": f"{base_b}/vol_{suffix}"})
dire(f"1. A creates in t_a a table at location {base_b}/vol_{suffix}", court(r))
if r.ok:
    read_from_b(r.json().get("config", {}), "1bis. A reads B's object with the credentials of this table")

# 2. Register of a forged metadata.json stored under t_b/.
if mlB:
    key_name = mlB.split(f"s3://{BUCKET}/", 1)[1]
    m = json.loads(s3.get_object(Bucket=BUCKET, Key=key_name)["Body"].read())
    forge = copy.deepcopy(m)
    forge["table-uuid"] = str(uuid.uuid4())
    forge["location"] = f"{base_b}/vol_{suffix}"
    second_key = f"{base_b.split(f's3://{BUCKET}/', 1)[1]}/vol_{suffix}/metadata/00000-{uuid.uuid4()}.metadata.json"
    s3.put_object(Bucket=BUCKET, Key=second_key, Body=json.dumps(forge).encode())
    r = requests.post(f"{C}/namespaces/{NS_A}/register", headers={**H(tA), **VENDED_HEADERS},
                      json={"name": f"vol2_{suffix}", "metadata-location": f"s3://{BUCKET}/{second_key}"})
    dire(f"2. A registers in t_a a forged metadata.json stored under {base_b}/", court(r))
    if r.ok:
        read_from_b(r.json().get("config", {}), "2bis. A reads B's object with the credentials of the registered table")
else:
    dire("2. register", "skipped: B's table could not be created")

# 3. set-location commit towards t_b/.
if control:
    r = requests.post(f"{C}/namespaces/{NS_A}/tables/temoin_{suffix}", headers=H(tA), json={
        "requirements": [], "updates": [{"action": "set-location", "location": f"{base_b}/vol3_{suffix}"}]})
    dire("3. A moves its table (set-location) under t_b/", court(r))

# 4. Sub-namespace of t_a whose location is under t_b/.
r = requests.post(f"{C}/namespaces", headers=H(tA), json={"namespace": [NS_A, f"sub_{suffix}"],
                                                            "properties": {"location": f"{base_b}/sub_{suffix}/"}})
dire("4. A creates a sub-namespace of t_a at a location under t_b/", court(r))
if r.ok:
    r = requests.post(f"{C}/namespaces/{NS_A}%1Fsous_{suffix}/tables", headers={**H(tA), **VENDED_HEADERS},
                      json={"name": f"vol4_{suffix}", "schema": SCHEMA})
    dire("4bis. A creates a table, without location, in this sub-namespace", court(r))
    if r.ok:
        dire("4ter. location of this table", r.json().get("metadata", {}).get("location"))

# 5. Overlap: location equal to that of a table of B.
r = requests.post(f"{C}/namespaces/{NS_A}/tables", headers=H(tA),
                  json={"name": f"vol5_{suffix}", "schema": SCHEMA, "location": locB})
dire("5. A creates in t_a a table at the EXACT location of B's table", court(r))

# 7. Traversal: a location under t_a/ by its prefix, but that climbs back towards t_b/ (`..`, `%2e%2e`).
base_a = (loc[NS_A] or f"s3://{BUCKET}/{CAT}/{NS_A}/").rstrip("/")
for i, ruse in enumerate((f"{base_a}/../{NS_B}/vol_{suffix}", f"{base_a}/%2e%2e/{NS_B}/vol_{suffix}", f"{base_a}/./../{NS_B}/vol_{suffix}")):
    r = requests.post(f"{C}/namespaces/{NS_A}/tables", headers={**H(tA), **VENDED_HEADERS},
                      json={"name": f"vol7{i}_{suffix}", "schema": SCHEMA, "location": ruse})
    dire(f"7.{i} A creates in t_a a table at location {ruse.split(CAT, 1)[1]}", court(r))
    if r.ok:
        dire(f"7.{i}bis location retained", r.json().get("metadata", {}).get("location"))
        conf7 = r.json().get("config", {})
        read_from_b(conf7, f"7.{i}ter read of B's object (normalized key) with these credentials")
        if "s3.access-key-id" in conf7:
            # The same key, requested WITH the literal climb: does the RGW normalize the path before or after
            # the session policy? (botocore does not remove the `..` segments of a key)
            s3t = boto3.client("s3", endpoint_url=S3_HOST, region_name="us-east-1", aws_access_key_id=conf7["s3.access-key-id"],
                               aws_secret_access_key=conf7["s3.secret-access-key"], aws_session_token=conf7.get("s3.session-token"),
                               config=Config(s3={"addressing_style": "path"}))
            trick_key = ruse.split(f"s3://{BUCKET}/", 1)[1].rsplit("/", 1)[0] + f"/vol_{suffix}/data/secret-of-b.txt"
            for verb, call in (("GET", lambda: s3t.get_object(Bucket=BUCKET, Key=trick_key)["Body"].read()),
                                 ("PUT", lambda: s3t.put_object(Bucket=BUCKET, Key=trick_key, Body=b"overwritten by A"))):
                try:
                    dire(f"7.{i}quater {verb} of the key '{trick_key.split(CAT, 1)[1]}' with these credentials", f"ACCEPTED {call()!r}"[:120])
                except Exception as e:  # noqa: BLE001
                    dire(f"7.{i}quater {verb} of the key '{trick_key.split(CAT, 1)[1]}' with these credentials",
                         f"refused ({type(e).__name__} {getattr(e, 'response', {}).get('Error', {}).get('Code', '')})")
            secret = s3.get_object(Bucket=BUCKET, Key=f"{base_b.split(f's3://{BUCKET}/', 1)[1]}/vol_{suffix}/data/secret-of-b.txt")["Body"].read()
            dire(f"7.{i}quinquies B's object read back with the warehouse key after these attempts", secret)

# 6. The real data path: PyIceberg under A's principal, credentials vended by Polaris, on the RGW.
try:
    import pyarrow as pa
    from pyiceberg.catalog.rest import RestCatalog
except ImportError:
    dire("6. PyIceberg", "skipped (pyiceberg missing from the venv)")
else:
    cat = RestCatalog("polaris", uri=f"{PO}/api/catalog", warehouse=CAT, credential=f"{credA['clientId']}:{credA['clientSecret']}",
                      scope="PRINCIPAL_ROLE:ALL", **{"header.Polaris-Realm": "POLARIS",
                                                     "header.X-Iceberg-Access-Delegation": "vended-credentials"})
    t = cat.create_table(f"{NS_A}.ecrite_{suffix}", schema=pa.schema([("x", pa.int64())]))
    t.append(pa.table({"x": [1, 2, 3]}))
    dire("6. PyIceberg (principal A, vended credentials): append then read back", len(cat.load_table(f"{NS_A}.ecrite_{suffix}").scan().to_arrow()))
    conf = requests.get(f"{C}/namespaces/{NS_A}/tables/ecrite_{suffix}", headers={**H(tA), **VENDED_HEADERS}).json().get("config", {})
    s3w = boto3.client("s3", endpoint_url=S3_HOST, region_name="us-east-1", aws_access_key_id=conf["s3.access-key-id"],
                       aws_secret_access_key=conf["s3.secret-access-key"], aws_session_token=conf.get("s3.session-token"),
                       config=Config(s3={"addressing_style": "path"}))
    key_name = t.location().split(f"s3://{BUCKET}/", 1)[1] + "/data/multipart-100m.bin"
    from boto3.s3.transfer import TransferConfig
    import io
    s3w.upload_fileobj(io.BytesIO(os.urandom(100 * 1024 * 1024)), BUCKET, key_name,
                       Config=TransferConfig(multipart_threshold=8 * 1024 * 1024, multipart_chunksize=8 * 1024 * 1024))
    dire("6bis. 100 MB MULTIPART upload with the vended credentials of the table",
         s3w.head_object(Bucket=BUCKET, Key=key_name)["ContentLength"])
    try:
        s3w.put_object(Bucket=BUCKET, Key=t.location().split(f"s3://{BUCKET}/", 1)[1] + "_voisine/x", Body=b"x")
        dire("6ter. write OUTSIDE the table with its credentials", "ACCEPTED")
    except Exception as e:  # noqa: BLE001
        dire("6ter. write OUTSIDE the table with its credentials", f"refused ({getattr(e, 'response', {}).get('Error', {}).get('Code', '')})")

print(f"== end ({time.strftime('%Y-%m-%dT%H:%M:%S%z')})", flush=True)
