---
title: Concepts and vocabulary
description: Tenant, project, identity, job, run, workflow, library, instance type, layer, role — what each word means exactly in the Data Platform.
---

These words are those of **graal Data Platform**, and everything else in this documentation assumes
them. They are not interchangeable: a project is not a workspace, an identity is not a user, a
library is not a Python dependency.

## The two levels of isolation

| Term        | What it is                                                                                                                                                                                                                                        |
| ----------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **Tenant**  | The widest boundary. Each tenant has **its own authentication realm**: its users, its groups, its identity providers. Two tenants share nothing. In the API the tenant is chosen by the `X-Tenant` header — never by a field in the request body. |
| **Project** | The unit of work **and** the unit of governance: rights, quotas and costs are read and set per project. A job, a bucket, a graph, an experiment belong to a project.                                                                              |

If you only remember one sentence: **the tenant isolates, the project governs.**

## Deleting a tenant

A platform administrator deletes a tenant with `DELETE /tenants/{id}`. It cannot be undone.

- **What runs or lives outside the database is removed first**: the tenant's own buckets with their storage
  accounts, then, as if each object were deleted by hand, triggers, workflows, jobs, endpoints, streams, workspaces,
  devices, managed data stores and warehouses **with their volumes**, models and experiments, managed buckets,
  connections, projects (locked ones included), Kerberos, secrets and private infrastructures.
- **Then every row of the tenant** is erased from the platform's database, and its authentication realm deleted.
- **What is kept**: the audit log, which is append-only; the accounting (usage, invoices, subscriptions,
  payments and their mandates, consumption of the model gateway); and the queue of dropped tables whose files are
  still to be erased.

What remains to do by hand:

- the tenant's buckets that the object storage refuses to delete because they are not empty;
- anything the server log reports as _not removed_ (an unreachable cluster, for instance). Its row is erased with
  the others, so note it from the log: the Kubernetes objects carry the tenant's identifier in their labels;
- the tables that add-on modules keep in their own schemas, unless the module erases them.

The deletion goes on if the caller disconnects. If it was interrupted (a server restart), call it again while the
tenant still exists.

## What executes

| Term               | What it is                                                                                                                                                                                                                                           |
| ------------------ | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **Job**            | A definition: a type (`python`, `spark`, `sql`, `dbt`, `lowcode`, `bash`, among others), a file to execute, an instance type, environment variables, an identity. A job does not run by itself.                                                      |
| **Run**            | One execution of a job. It carries a status, a duration, logs, events, metrics and produced files. The run is what you watch, not the job.                                                                                                           |
| **Workflow**       | A graph of steps (job, script, sub-workflow, HTTP call, approval…), dependencies are edges. Schedulable with cron.                                                                                                                                   |
| **Identity**       | **The account a run executes as** — a client of the tenant's authentication realm, not a person. It is required only when the job declares secrets; without it, neither libraries nor secrets reach the run. The scheduler resolves it at every run. |
| **Instance type**  | The resource template of a run (CPU, memory). It is the sizing unit presented to the customer and the basis of the per-run cost.                                                                                                                     |
| **Infrastructure** | Where the run is placed. **Mandatory when starting a run** (or a `device_id` for an edge device): without it, the API answers that at least one infrastructure is needed.                                                                            |

## What goes into a run

| Term               | What it is                                                                                                                                                                                                                                              |
| ------------------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **Library**        | **The way a file reaches the run's container.** You upload a file, the API returns a key, and the job references that key. The scheduler copies it into `/workspace` before start-up. This is how a job's **code** arrives — not only its dependencies. |
| **Project secret** | A confidential value (database password, API token) sealed in the database. It is delivered to the run by an init container, not through its environment. See [secrets and libraries](/en/docs/data-platform/secrets-and-libraries).                    |
| **Bucket**         | A file container on **your** object storage. That is where a job reads its inputs and writes its outputs.                                                                                                                                               |

## What describes the data

| Term                         | What it is                                                                                                |
| ---------------------------- | --------------------------------------------------------------------------------------------------------- |
| **Layer**                    | The refining stage, per your own convention (raw, cleaned, exposed). The first level of the catalog.      |
| **Database / table / field** | The next three levels. A table is backed by files in the bucket; fields carry types and descriptions.     |
| **Warehouse**                | The engine that makes those tables queryable in SQL (Trino), on Apache Iceberg tables sitting on your S3. |

## What governs

| Term            | What it is                                                                                                                   |
| --------------- | ---------------------------------------------------------------------------------------------------------------------------- |
| **Permission**  | The elementary right, shaped `<resource>/<action>`: `project/read`, `bucket/edit`, `run/create`, `catalog/read`…             |
| **Role**        | A named set of permissions: `Tenant Administrator`, `Project Owner`, `Project Reader`, `Bucket Reader`…                      |
| **Assignment**  | The link between a role, a holder (user, group or identity) and a resource. The assignment is what you revoke, not the role. |
| **Application** | A **non-human** holder of rights: API token, agent token. It is what backs the [MCP server](/en/docs/data-platform/mcp).     |

## What speaks to the user

| Term             | What it is                                                                                                                                               |
| ---------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **Notification** | An event addressed to a person. Every write by an AI agent pushes one: that is what lights the "Agent" badge in the console.                           |
| **Workspace**    | A Jupyter, VS Code, RStudio, Zeppelin, Superset, Metabase or Grafana started on demand, in the execution namespace, under the same constraints as a job. |

## The word that comes up most: `501`

A feature disabled on your installation answers **`501 feature_disabled`**, never `404`. It is
not a failure: it is a setting, and the response body names the feature. A `404` therefore always
means "this resource does not exist". See the [REST API](/en/docs/data-platform/api).

## Go further

- [Quickstart](/en/docs/data-platform/quickstart) — these concepts, in order, as commands
- [Roles and permissions](/en/docs/data-platform/roles-and-permissions)
- [Capabilities overview](/en/docs/data-platform/scope)
- [The two products](/en/docs/products) — the Data Platform and the Agentic Platform
