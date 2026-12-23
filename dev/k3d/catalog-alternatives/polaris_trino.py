# SPDX-License-Identifier: Apache-2.0
"""Bootstrap of the Trino 483 probe on Polaris: `graal` catalog, t_a and t_b namespaces, `trino` principal
(management of the catalog content, like Trino's platform principal). Writes on standard output the
principal's `<clientId>:<clientSecret>`, which probe.sh passes to Trino without displaying it.

    dev/k3d/catalog-alternatives/probe.sh polaris-trino
"""
import os, sys

import requests

PO = os.environ.get("PROBE_POLARIS", "http://127.0.0.1:18181")
REALM = {"Polaris-Realm": "POLARIS"}
S3_NET = "http://10.231.77.10:7480"


def H(t):
    return {"Authorization": f"Bearer {t}", "Content-Type": "application/json", **REALM}


admin = requests.post(f"{PO}/api/catalog/v1/oauth/tokens", headers=REALM, data={
    "grant_type": "client_credentials", "client_id": "root", "client_secret": os.environ["PROBE_POLARIS_ROOT_SECRET"],
    "scope": "PRINCIPAL_ROLE:ALL"}).json()["access_token"]
M, C = f"{PO}/api/management/v1", f"{PO}/api/catalog/v1/graal"
# Trino purges on DROP TABLE: refused by default ("DROP_WITH_PURGE_ENABLED", measured on 2026-10-23).
r = requests.post(f"{M}/catalogs", headers=H(admin), json={"catalog": {
    "name": "graal", "type": "INTERNAL",
    "properties": {"default-base-location": "s3://graal-iceberg/graal/", "polaris.config.drop-with-purge.enabled": "true"},
    "storageConfigInfo": {"storageType": "S3", "allowedLocations": ["s3://graal-iceberg/"], "roleArn": "arn:aws:iam:::role/graal-iceberg-tenant",
                          "region": "us-east-1", "endpoint": S3_NET, "stsEndpoint": S3_NET, "pathStyleAccess": True, "kmsUnavailable": True}}})
print(f"catalogue graal : {r.status_code}", file=sys.stderr)
for ns in ("t_a", "t_b"):
    requests.post(f"{C}/namespaces", headers=H(admin), json={"namespace": [ns], "properties": {}})
cred = requests.post(f"{M}/principals", headers=H(admin), json={"principal": {"name": "trino"}}).json()["credentials"]
requests.post(f"{M}/principal-roles", headers=H(admin), json={"principalRole": {"name": "pr_trino"}})
requests.put(f"{M}/principals/trino/principal-roles", headers=H(admin), json={"principalRole": {"name": "pr_trino"}})
requests.post(f"{M}/catalogs/graal/catalog-roles", headers=H(admin), json={"catalogRole": {"name": "cr_trino"}})
requests.put(f"{M}/principal-roles/pr_trino/catalog-roles/graal", headers=H(admin), json={"catalogRole": {"name": "cr_trino"}})
g = requests.put(f"{M}/catalogs/graal/catalog-roles/cr_trino/grants", headers=H(admin),
                 json={"grant": {"type": "catalog", "privilege": "CATALOG_MANAGE_CONTENT"}})
print(f"principal trino, CATALOG_MANAGE_CONTENT : {g.status_code}", file=sys.stderr)
print(f"{cred['clientId']}:{cred['clientSecret']}")
