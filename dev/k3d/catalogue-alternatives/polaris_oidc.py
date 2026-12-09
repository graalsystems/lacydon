# SPDX-License-Identifier: Apache-2.0
"""Polaris derrière un émetteur UNIQUE (graal-api, imité par emetteur.py) — le verrou « un realm Keycloak par
locataire, créé à chaud » de l'ADR 0084 §2, posé à Polaris. On MESURE.

    dev/k3d/catalogue-alternatives/sonde.sh polaris-oidc

Polaris en `mixed` : `root` reste interne (amorce), les utilisateurs viennent de l'émetteur. Questions :
  1. un sujet `<locataire>~<id>` (le format de graal-api) est-il un nom de principal accepté ?
  2. le jeton de A, rôle porté par le jeton, lit t_a et pas t_b ?
  3. un jeton dont le principal n'existe pas dans Polaris : que répond-il ?
  4. un locataire créé APRÈS le démarrage marche-t-il sans redémarrage ?
  5. un jeton qui réclame un rôle que le principal n'a pas reçu : l'obtient-il ?
"""
import os, time, uuid

import requests

PO = os.environ.get("PROBE_POLARIS", "http://127.0.0.1:18181")
ISS_HOST = os.environ.get("PROBE_ISSUER_HOST", "http://127.0.0.1:18555/iceberg/oidc")
REALM = {"Polaris-Realm": "POLARIS"}
suffixe = uuid.uuid4().hex[:6]
CAT = f"oidc_{suffixe}"
SCHEMA = {"type": "struct", "schema-id": 0, "fields": [{"id": 1, "name": "x", "type": "long", "required": False}]}


def dire(q, r):
    print(f"• {q} → {r}", flush=True)


def court(r):
    return f"{r.status_code} {r.text[:200]}"


def H(t):
    return {"Authorization": f"Bearer {t}", "Content-Type": "application/json", **REALM}


def jeton(sub, roles=()):
    return requests.get(f"{ISS_HOST.rsplit('/iceberg/oidc', 1)[0]}/mint/{sub}",
                        params={"aud": "polaris", "roles": ",".join(f"PRINCIPAL_ROLE:{r}" for r in roles)}).json()["access_token"]


r = requests.post(f"{PO}/api/catalog/v1/oauth/tokens", headers=REALM, data={
    "grant_type": "client_credentials", "client_id": "root", "client_secret": os.environ["PROBE_POLARIS_ROOT_SECRET"],
    "scope": "PRINCIPAL_ROLE:ALL"})
dire("root (interne, mode mixed) obtient un jeton", r.status_code)
admin = r.json()["access_token"]
M, C = f"{PO}/api/management/v1", f"{PO}/api/catalog/v1/{CAT}"
storage = {"storageType": "S3", "allowedLocations": ["s3://graal-iceberg/"], "roleArn": "arn:aws:iam:::role/graal-iceberg-tenant",
           "region": "us-east-1", "endpoint": "http://127.0.0.1:7480", "endpointInternal": "http://10.231.77.10:7480",
           "stsEndpoint": "http://10.231.77.10:7480", "pathStyleAccess": True, "kmsUnavailable": True}
dire(f"catalogue {CAT}", requests.post(f"{M}/catalogs", headers=H(admin), json={"catalog": {
    "name": CAT, "type": "INTERNAL", "properties": {"default-base-location": f"s3://graal-iceberg/{CAT}/"},
    "storageConfigInfo": storage}}).status_code)


def locataire(loc, user):
    """Ce que la projection de graal-api ferait à POST /tenants : namespace, rôles, principal, grants."""
    ns, sub = f"t_{loc.replace('-', '_')}", f"{loc}~{user}"
    requests.post(f"{C}/namespaces", headers=H(admin), json={"namespace": [ns], "properties": {}})
    p = requests.post(f"{M}/principals", headers=H(admin), json={"principal": {"name": sub}})
    requests.post(f"{M}/principal-roles", headers=H(admin), json={"principalRole": {"name": f"pr_{ns}"}})
    requests.put(f"{M}/principals/{sub}/principal-roles", headers=H(admin), json={"principalRole": {"name": f"pr_{ns}"}})
    requests.post(f"{M}/catalogs/{CAT}/catalog-roles", headers=H(admin), json={"catalogRole": {"name": f"cr_{ns}"}})
    requests.put(f"{M}/principal-roles/pr_{ns}/catalog-roles/{CAT}", headers=H(admin), json={"catalogRole": {"name": f"cr_{ns}"}})
    for priv in ("NAMESPACE_FULL_METADATA", "TABLE_FULL_METADATA", "TABLE_READ_DATA", "TABLE_WRITE_DATA"):
        requests.put(f"{M}/catalogs/{CAT}/catalog-roles/cr_{ns}/grants", headers=H(admin),
                     json={"grant": {"type": "namespace", "namespace": [ns], "privilege": priv}})
    return ns, sub, p


