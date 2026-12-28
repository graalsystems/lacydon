---
title: Workspaces
description: "Jupyter, VS Code, RStudio, Zeppelin, Superset, Metabase and Grafana in the browser, behind a single gateway and the console's authentication."
---

graal Data Platform offers seven workspaces: **Jupyter**, **VS Code**, **RStudio** and **Zeppelin** to
write code, **Superset**, **Metabase** and **Grafana** for dashboards. They share the job scheduling
mechanism: a workspace is a pod started in the execution namespace, under the same
security constraints and the same project quota.

## Jupyter

The notebook a data science team asks for first. The image ships the libraries needed day to day:
data manipulation, object storage access, a **Trino** client to query the warehouse, and an
**MLflow** client to track experiments.

## VS Code

`code-server`, for the data engineer who edits code rather than cells. Same base image, same
storage, same identity.

## RStudio

RStudio Server, for teams that work in R. It opens from the console, behind the same gateway and
the same authentication as Jupyter and VS Code.

## Zeppelin

The paragraph notebook that teams coming from Hadoop know, in the browser, behind the same gateway.

## Superset, Metabase and Grafana

Dashboards, opened as a workspace of the project: Superset and Metabase for analysis and reports,
Grafana for time series and monitoring. Each queries the project's SQL warehouse, with the project's
rights.

## Opening a workspace

From the console (**Workspaces**), or through the API, with `type` among `jupyter`, `vscode`,
`rstudio`, `zeppelin`, `superset`, `metabase` and `grafana`:

```bash
curl -s -X POST "$GRAAL_API/workspaces" \
  -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT" \
  -H 'Content-Type: application/vnd.graal.systems.v1.workspace+json' \
  -d "{\"name\":\"exploration\",\"type\":\"jupyter\",\"project_id\":\"$PROJECT_ID\",
       \"instance_type\":\"Standard_Development_D1_v1\",\"infrastructure_id\":\"$INFRA_ID\"}"
# then GET /workspaces/{id}: status (starting, running; unknown when its cluster does not answer) and public_url
# POST /workspaces/{id}/stop pauses it (files kept), POST /workspaces/{id}/start resumes it
```

A workspace **attached to a project** (`project_id`) can be opened and edited by anyone who can edit
that project: that is how you share it with a team. The guide
[Team notebooks](/en/docs/data-platform/guides/team-notebooks) goes from the team's group to a
notebook scheduled as a job.

## A single door

All workspaces are served behind a **single gateway**. The practical consequence for your network
team: **one entry point to open**, and **one authentication** — the console's. No password per
tool, no second directory.

## The project's data, without copying a credential

A workspace opens **inside a project**: it sees that project's tables, buckets and secrets, with
the rights of the person who opens it. A notebook that must run on its own becomes a job, schedulable
and monitored like the others (see [jobs and workflows](/en/docs/data-platform/jobs-and-workflows)).

## Visualisation stays yours

Superset, Metabase and Grafana are provided as workspaces; you also keep your own dashboarding tool:
Trino exposes a **standard JDBC** access that your BI tool queries directly.

## Go further

- [Team notebooks](/en/docs/data-platform/guides/team-notebooks) — the step-by-step guide
- [Notebooks](/en/platform/notebooks), the site page
- [Runtime images](/en/docs/data-platform/runtime-images)
- [Data and SQL](/en/docs/data-platform/data-and-sql)
- [Security and governance](/en/docs/data-platform/security)
