# SPDX-License-Identifier: Apache-2.0
"""Le pont OPA de la sonde (politiques de deploy/graal/files/opa-bridge, montées comme le ConfigMap) :
impersonation par graal-api (règle de graal), droits de l'utilisateur de session lus dans Lakekeeper,
filtrage des schémas (critère 4, côté décision)."""
import requests, json
OPA = "http://10.231.77.50:8181/v1/data/trino"
def allow(user, op, resource=None, original="graal-api"):
    inp = {"input": {"context": {"identity": {"user": user, "groups": []}, "softwareStack": {"trinoVersion": "483"}},
                     "action": {"operation": op, "resource": resource or {}}}}
    return requests.post(OPA + "/allow", json=inp).json().get("result")
def batch(user, op, resources):
    inp = {"input": {"context": {"identity": {"user": user, "groups": []}, "softwareStack": {"trinoVersion": "483"}},
                     "action": {"operation": op, "filterResources": resources}}}
    return requests.post(OPA + "/batch", json=inp).json().get("result")
A = "energie-demo~u-a"
out = {}
out["ImpersonateUser graal-api → utilisateur de locataire"] = allow("graal-api", "ImpersonateUser", {"user": {"user": A}})
out["ImpersonateUser graal-api → graal-api (refusé)"] = allow("graal-api", "ImpersonateUser", {"user": {"user": "graal-api"}})
out["ImpersonateUser par un autre que graal-api (refusé)"] = allow(A, "ImpersonateUser", {"user": {"user": "autre~u-b"}})
out["A : AccessCatalog iceberg"] = allow(A, "AccessCatalog", {"catalog": {"name": "iceberg"}})
out["A : SelectFromColumns iceberg.t_energie_demo.preuve_lakekeeper"] = allow(A, "SelectFromColumns", {"table": {"catalogName": "iceberg", "schemaName": "t_energie_demo", "tableName": "preuve_lakekeeper", "columns": ["jour"]}})
out["A : SelectFromColumns iceberg.t_autre.x (refusé)"] = allow(A, "SelectFromColumns", {"table": {"catalogName": "iceberg", "schemaName": "t_autre", "tableName": "x", "columns": ["a"]}})
out["A : FilterSchemas [t_energie_demo, t_autre, t_nouveau_locataire] → indices permis"] = batch(A, "FilterSchemas", [{"schema": {"catalogName": "iceberg", "schemaName": s}} for s in ["t_energie_demo", "t_autre", "t_nouveau_locataire"]])
out["A : catalogue non géré `system`.runtime (défaut du pont)"] = allow(A, "AccessCatalog", {"catalog": {"name": "system"}})
out["A : catalogue non géré `postgres` (refusé)"] = allow(A, "AccessCatalog", {"catalog": {"name": "postgres"}})
print(json.dumps(out, ensure_ascii=False, indent=1))
