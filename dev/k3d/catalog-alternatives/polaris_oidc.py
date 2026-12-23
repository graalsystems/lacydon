# SPDX-License-Identifier: Apache-2.0
"""Polaris behind a SINGLE issuer (graal-api, imitated by issuer_mock.py): the blocker "one Keycloak realm per
tenant, created on the fly" of ADR 0084 §2, put to Polaris. We MEASURE.

    dev/k3d/catalog-alternatives/probe.sh polaris-oidc

Polaris in `mixed`: `root` stays internal (bootstrap), users come from the issuer. Questions:
  1. is a `<tenant>~<id>` subject (graal-api's format) an accepted principal name?
  2. does A's token, role carried by the token, read t_a and not t_b?
  3. a token whose principal does not exist in Polaris: what does it answer?
  4. does a tenant created AFTER startup work without a restart?
  5. a token that claims a role the principal did not receive: does it get it?
"""
import os, time, uuid

import requests

PO = os.environ.get("PROBE_POLARIS", "http://127.0.0.1:18181")
ISS_HOST = os.environ.get("PROBE_ISSUER_HOST", "http://127.0.0.1:18555/iceberg/oidc")
REALM = {"Polaris-Realm": "POLARIS"}
suffix = uuid.uuid4().hex[:6]
CAT = f"oidc_{suffix}"
SCHEMA = {"type": "struct", "schema-id": 0, "fields": [{"id": 1, "name": "x", "type": "long", "required": False}]}


def dire(q, r):
    print(f"• {q} → {r}", flush=True)


def court(r):
    return f"{r.status_code} {r.text[:200]}"


def H(t):
    return {"Authorization": f"Bearer {t}", "Content-Type": "application/json", **REALM}


def token(sub, roles=()):
    return requests.get(f"{ISS_HOST.rsplit('/iceberg/oidc', 1)[0]}/mint/{sub}",
                        params={"aud": "polaris", "roles": ",".join(f"PRINCIPAL_ROLE:{r}" for r in roles)}).json()["access_token"]


r = requests.post(f"{PO}/api/catalog/v1/oauth/tokens", headers=REALM, data={
    "grant_type": "client_credentials", "client_id": "root", "client_secret": os.environ["PROBE_POLARIS_ROOT_SECRET"],
    "scope": "PRINCIPAL_ROLE:ALL"})
dire("root (internal, mixed mode) obtains a token", r.status_code)
admin = r.json()["access_token"]
M, C = f"{PO}/api/management/v1", f"{PO}/api/catalog/v1/{CAT}"
storage = {"storageType": "S3", "allowedLocations": ["s3://graal-iceberg/"], "roleArn": "arn:aws:iam:::role/graal-iceberg-tenant",
           "region": "us-east-1", "endpoint": "http://127.0.0.1:7480", "endpointInternal": "http://10.231.77.10:7480",
           "stsEndpoint": "http://10.231.77.10:7480", "pathStyleAccess": True, "kmsUnavailable": True}
dire(f"catalogue {CAT}", requests.post(f"{M}/catalogs", headers=H(admin), json={"catalog": {
    "name": CAT, "type": "INTERNAL", "properties": {"default-base-location": f"s3://graal-iceberg/{CAT}/"},
    "storageConfigInfo": storage}}).status_code)


def tenant_name(loc, user):
    """What graal-api's projection would do at POST /tenants: namespace, roles, principal, grants."""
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


nsA, subA, p = tenant_name("energie-demo", "u-a")
dire(f"1. principal named '{subA}' (graal-api format)", court(p))
nsB, subB, _ = tenant_name("other", "u-b")

tA = token(subA, [f"pr_{nsA}"])
dire(f"2. A's token (role pr_{nsA} in the token): creation of a table in {nsA}",
     court(requests.post(f"{C}/namespaces/{nsA}/tables", headers=H(tA), json={"name": "t1", "schema": SCHEMA})))
dire(f"2bis. A's token: list of the tables of {nsB}", court(requests.get(f"{C}/namespaces/{nsB}/tables", headers=H(tA))))
dire("2ter. A's token without a role in the token: list of the tables of its namespace",
     court(requests.get(f"{C}/namespaces/{nsA}/tables", headers=H(token(subA)))))

dire("3. token of a subject unknown to Polaris (fantome~u-x): list of namespaces",
     court(requests.get(f"{C}/namespaces", headers=H(token("fantome~u-x", ["pr_t_energie_demo"])))))

nsC, subC, _ = tenant_name(f"new-{suffix}", "u-c")
dire(f"4. tenant created on the fly ({nsC}), token of its user, without restart: creation of a table",
     court(requests.post(f"{C}/namespaces/{nsC}/tables", headers=H(token(subC, [f"pr_{nsC}"])), json={"name": "t1", "schema": SCHEMA})))

dire(f"5. A's token that CLAIMS pr_{nsB} (not received): list of the tables of {nsB}",
     court(requests.get(f"{C}/namespaces/{nsB}/tables", headers=H(token(subA, [f"pr_{nsA}", f"pr_{nsB}"])))))

dire("6. A's token with PRINCIPAL_ROLE:ALL (roles not named): creation of a table in its namespace",
     court(requests.post(f"{C}/namespaces/{nsA}/tables", headers=H(token(subA, ["ALL"])), json={"name": "t_all", "schema": SCHEMA})))
dire(f"6bis. A's token with PRINCIPAL_ROLE:ALL: list of the tables of {nsB}",
     court(requests.get(f"{C}/namespaces/{nsB}/tables", headers=H(token(subA, ["ALL"])))))
# graal-api administers Polaris under its OWN token (sub graal-api): principal created by root, service_admin role.
p = requests.post(f"{M}/principals", headers=H(admin), json={"principal": {"name": "graal-api"}})
g = requests.put(f"{M}/principals/graal-api/principal-roles", headers=H(admin), json={"principalRole": {"name": "service_admin"}})
dire("7. graal-api principal + service_admin role (by root)", f"{p.status_code} {g.status_code}")
tG = token("graal-api", ["ALL"])
dire("7bis. OIDC token of graal-api: creation of a principal", court(requests.post(f"{M}/principals", headers=H(tG), json={"principal": {"name": f"x~{suffix}"}})))
dire("7ter. OIDC token of graal-api: list of the catalog namespaces", court(requests.get(f"{C}/namespaces", headers=H(tG))))
dire("7quater. OIDC token of graal-api: grant on a catalog role", court(requests.put(f"{M}/catalogs/{CAT}/catalog-roles/cr_{nsA}/grants", headers=H(tG),
     json={"grant": {"type": "namespace", "namespace": [nsA], "privilege": "TABLE_LIST"}})))

print(f"== end ({time.strftime('%Y-%m-%dT%H:%M:%S%z')})", flush=True)
