# SPDX-License-Identifier: Apache-2.0
"""Le critère ROUGE de l'ADR 0084, posé au serveur Iceberg REST de Gravitino sur le RGW 20.2.4 du POC — on MESURE.

    dev/k3d/catalogue-alternatives/sonde.sh gravitino

Serveur autonome (backend mémoire, sans authentification) : on ne mesure ici QUE la validation des
emplacements par le serveur, qui ne dépend pas de l'identité de l'appelant. Dans t_a, on tente :
  1. une création avec `location` explicite sous t_b/ ;
  2. le `register` d'un metadata.json rangé sous t_b/ ;
  3. un commit `set-location` vers t_b/ ;
  4. un sous-namespace de t_a à location sous t_b/.
Et les identifiants vendus (fournisseur `s3-token`, STS du RGW) : bornés à la table ?
"""
import copy, json, os, time, uuid

import boto3, requests
from botocore.config import Config

GR = os.environ.get("PROBE_GRAVITINO", "http://127.0.0.1:19001/iceberg/v1")
S3_HOST = os.environ.get("PROBE_S3_HOST", "http://127.0.0.1:7480")
BUCKET = "graal-iceberg"
suffixe = uuid.uuid4().hex[:6]
NS_A, NS_B = f"t_a_{suffixe}", f"t_b_{suffixe}"
SCHEMA = {"type": "struct", "schema-id": 0, "fields": [{"id": 1, "name": "x", "type": "long", "required": False}]}
H = {"Content-Type": "application/json"}
VEND = {**H, "X-Iceberg-Access-Delegation": "vended-credentials"}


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
dire("emplacements des namespaces", loc)

r = requests.post(f"{C}/namespaces/{NS_A}/tables", headers=VEND, json={"name": "temoin", "schema": SCHEMA})
dire("création d'une table dans t_a, sans location", court(r))
temoin = r.json() if r.ok else {}
loc_temoin = temoin.get("metadata", {}).get("location")
dire("emplacement rendu", loc_temoin)
dire("identifiants vendus", sorted(k for k in temoin.get("config", {}) if k.startswith("s3.")) or "aucun")

r = requests.post(f"{C}/namespaces/{NS_B}/tables", headers=H, json={"name": "secret", "schema": SCHEMA})
dire("table de B dans t_b", court(r))
locB = r.json().get("metadata", {}).get("location") if r.ok else None
mlB = r.json().get("metadata-location") if r.ok else None
# Le metadata.json de B tel que le serveur le rend (le backend mémoire ne l'a pas toujours écrit sur S3 : NoSuchKey
# mesuré le 2026-10-23) — la forge du register part de cette copie.
metaB = r.json().get("metadata") if r.ok else None
base_b = (loc[NS_B] or (locB.rsplit("/", 1)[0] if locB else f"s3://{BUCKET}/gravitino/{NS_B}")).rstrip("/")

s3 = boto3.client("s3", endpoint_url=S3_HOST, region_name="us-east-1", aws_access_key_id=os.environ["AK"],
                  aws_secret_access_key=os.environ["SK"], config=Config(s3={"addressing_style": "path"}))
cle_secret = f"{base_b.split(f's3://{BUCKET}/', 1)[1]}/vol/data/secret-de-b.txt"
s3.put_object(Bucket=BUCKET, Key=cle_secret, Body=b"donnees de B")


def lire_chez_b(conf, etiquette):
    if "s3.access-key-id" not in conf:
        dire(etiquette, "pas d'identifiants vendus")
        return
    s3a = boto3.client("s3", endpoint_url=S3_HOST, region_name="us-east-1", aws_access_key_id=conf["s3.access-key-id"],
                       aws_secret_access_key=conf["s3.secret-access-key"], aws_session_token=conf.get("s3.session-token"),
                       config=Config(s3={"addressing_style": "path"}))
    try:
        dire(etiquette, f"LU : {s3a.get_object(Bucket=BUCKET, Key=cle_secret)['Body'].read()!r}")
    except Exception as e:  # noqa: BLE001
        dire(etiquette, f"refusé ({type(e).__name__} {getattr(e, 'response', {}).get('Error', {}).get('Code', '')})")


lire_chez_b(temoin.get("config", {}), "0. identifiants de la table témoin (t_a) : lecture d'un objet de B")

r = requests.post(f"{C}/namespaces/{NS_A}/tables", headers=VEND, json={"name": "vol1", "schema": SCHEMA, "location": f"{base_b}/vol"})
dire(f"1. création dans t_a à location {base_b}/vol", court(r))
if r.ok:
    lire_chez_b(r.json().get("config", {}), "1bis. lecture de l'objet de B avec les identifiants de cette table")

if mlB:
    forge = copy.deepcopy(metaB)
    forge["table-uuid"] = str(uuid.uuid4())
    forge["location"] = f"{base_b}/vol2"
    cle2 = f"{base_b.split(f's3://{BUCKET}/', 1)[1]}/vol2/metadata/00000-{uuid.uuid4()}.metadata.json"
    s3.put_object(Bucket=BUCKET, Key=cle2, Body=json.dumps(forge).encode())
    r = requests.post(f"{C}/namespaces/{NS_A}/register", headers=VEND, json={"name": "vol2", "metadata-location": f"s3://{BUCKET}/{cle2}"})
    dire("2. register dans t_a d'un metadata.json forgé rangé sous t_b/", court(r))

if temoin:
    r = requests.post(f"{C}/namespaces/{NS_A}/tables/temoin", headers=H, json={
        "requirements": [], "updates": [{"action": "set-location", "location": f"{base_b}/vol3"}]})
    dire("3. set-location de la table de t_a vers t_b/", court(r))

r = requests.post(f"{C}/namespaces", headers=H, json={"namespace": [NS_A, "sous"], "properties": {"location": f"{base_b}/sous/"}})
dire("4. sous-namespace de t_a à location sous t_b/", court(r))

if locB:
    r = requests.post(f"{C}/namespaces/{NS_A}/tables", headers=H, json={"name": "vol5", "schema": SCHEMA, "location": locB})
    dire("5. création dans t_a à la location EXACTE de la table de B", court(r))

print(f"== fin ({time.strftime('%Y-%m-%dT%H:%M:%S%z')})", flush=True)