nsA, subA, p = locataire("energie-demo", "u-a")
dire(f"1. principal nommé « {subA} » (format de graal-api)", court(p))
nsB, subB, _ = locataire("autre", "u-b")

tA = jeton(subA, [f"pr_{nsA}"])
dire(f"2. jeton de A (rôle pr_{nsA} dans le jeton) : création d'une table dans {nsA}",
     court(requests.post(f"{C}/namespaces/{nsA}/tables", headers=H(tA), json={"name": "t1", "schema": SCHEMA})))
dire(f"2bis. jeton de A : liste des tables de {nsB}", court(requests.get(f"{C}/namespaces/{nsB}/tables", headers=H(tA))))
dire("2ter. jeton de A sans rôle dans le jeton : liste des tables de son namespace",
     court(requests.get(f"{C}/namespaces/{nsA}/tables", headers=H(jeton(subA)))))

dire("3. jeton d'un sujet inconnu de Polaris (fantome~u-x) : liste des namespaces",
     court(requests.get(f"{C}/namespaces", headers=H(jeton("fantome~u-x", ["pr_t_energie_demo"])))))

nsC, subC, _ = locataire(f"nouveau-{suffixe}", "u-c")
dire(f"4. locataire créé à chaud ({nsC}), jeton de son utilisateur, sans redémarrage : création d'une table",
     court(requests.post(f"{C}/namespaces/{nsC}/tables", headers=H(jeton(subC, [f"pr_{nsC}"])), json={"name": "t1", "schema": SCHEMA})))

dire(f"5. jeton de A qui RÉCLAME pr_{nsB} (non reçu) : liste des tables de {nsB}",
     court(requests.get(f"{C}/namespaces/{nsB}/tables", headers=H(jeton(subA, [f"pr_{nsA}", f"pr_{nsB}"])))))

dire("6. jeton de A avec PRINCIPAL_ROLE:ALL (rôles non nommés) : création d'une table dans son namespace",
     court(requests.post(f"{C}/namespaces/{nsA}/tables", headers=H(jeton(subA, ["ALL"])), json={"name": "t_all", "schema": SCHEMA})))
dire(f"6bis. jeton de A avec PRINCIPAL_ROLE:ALL : liste des tables de {nsB}",
     court(requests.get(f"{C}/namespaces/{nsB}/tables", headers=H(jeton(subA, ["ALL"])))))
# graal-api administre Polaris sous son PROPRE jeton (sub graal-api) : principal créé par root, rôle service_admin.
p = requests.post(f"{M}/principals", headers=H(admin), json={"principal": {"name": "graal-api"}})
g = requests.put(f"{M}/principals/graal-api/principal-roles", headers=H(admin), json={"principalRole": {"name": "service_admin"}})
dire("7. principal graal-api + rôle service_admin (par root)", f"{p.status_code} {g.status_code}")
tG = jeton("graal-api", ["ALL"])
dire("7bis. jeton OIDC de graal-api : création d'un principal", court(requests.post(f"{M}/principals", headers=H(tG), json={"principal": {"name": f"x~{suffixe}"}})))
dire("7ter. jeton OIDC de graal-api : liste des namespaces du catalogue", court(requests.get(f"{C}/namespaces", headers=H(tG))))
dire("7quater. jeton OIDC de graal-api : grant sur un rôle de catalogue", court(requests.put(f"{M}/catalogs/{CAT}/catalog-roles/cr_{nsA}/grants", headers=H(tG),
     json={"grant": {"type": "namespace", "namespace": [nsA], "privilege": "TABLE_LIST"}})))

print(f"== fin ({time.strftime('%Y-%m-%dT%H:%M:%S%z')})", flush=True)
