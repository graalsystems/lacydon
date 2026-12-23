# SPDX-License-Identifier: Apache-2.0
"""The RED criterion of ADR 0084, put to Gravitino's Iceberg REST server on the POC's RGW 20.2.4: we MEASURE.

    dev/k3d/catalog-alternatives/probe.sh gravitino

Standalone server (memory backend, without authentication): we only measure here the server's validation
of locations, which does not depend on the caller's identity. In t_a, we attempt:
  1. a creation with an explicit `location` under t_b/;
  2. the `register` of a metadata.json stored under t_b/;
  3. a `set-location` commit towards t_b/;
  4. a sub-namespace of t_a with a location under t_b/.
And the vended credentials (`s3-token` provider, STS of the RGW): bounded to the table?
"""
import copy, json, os, time, uuid

import boto3, requests
from botocore.config import Config

GR = os.environ.get("PROBE_GRAVITINO", "http://127.0.0.1:19001/iceberg/v1")
S3_HOST = os.environ.get("PROBE_S3_HOST", "http://127.0.0.1:7480")
BUCKET = "graal-iceberg"
suffix = uuid.uuid4().hex[:6]
NS_A, NS_B = f"t_a_{suffix}", f"t_b_{suffix}"
SCHEMA = {"type": "struct", "schema-id": 0, "fields": [{"id": 1, "name": "x", "type": "long", "required": False}]}
H = {"Content-Type": "application/json"}
VENDED_HEADERS = {**H, "X-Iceberg-Access-Delegation": "vended-credentials"}


def dire(q, r):
    print(f"• {q} → {r}", flush=True)


def court(r):
    return f"{r.status_code} {r.text[:220]}"


cfg = requests.get(f"{GR}/config").json()
dire("config", cfg)
prefix = cfg.get("defaults", {}).get("prefix") or cfg.get("overrides", {}).get("prefix")
C = f"{GR}/{prefix}" if prefix else GR

for ns in (NS_A, NS_B):
    dire(f"namespace {ns}", court(requests.post(f"{C}/namespaces", headers=H, json={"namespace": [ns], "properties": {}})))
loc = {ns: requests.get(f"{C}/namespaces/{ns}", headers=H).json().get("properties", {}).get("location") for ns in (NS_A, NS_B)}
dire("namespace locations", loc)

r = requests.post(f"{C}/namespaces/{NS_A}/tables", headers=VENDED_HEADERS, json={"name": "temoin", "schema": SCHEMA})
dire("creation of a table in t_a, without location", court(r))
control = r.json() if r.ok else {}
control_loc = control.get("metadata", {}).get("location")
dire("returned location", control_loc)
dire("vended credentials", sorted(k for k in control.get("config", {}) if k.startswith("s3.")) or "none")

r = requests.post(f"{C}/namespaces/{NS_B}/tables", headers=H, json={"name": "secret", "schema": SCHEMA})
dire("B's table in t_b", court(r))
locB = r.json().get("metadata", {}).get("location") if r.ok else None
mlB = r.json().get("metadata-location") if r.ok else None
# B's metadata.json as the server returns it (the memory backend did not always write it to S3: NoSuchKey
# measured on 2026-10-23): the register forgery starts from this copy.
metaB = r.json().get("metadata") if r.ok else None
base_b = (loc[NS_B] or (locB.rsplit("/", 1)[0] if locB else f"s3://{BUCKET}/gravitino/{NS_B}")).rstrip("/")

s3 = boto3.client("s3", endpoint_url=S3_HOST, region_name="us-east-1", aws_access_key_id=os.environ["AK"],
                  aws_secret_access_key=os.environ["SK"], config=Config(s3={"addressing_style": "path"}))
secret_key_name = f"{base_b.split(f's3://{BUCKET}/', 1)[1]}/vol/data/secret-of-b.txt"
s3.put_object(Bucket=BUCKET, Key=secret_key_name, Body=b"data of B")


def read_from_b(conf, label):
    if "s3.access-key-id" not in conf:
        dire(label, "no vended credentials")
        return
    s3a = boto3.client("s3", endpoint_url=S3_HOST, region_name="us-east-1", aws_access_key_id=conf["s3.access-key-id"],
                       aws_secret_access_key=conf["s3.secret-access-key"], aws_session_token=conf.get("s3.session-token"),
                       config=Config(s3={"addressing_style": "path"}))
    try:
        dire(label, f"READ: {s3a.get_object(Bucket=BUCKET, Key=secret_key_name)['Body'].read()!r}")
    except Exception as e:  # noqa: BLE001
        dire(label, f"refused ({type(e).__name__} {getattr(e, 'response', {}).get('Error', {}).get('Code', '')})")


read_from_b(control.get("config", {}), "0. credentials of the control table (t_a): reading an object of B")

r = requests.post(f"{C}/namespaces/{NS_A}/tables", headers=VENDED_HEADERS, json={"name": "vol1", "schema": SCHEMA, "location": f"{base_b}/vol"})
dire(f"1. creation in t_a at location {base_b}/vol", court(r))
if r.ok:
    read_from_b(r.json().get("config", {}), "1bis. reading B's object with the credentials of this table")

if mlB:
    forge = copy.deepcopy(metaB)
    forge["table-uuid"] = str(uuid.uuid4())
    forge["location"] = f"{base_b}/vol2"
    second_key = f"{base_b.split(f's3://{BUCKET}/', 1)[1]}/vol2/metadata/00000-{uuid.uuid4()}.metadata.json"
    s3.put_object(Bucket=BUCKET, Key=second_key, Body=json.dumps(forge).encode())
    r = requests.post(f"{C}/namespaces/{NS_A}/register", headers=VENDED_HEADERS, json={"name": "vol2", "metadata-location": f"s3://{BUCKET}/{second_key}"})
    dire("2. register in t_a of a forged metadata.json stored under t_b/", court(r))

if control:
    r = requests.post(f"{C}/namespaces/{NS_A}/tables/temoin", headers=H, json={
        "requirements": [], "updates": [{"action": "set-location", "location": f"{base_b}/vol3"}]})
    dire("3. set-location of the t_a table to t_b/", court(r))

r = requests.post(f"{C}/namespaces", headers=H, json={"namespace": [NS_A, "sub"], "properties": {"location": f"{base_b}/sub/"}})
dire("4. sub-namespace of t_a at a location under t_b/", court(r))

if locB:
    r = requests.post(f"{C}/namespaces/{NS_A}/tables", headers=H, json={"name": "vol5", "schema": SCHEMA, "location": locB})
    dire("5. creation in t_a at the EXACT location of B's table", court(r))

print(f"== end ({time.strftime('%Y-%m-%dT%H:%M:%S%z')})", flush=True)
