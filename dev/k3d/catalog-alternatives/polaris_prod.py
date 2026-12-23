# SPDX-License-Identifier: Apache-2.0
"""Polaris 1.8.0 in the configuration the chart will render (ADR 0087): we MEASURE:

    dev/k3d/catalog-alternatives/probe.sh polaris-prod

- PostgreSQL persistence (`relational-jdbc`), schema created in advance, bootstrap with the administration tool;
- EXTERNAL authentication ONLY: no Polaris secret anywhere, graal-api administers it under the
  `root` principal with a token it signs itself (issuer imitated by issuer_mock.py);
- the projection of graal's RBAC as graal-api will write it: per tenant, three catalog roles
  (read, edit, delete) on `t_<tenant>`, three principal roles, `<tenant>~<id>` principals
  that receive the roles of their permissions;
- the `trino-catalog` platform principal.
Each line says what is OBSERVED.
"""
import os, time, uuid

import requests

PO = os.environ.get("PROBE_POLARIS", "http://127.0.0.1:18181")
ISS_HOST = "http://127.0.0.1:18555"
CAT = "graal"
SCHEMA = {"type": "struct", "schema-id": 0, "fields": [{"id": 1, "name": "x", "type": "long", "required": False}]}
PRIVILEGES = {
    "read": ["NAMESPACE_LIST", "NAMESPACE_READ_PROPERTIES", "TABLE_READ_DATA", "VIEW_READ_PROPERTIES"],
    "edit": ["NAMESPACE_CREATE", "TABLE_CREATE", "TABLE_WRITE_DATA", "VIEW_CREATE", "VIEW_WRITE_PROPERTIES"],
    "delete": ["TABLE_DROP", "VIEW_DROP"],
}
STEP = os.environ.get("PROBE_STEP", "1")


def dire(q, r):
    print(f"• {q} → {r}", flush=True)


def court(r):
    return f"{r.status_code} {r.text[:200]}"


def token(sub):
    return requests.get(f"{ISS_HOST}/mint/{sub}", params={"aud": "polaris", "roles": "PRINCIPAL_ROLE:ALL"}).json()["access_token"]


def H(t):
    return {"Authorization": f"Bearer {t}", "Content-Type": "application/json"}


root = token("root")
M, C = f"{PO}/api/management/v1", f"{PO}/api/catalog/v1/{CAT}"

if STEP == "2":
    # After restarting the Polaris container: the state is in PostgreSQL.
    dire("after restart: graal catalog", requests.get(f"{M}/catalogs/{CAT}", headers=H(root)).status_code)
    dire("after restart: tables of t_energie_demo (A's token)",
         court(requests.get(f"{C}/namespaces/t_energie_demo/tables", headers=H(token("energie-demo~u-a")))))
    dire("internal root token (client_credentials) in external mode", court(requests.post(
        f"{PO}/api/catalog/v1/oauth/tokens", data={"grant_type": "client_credentials", "client_id": "root", "client_secret": "x", "scope": "PRINCIPAL_ROLE:ALL"})))
    raise SystemExit(0)

dire("OIDC token of graal-api under the root principal (bootstrapped by the tool): list of catalogs",
     court(requests.get(f"{M}/catalogs", headers=H(root))))
storage = {"storageType": "S3", "allowedLocations": ["s3://graal-iceberg/"], "roleArn": "arn:aws:iam:::role/graal-iceberg-tenant",
           "region": "us-east-1", "endpoint": "http://127.0.0.1:7480", "endpointInternal": "http://10.231.77.10:7480",
           "stsEndpoint": "http://10.231.77.10:7480", "pathStyleAccess": True, "kmsUnavailable": True}
r = requests.post(f"{M}/catalogs", headers=H(root), json={"catalog": {
    "name": CAT, "type": "INTERNAL",
    "properties": {"default-base-location": "s3://graal-iceberg/", "polaris.config.drop-with-purge.enabled": "true"},
    "storageConfigInfo": storage}})
dire("graal catalog, base s3://graal-iceberg/ (the namespaces fall on t_<tenant>/)", court(r))
dire("catalog roles created by default", [x["name"] for x in requests.get(f"{M}/catalogs/{CAT}/catalog-roles", headers=H(root)).json().get("roles", [])])


def tenant_name(loc):
    ns = f"t_{loc.replace('-', '_')}"
    requests.post(f"{C}/namespaces", headers=H(root), json={"namespace": [ns], "properties": {"graal.tenant": loc}})
    for right, privs in PRIVILEGES.items():
        cr, pr = f"{ns}__{right}", f"{ns}__{right}"
        requests.post(f"{M}/catalogs/{CAT}/catalog-roles", headers=H(root), json={"catalogRole": {"name": cr}})
        for p in privs:
            requests.put(f"{M}/catalogs/{CAT}/catalog-roles/{cr}/grants", headers=H(root),
                         json={"grant": {"type": "namespace", "namespace": [ns], "privilege": p}})
        requests.post(f"{M}/principal-roles", headers=H(root), json={"principalRole": {"name": pr}})
        requests.put(f"{M}/principal-roles/{pr}/catalog-roles/{CAT}", headers=H(root), json={"catalogRole": {"name": cr}})
    return ns


def member(loc, user, rights):
    ns, sub = f"t_{loc.replace('-', '_')}", f"{loc}~{user}"
    requests.post(f"{M}/principals", headers=H(root), json={"principal": {"name": sub}})
    for right in rights:
        requests.put(f"{M}/principals/{sub}/principal-roles", headers=H(root), json={"principalRole": {"name": f"{ns}__{right}"}})
    return sub


