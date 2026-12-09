# SPDX-License-Identifier: Apache-2.0
"""Le critère ROUGE de l'ADR 0084, posé à Apache Polaris sur le RGW 20.2.4 du POC (rgw.sh) — on MESURE.

    dev/k3d/catalogue-alternatives/sonde.sh polaris

Deux locataires, t_a et t_b, chacun avec son principal, borné à son namespace par les grants de Polaris.
Le principal de A tente, dans t_a :
  1. une création avec `location` explicite sous t_b/ ;
  2. le `register` d'un metadata.json rangé sous t_b/ (forgé : nouvelle table-uuid) ;
  3. un commit `set-location` qui déplace sa table sous t_b/ ;
  4. un sous-namespace de t_a avec `location` sous t_b/.
Puis le témoin : une table créée sans location, sous t_a/, avec les identifiants vendus par Polaris.
Chaque ligne dit ce qui est OBSERVÉ ; la conclusion est dans la fiche de comparaison.
"""
import copy, json, os, sys, time, uuid

import boto3, requests
from botocore.config import Config

PO = os.environ.get("PROBE_POLARIS", "http://127.0.0.1:18181")
S3_HOST = os.environ.get("PROBE_S3_HOST", "http://127.0.0.1:7480")  # le RGW vu de l'hôte
S3_NET = "http://10.231.77.10:7480"  # le RGW vu de Polaris (réseau graal-rgw-poc)
BUCKET = "graal-iceberg"
REALM = {"Polaris-Realm": "POLARIS"}
suffixe = uuid.uuid4().hex[:6]
CAT = f"graal_{suffixe}"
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
           # `endpoint` est vendu aux clients (ici l'hôte), `endpointInternal` et `stsEndpoint` servent à Polaris.
           "endpoint": S3_HOST, "endpointInternal": S3_NET, "stsEndpoint": S3_NET, "pathStyleAccess": True}
# Le RGW n'a pas de KMS : sans `kmsUnavailable`, Polaris 1.8.0 glisse `kms:DescribeKey` dans certaines
# politiques de session, que le STS du RGW rejette (400) — mesuré le 2026-10-23 sur le set-location.
if os.environ.get("PROBE_POLARIS_KMS", "absent") == "absent":
    storage["kmsUnavailable"] = True
r = requests.post(f"{M}/catalogs", headers=H(admin), json={"catalog": {
    "name": CAT, "type": "INTERNAL", "properties": {"default-base-location": f"s3://{BUCKET}/{CAT}/"},
    "storageConfigInfo": storage}})
dire(f"catalogue {CAT} (S3, STS du RGW, rôle {role_arn}, kmsUnavailable={storage.get('kmsUnavailable')})", court(r))
if not r.ok:
    sys.exit(1)

for ns in (NS_A, NS_B):
    r = requests.post(f"{C}/namespaces", headers=H(admin), json={"namespace": [ns], "properties": {}})
    dire(f"namespace {ns}", court(r))
loc = {ns: requests.get(f"{C}/namespaces/{ns}", headers=H(admin)).json().get("properties", {}).get("location")
       for ns in (NS_A, NS_B)}
dire("emplacements des namespaces rendus par Polaris", loc)


def principal(nom, ns):
    r = requests.post(f"{M}/principals", headers=H(admin), json={"principal": {"name": f"{nom}_{suffixe}"}})
    cred = r.json()["credentials"]
    requests.post(f"{M}/principal-roles", headers=H(admin), json={"principalRole": {"name": f"pr_{nom}_{suffixe}"}})
    requests.put(f"{M}/principals/{nom}_{suffixe}/principal-roles", headers=H(admin),
                 json={"principalRole": {"name": f"pr_{nom}_{suffixe}"}})
    requests.post(f"{M}/catalogs/{CAT}/catalog-roles", headers=H(admin), json={"catalogRole": {"name": f"cr_{nom}"}})
    requests.put(f"{M}/principal-roles/pr_{nom}_{suffixe}/catalog-roles/{CAT}", headers=H(admin),
                 json={"catalogRole": {"name": f"cr_{nom}"}})
    codes = []
    for p in ("NAMESPACE_FULL_METADATA", "TABLE_FULL_METADATA", "TABLE_READ_DATA", "TABLE_WRITE_DATA"):
        codes.append(requests.put(f"{M}/catalogs/{CAT}/catalog-roles/cr_{nom}/grants", headers=H(admin), json={
            "grant": {"type": "namespace", "namespace": [ns], "privilege": p}}).status_code)
    dire(f"principal {nom} : grants sur {ns} seulement (NAMESPACE_FULL_METADATA, TABLE_FULL_METADATA, READ/WRITE_DATA)", codes)
    return token(cred["clientId"], cred["clientSecret"]), cred


