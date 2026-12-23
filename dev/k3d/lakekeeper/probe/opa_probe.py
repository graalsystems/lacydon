# SPDX-License-Identifier: Apache-2.0
"""The probe's OPA bridge (policies of deploy/graal/files/opa-bridge, mounted like the ConfigMap):
impersonation by graal-api (graal rule), rights of the session user read in Lakekeeper,
schema filtering (criterion 4, decision side)."""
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
out["ImpersonateUser graal-api → tenant user"] = allow("graal-api", "ImpersonateUser", {"user": {"user": A}})
out["ImpersonateUser graal-api → graal-api (refused)"] = allow("graal-api", "ImpersonateUser", {"user": {"user": "graal-api"}})
out["ImpersonateUser by someone other than graal-api (refused)"] = allow(A, "ImpersonateUser", {"user": {"user": "other~u-b"}})
out["A : AccessCatalog iceberg"] = allow(A, "AccessCatalog", {"catalog": {"name": "iceberg"}})
out["A : SelectFromColumns iceberg.t_energie_demo.proof_lakekeeper"] = allow(A, "SelectFromColumns", {"table": {"catalogName": "iceberg", "schemaName": "t_energie_demo", "tableName": "proof_lakekeeper", "columns": ["day"]}})
out["A: SelectFromColumns iceberg.t_other.x (refused)"] = allow(A, "SelectFromColumns", {"table": {"catalogName": "iceberg", "schemaName": "t_other", "tableName": "x", "columns": ["a"]}})
out["A : FilterSchemas [t_energie_demo, t_other, t_new_tenant] → indices permis"] = batch(A, "FilterSchemas", [{"schema": {"catalogName": "iceberg", "schemaName": s}} for s in ["t_energie_demo", "t_other", "t_new_tenant"]])
out["A: unmanaged catalog `system`.runtime (bridge default)"] = allow(A, "AccessCatalog", {"catalog": {"name": "system"}})
out["A: unmanaged catalog `postgres` (refused)"] = allow(A, "AccessCatalog", {"catalog": {"name": "postgres"}})
print(json.dumps(out, ensure_ascii=False, indent=1))