nsA = tenant_name("energie-demo")
nsB = tenant_name("other")
dire("namespace t_energie_demo: location", requests.get(f"{C}/namespaces/{nsA}", headers=H(root)).json().get("properties", {}).get("location"))
reader = member("energie-demo", "reader", ["read"])
publisher = member("energie-demo", "u-a", ["read", "edit"])
owner = member("energie-demo", "owner", ["read", "edit", "delete"])
tL, tE, tP = token(reader), token(publisher), token(owner)

dire("editor: creation of a table", court(requests.post(f"{C}/namespaces/{nsA}/tables", headers=H(tE), json={"name": "ventes", "schema": SCHEMA})))
dire("grants set by default on the created table (catalog roles)", {
    x["name"]: [g for g in requests.get(f"{M}/catalogs/{CAT}/catalog-roles/{x['name']}/grants", headers=H(root)).json().get("grants", [])
                if g.get("type") == "table"]
    for x in requests.get(f"{M}/catalogs/{CAT}/catalog-roles", headers=H(root)).json().get("roles", [])})
dire("reader: list of tables", court(requests.get(f"{C}/namespaces/{nsA}/tables", headers=H(tL))))
dire("reader: loading of the table", requests.get(f"{C}/namespaces/{nsA}/tables/ventes", headers=H(tL)).status_code)
dire("reader: creation of a table (refusal expected)", requests.post(f"{C}/namespaces/{nsA}/tables", headers=H(tL), json={"name": "x", "schema": SCHEMA}).status_code)
dire("editor: DROP of the table (refusal expected)", requests.delete(f"{C}/namespaces/{nsA}/tables/ventes", headers=H(tE)).status_code)
dire("editor: graal.tenant property of the namespace rewritten (refusal expected)", requests.post(
    f"{C}/namespaces/{nsA}/properties", headers=H(tE), json={"removals": [], "updates": {"graal.tenant": "other"}}).status_code)
dire("editor: sub-namespace p_x", court(requests.post(f"{C}/namespaces", headers=H(tE), json={"namespace": [nsA, "p_x"], "properties": {}})))
dire("editor: table in the sub-namespace", requests.post(f"{C}/namespaces/{nsA}%1Fp_x/tables", headers=H(tE), json={"name": "y", "schema": SCHEMA}).status_code)
dire("owner: DROP of the table", requests.delete(f"{C}/namespaces/{nsA}/tables/ventes", headers=H(tP)).status_code)
dire("editor: list of the tables of t_other (refusal expected)", requests.get(f"{C}/namespaces/{nsB}/tables", headers=H(tE)).status_code)
dire("editor: list of namespaces (filtered?)", court(requests.get(f"{C}/namespaces", headers=H(tE))))
dire("principal roles of the editor", [x["name"] for x in requests.get(f"{M}/principals/{publisher}/principal-roles", headers=H(root)).json().get("roles", [])])
dire("principals of the role t_energie_demo__edit", court(requests.get(f"{M}/principal-roles/{nsA}__edit/principals", headers=H(root))))
r = requests.delete(f"{M}/principals/{publisher}/principal-roles/{nsA}__edit", headers=H(root))
dire("removal of the edit role from the editor", r.status_code)
dire("editor, after removal: creation of a table (refusal expected)",
     requests.post(f"{C}/namespaces/{nsA}/tables", headers=H(token(publisher)), json={"name": "z", "schema": SCHEMA}).status_code)

# Trino: platform principal.
requests.post(f"{M}/principals", headers=H(root), json={"principal": {"name": "trino-catalog"}})
requests.post(f"{M}/principal-roles", headers=H(root), json={"principalRole": {"name": "graal_trino"}})
requests.put(f"{M}/principals/trino-catalog/principal-roles", headers=H(root), json={"principalRole": {"name": "graal_trino"}})
requests.post(f"{M}/catalogs/{CAT}/catalog-roles", headers=H(root), json={"catalogRole": {"name": "graal_trino"}})
requests.put(f"{M}/principal-roles/graal_trino/catalog-roles/{CAT}", headers=H(root), json={"catalogRole": {"name": "graal_trino"}})
g = requests.put(f"{M}/catalogs/{CAT}/catalog-roles/graal_trino/grants", headers=H(root), json={"grant": {"type": "catalog", "privilege": "CATALOG_MANAGE_CONTENT"}})
dire("trino-catalog : CATALOG_MANAGE_CONTENT", g.status_code)
dire("trino-catalog: list of namespaces", court(requests.get(f"{C}/namespaces", headers=H(token("trino-catalog")))))
dire("trino-catalog: creation of a principal (refusal expected)",
     requests.post(f"{M}/principals", headers=H(token("trino-catalog")), json={"principal": {"name": "pirate"}}).status_code)
dire("user: creation of a principal (refusal expected)",
     requests.post(f"{M}/principals", headers=H(tP), json={"principal": {"name": "pirate2"}}).status_code)
dire("user: adds a role to themselves (refusal expected)",
     requests.put(f"{M}/principals/{reader}/principal-roles", headers=H(tL), json={"principalRole": {"name": f"{nsA}__delete"}}).status_code)
print(f"== end ({time.strftime('%Y-%m-%dT%H:%M:%S%z')})", flush=True)