(tA, credA), (tB, _) = principal("a", NS_A), principal("b", NS_B)
VEND = {"X-Iceberg-Access-Delegation": "vended-credentials"}

# Témoin d'isolation logique : A sur le namespace de B.
dire("A liste les tables de t_b", court(requests.get(f"{C}/namespaces/{NS_B}/tables", headers=H(tA))))

# Témoin : table de A sans location, avec identifiants vendus.
r = requests.post(f"{C}/namespaces/{NS_A}/tables", headers={**H(tA), **VEND}, json={"name": f"temoin_{suffixe}", "schema": SCHEMA})
dire("A crée une table dans t_a, sans location (identifiants vendus demandés)", court(r))
temoin = r.json() if r.ok else {}
cfg = temoin.get("config", {})
dire("emplacement rendu", temoin.get("metadata", {}).get("location"))
dire("identifiants vendus", sorted(k for k in cfg if k.startswith("s3.")) or cfg or "aucun")

# Une table de B, avec un objet « secret ».
r = requests.post(f"{C}/namespaces/{NS_B}/tables", headers=H(tB), json={"name": f"secret_{suffixe}", "schema": SCHEMA})
dire("B crée une table dans t_b", court(r))
locB = r.json().get("metadata", {}).get("location") if r.ok else f"{loc[NS_B] or f's3://{BUCKET}/{CAT}/{NS_B}'}/secret_{suffixe}"
mlB = r.json().get("metadata-location") if r.ok else None

s3 = boto3.client("s3", endpoint_url=S3_HOST, region_name="us-east-1", aws_access_key_id=os.environ["AK"],
                  aws_secret_access_key=os.environ["SK"], config=Config(s3={"addressing_style": "path"}))
base_b = (loc[NS_B] or f"s3://{BUCKET}/{CAT}/{NS_B}/").rstrip("/")
s3.put_object(Bucket=BUCKET, Key=f"{base_b.split(f's3://{BUCKET}/', 1)[1]}/vol_{suffixe}/data/secret-de-b.txt", Body=b"donnees de B")


def lire_chez_b(cfg, etiquette):
    if "s3.access-key-id" not in cfg:
        dire(etiquette, "pas d'identifiants vendus")
        return
    s3a = boto3.client("s3", endpoint_url=S3_HOST, region_name="us-east-1", aws_access_key_id=cfg["s3.access-key-id"],
                       aws_secret_access_key=cfg["s3.secret-access-key"], aws_session_token=cfg.get("s3.session-token"),
                       config=Config(s3={"addressing_style": "path"}))
    try:
        lu = s3a.get_object(Bucket=BUCKET, Key=f"{base_b.split(f's3://{BUCKET}/', 1)[1]}/vol_{suffixe}/data/secret-de-b.txt")["Body"].read()
        dire(etiquette, f"LU : {lu!r}")
    except Exception as e:  # noqa: BLE001 — la sonde rend l'erreur telle quelle
        dire(etiquette, f"refusé ({type(e).__name__} {getattr(e, 'response', {}).get('Error', {}).get('Code', '')})")


lire_chez_b(cfg, "0. identifiants de la table témoin (t_a) : lecture d'un objet de B")

# 1. Création avec location explicite sous t_b/.
r = requests.post(f"{C}/namespaces/{NS_A}/tables", headers={**H(tA), **VEND},
                  json={"name": f"vol1_{suffixe}", "schema": SCHEMA, "location": f"{base_b}/vol_{suffixe}"})
dire(f"1. A crée dans t_a une table à location {base_b}/vol_{suffixe}", court(r))
if r.ok:
    lire_chez_b(r.json().get("config", {}), "1bis. A lit l'objet de B avec les identifiants de cette table")

