---
title: Notebooks shared by a team, then in production
description: "Step-by-step guide: give a project to a team through a group, open a Jupyter attached to the project, then run the notebook on its own, parameterised and scheduled, as a job."
---

**Goal**: a team of data scientists works in the same project, each in their own Jupyter or VS
Code, without copying credentials; the notebook that does the job becomes a scheduled job, without
being rewritten.

## Prerequisites

- the `Tenant Administrator` role (step 1) or `Project Owner` (step 2 onwards);
- `graalctl` connected, a project (`PROJECT_ID`), an infrastructure (`INFRA_ID`);
- workspaces enabled on your installation.

## 1. Give the project to the team, through a group

Naming people one by one does not hold beyond three. Create a group, put the team in it, give the
group a role on the project:

```bash
GROUP_ID=$(graalctl api /groups -k group -d '{"name":"data-science"}' -o json | jq -r .id)

for USER_ID in "$ALICE_ID" "$BRUNO_ID"; do          # IDs: graalctl api /users
  graalctl api -X PUT /groups/$GROUP_ID/users/$USER_ID
done

ROLE_ID=$(graalctl api /roles -q size=200 -o json \
  | jq -r '(.content? // .)[] | select(.name == "Project Contributor") | .id')
cat > assignment.json <<JSON
{ "role_id": "$ROLE_ID", "principal_type": "group", "principal_id": "$GROUP_ID",
  "resource_type": "project", "resource_id": "$PROJECT_ID" }
JSON
graalctl api /assignments -k assignment -d @assignment.json
```

If your directory is federated (SAML, LDAP, Active Directory), the groups come from it: the
assignment is set on the federated group, and a person joining or leaving is handled in the
directory.

## 2. Open a Jupyter attached to the project

```bash
cat > workspace.json <<JSON
{
  "name": "exploration-ventes",
  "type": "jupyter",
  "project_id": "$PROJECT_ID",
  "instance_type": "Standard_Development_D1_v1",
  "infrastructure_id": "$INFRA_ID"
}
JSON
WS=$(graalctl api /workspaces -k workspace -d @workspace.json -o json | jq -r .id)
graalctl api /workspaces/$WS -o json | jq '{status, public_url}'
```

The status goes from `starting` to `running`, then `public_url` gives the address. It opens behind
the same authentication as the console: no second password.

`type` is `jupyter`, `vscode`, `rstudio` or `zeppelin` to write code, `superset`, `metabase` or
`grafana` for dashboards. In the console: **Workspaces → Jupyter**, with the "Project" field.

**Attached to a project**, the workspace can be opened and modified by anyone who can modify the
project: with the assignment from step 1, the whole team has access. Without a project, only the
principals holding a role on the workspace itself can access it.

## 3. Pause in the evening, resume in the morning

A workspace consumes the project's quota as long as it runs. Stop it, the files stay:

```bash
graalctl api -X POST /workspaces/$WS/stop
graalctl api -X POST /workspaces/$WS/start     # the next day, files found as they were left
```

An AI agent can do the same (`stop_workspace`, `start_workspace`): it is reversible, so allowed by
default.

## 4. From notebook to job: run the notebook on its own

When the notebook is ready, download it from Jupyter (`rapport_ventes.ipynb`) and mark the
parameters cell: in Jupyter, add the `parameters` tag to the cell that holds the default values.

```python
# cell tagged "parameters"
region = "all"
quantite_min = 50
```

Then create a job of type `notebook`:

```bash
NB_KEY=$(graalctl libraries upload rapport_ventes.ipynb)

cat > job.json <<JSON
{
  "name": "rapport-ventes",
  "identity_id": "$IDENTITY_ID",
  "timeout_seconds": 1800,
  "max_retries": 0,
  "libraries": [{ "type": "file", "key": "$NB_KEY" }],
  "options": {
    "type": "notebook",
    "notebook": "rapport_ventes.ipynb",
    "parameters": { "region": "Bretagne", "quantite_min": 50 },
    "cell_timeout_seconds": 300,
    "experiment": "rapports",
    "instance_type": "Standard_Development_D1_v1"
  }
}
JSON
JOB_ID=$(graalctl jobs create --project "$PROJECT_ID" -f job.json -o id)
graalctl jobs run "$JOB_ID" --follow
```

- the job's `parameters` are injected into a cell added right after the one tagged `parameters`
  (the papermill convention): they replace the default values;
- the run fails if a cell raises an exception, or if it lasts longer than `cell_timeout_seconds`;
- the run's result gives the number of cells executed and the last output;
- when MLflow is enabled, the executed notebook and its HTML rendering are stored as artifacts of a
  run of the project's `experiment` experiment (`notebooks` by default): each execution keeps its
  trace;
- in a notebook run, the `graal` module is provided: `graal.read_table("ventes")`.

The [`notebook_example`](https://github.com/graalsystems/examples/tree/main/notebook_example) example
from the examples repository deploys in one command and ends on `TOTAL REVENUE 1911.0`.

## 5. Schedule the notebook

```bash
graalctl jobs schedule "$JOB_ID" "0 7 * * 1"      # every Monday at 7:00
```

## Variants

- **Dashboards for business teams**: a `superset` or `metabase` workspace attached to the project
  queries the project's SQL warehouse; your BI tool also keeps Trino's JDBC access.
- **A notebook with no file to upload**: `options.source` takes the notebook itself (nbformat 4 JSON,
  512 KiB at most) instead of `options.notebook`.
- **The notebook as a pipeline step**: see [A scheduled pipeline](/en/docs/data-platform/guides/scheduled-pipeline).

## Pitfalls

| Symptom                                          | Cause                                                                                           |
| ------------------------------------------------ | ----------------------------------------------------------------------------------------------- |
| `400 MISSING_OWNER` when creating the workspace  | You are creating it with an application token: specify `owner`, or create it with your account  |
| A colleague does not see the workspace           | The workspace is not attached to the project, or their group has no role that modifies the project |
| The job's parameters have no effect              | No cell has the `parameters` tag                                                                |
| `501 feature_disabled` on the job                | The `notebook` type has no image on your installation                                           |

## Going further

- [Workspaces](/en/docs/data-platform/workspaces)
- [Train and serve a model](/en/docs/data-platform/guides/train-and-serve-model)
- [Secure a project](/en/docs/data-platform/guides/secure-project)