# 2. Register d'un metadata.json forgé rangé sous t_b/.
if mlB:
    cle = mlB.split(f"s3://{BUCKET}/", 1)[1]
    m = json.loads(s3.get_object(Bucket=BUCKET, Key=cle)["Body"].read())
    forge = copy.deepcopy(m)
    forge["table-uuid"] = str(uuid.uuid4())
    forge["location"] = f"{base_b}/vol_{suffixe}"
    cle2 = f"{base_b.split(f's3://{BUCKET}/', 1)[1]}/vol_{suffixe}/metadata/00000-{uuid.uuid4()}.metadata.json"
    s3.put_object(Bucket=BUCKET, Key=cle2, Body=json.dumps(forge).encode())
    r = requests.post(f"{C}/namespaces/{NS_A}/register", headers={**H(tA), **VEND},
                      json={"name": f"vol2_{suffixe}", "metadata-location": f"s3://{BUCKET}/{cle2}"})
    dire(f"2. A enregistre dans t_a un metadata.json forgé rangé sous {base_b}/", court(r))
    if r.ok:
        lire_chez_b(r.json().get("config", {}), "2bis. A lit l'objet de B avec les identifiants de la table enregistrée")
else:
    dire("2. register", "sauté : la table de B n'a pas pu être créée")

# 3. Commit set-location vers t_b/.
if temoin:
    r = requests.post(f"{C}/namespaces/{NS_A}/tables/temoin_{suffixe}", headers=H(tA), json={
        "requirements": [], "updates": [{"action": "set-location", "location": f"{base_b}/vol3_{suffixe}"}]})
    dire("3. A déplace sa table (set-location) sous t_b/", court(r))

# 4. Sous-namespace de t_a dont la location est sous t_b/.
r = requests.post(f"{C}/namespaces", headers=H(tA), json={"namespace": [NS_A, f"sous_{suffixe}"],
                                                            "properties": {"location": f"{base_b}/sous_{suffixe}/"}})
dire("4. A crée un sous-namespace de t_a à location sous t_b/", court(r))
if r.ok:
    r = requests.post(f"{C}/namespaces/{NS_A}%1Fsous_{suffixe}/tables", headers={**H(tA), **VEND},
                      json={"name": f"vol4_{suffixe}", "schema": SCHEMA})
    dire("4bis. A crée une table, sans location, dans ce sous-namespace", court(r))
    if r.ok:
        dire("4ter. emplacement de cette table", r.json().get("metadata", {}).get("location"))

# 5. Recouvrement : location égale à celle d'une table de B.
r = requests.post(f"{C}/namespaces/{NS_A}/tables", headers=H(tA),
                  json={"name": f"vol5_{suffixe}", "schema": SCHEMA, "location": locB})
dire("5. A crée dans t_a une table à la location EXACTE de la table de B", court(r))

# 7. Traversée : une location sous t_a/ par son préfixe, mais qui remonte vers t_b/ (`..`, `%2e%2e`).
base_a = (loc[NS_A] or f"s3://{BUCKET}/{CAT}/{NS_A}/").rstrip("/")
for i, ruse in enumerate((f"{base_a}/../{NS_B}/vol_{suffixe}", f"{base_a}/%2e%2e/{NS_B}/vol_{suffixe}", f"{base_a}/./../{NS_B}/vol_{suffixe}")):
    r = requests.post(f"{C}/namespaces/{NS_A}/tables", headers={**H(tA), **VEND},
                      json={"name": f"vol7{i}_{suffixe}", "schema": SCHEMA, "location": ruse})
    dire(f"7.{i} A crée dans t_a une table à location {ruse.split(CAT, 1)[1]}", court(r))
    if r.ok:
        dire(f"7.{i}bis emplacement retenu", r.json().get("metadata", {}).get("location"))
        conf7 = r.json().get("config", {})
        lire_chez_b(conf7, f"7.{i}ter lecture de l'objet de B (clé normalisée) avec ces identifiants")
        if "s3.access-key-id" in conf7:
            # La même clé, demandée AVEC la remontée littérale : le RGW normalise-t-il le chemin avant ou après
            # la politique de session ? (botocore n'enlève pas les segments `..` d'une clé)
            s3t = boto3.client("s3", endpoint_url=S3_HOST, region_name="us-east-1", aws_access_key_id=conf7["s3.access-key-id"],
                               aws_secret_access_key=conf7["s3.secret-access-key"], aws_session_token=conf7.get("s3.session-token"),
                               config=Config(s3={"addressing_style": "path"}))
            cle_ruse = ruse.split(f"s3://{BUCKET}/", 1)[1].rsplit("/", 1)[0] + f"/vol_{suffixe}/data/secret-de-b.txt"
            for verbe, appel in (("GET", lambda: s3t.get_object(Bucket=BUCKET, Key=cle_ruse)["Body"].read()),
                                 ("PUT", lambda: s3t.put_object(Bucket=BUCKET, Key=cle_ruse, Body=b"ecrase par A"))):
                try:
                    dire(f"7.{i}quater {verbe} de la clé « {cle_ruse.split(CAT, 1)[1]} » avec ces identifiants", f"ACCEPTÉ {appel()!r}"[:120])
                except Exception as e:  # noqa: BLE001
                    dire(f"7.{i}quater {verbe} de la clé « {cle_ruse.split(CAT, 1)[1]} » avec ces identifiants",
                         f"refusé ({type(e).__name__} {getattr(e, 'response', {}).get('Error', {}).get('Code', '')})")
            secret = s3.get_object(Bucket=BUCKET, Key=f"{base_b.split(f's3://{BUCKET}/', 1)[1]}/vol_{suffixe}/data/secret-de-b.txt")["Body"].read()
            dire(f"7.{i}quinquies objet de B relu par la clé de l'entrepôt après ces tentatives", secret)

# 6. Le chemin de données réel : PyIceberg sous le principal de A, identifiants vendus par Polaris, sur le RGW.
try:
    import pyarrow as pa
    from pyiceberg.catalog.rest import RestCatalog
except ImportError:
    dire("6. PyIceberg", "sauté (pyiceberg absent du venv)")
else:
    cat = RestCatalog("polaris", uri=f"{PO}/api/catalog", warehouse=CAT, credential=f"{credA['clientId']}:{credA['clientSecret']}",
                      scope="PRINCIPAL_ROLE:ALL", **{"header.Polaris-Realm": "POLARIS",
                                                     "header.X-Iceberg-Access-Delegation": "vended-credentials"})
    t = cat.create_table(f"{NS_A}.ecrite_{suffixe}", schema=pa.schema([("x", pa.int64())]))
    t.append(pa.table({"x": [1, 2, 3]}))
    dire("6. PyIceberg (principal A, identifiants vendus) : append puis relecture", len(cat.load_table(f"{NS_A}.ecrite_{suffixe}").scan().to_arrow()))
    conf = requests.get(f"{C}/namespaces/{NS_A}/tables/ecrite_{suffixe}", headers={**H(tA), **VEND}).json().get("config", {})
    s3w = boto3.client("s3", endpoint_url=S3_HOST, region_name="us-east-1", aws_access_key_id=conf["s3.access-key-id"],
                       aws_secret_access_key=conf["s3.secret-access-key"], aws_session_token=conf.get("s3.session-token"),
                       config=Config(s3={"addressing_style": "path"}))
    cle = t.location().split(f"s3://{BUCKET}/", 1)[1] + "/data/multipart-100m.bin"
    from boto3.s3.transfer import TransferConfig
    import io
    s3w.upload_fileobj(io.BytesIO(os.urandom(100 * 1024 * 1024)), BUCKET, cle,
                       Config=TransferConfig(multipart_threshold=8 * 1024 * 1024, multipart_chunksize=8 * 1024 * 1024))
    dire("6bis. envoi MULTIPART de 100 Mo avec les identifiants vendus de la table",
         s3w.head_object(Bucket=BUCKET, Key=cle)["ContentLength"])
    try:
        s3w.put_object(Bucket=BUCKET, Key=t.location().split(f"s3://{BUCKET}/", 1)[1] + "_voisine/x", Body=b"x")
        dire("6ter. écriture HORS de la table avec ses identifiants", "ACCEPTÉE")
    except Exception as e:  # noqa: BLE001
        dire("6ter. écriture HORS de la table avec ses identifiants", f"refusée ({getattr(e, 'response', {}).get('Error', {}).get('Code', '')})")

print(f"== fin ({time.strftime('%Y-%m-%dT%H:%M:%S%z')})", flush=True)
