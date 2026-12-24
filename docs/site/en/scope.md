---
title: Capabilities overview
description: The ten capability families of graal Data Platform, from ingestion to reversibility, with the site page and the documentation page for each one.
---

**graal Data Platform** covers the whole data & AI cycle, from source to model in production. This
page groups its capabilities into **ten families** and points, for each one, to the site page that
presents it and to the documentation page that details it. The capabilities of
[graal Agentic Platform](/en/agentic-platform), graal's second product, are presented on its own
page; [The two products](/en/docs/products) says how the two platforms complement each other.

## The ten families

| Family                             | What it covers                                                                                | On the site                                                                       | In the documentation                                                                                                  |
| ---------------------------------- | --------------------------------------------------------------------------------------------- | --------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------- |
| **1. Ingestion and connectors**    | Databases, files and S3, SFTP, REST APIs, Hadoop, SAS, change data capture                    | [Connectors](/en/platform/connectors)                                             | [Secrets and libraries](/en/docs/data-platform/secrets-and-libraries)                                                 |
| **2. Low-code pipelines**          | Visual editor, Pandas and PySpark export, per-step preview, quality checks                    | [Low-code pipelines](/en/platform/pipelines)                                      | [Jobs and workflows](/en/docs/data-platform/jobs-and-workflows)                                                       |
| **3. Orchestration**               | Jobs, graph workflows, cron, events, backfills, retries, alerts                               | [Orchestration](/en/platform/orchestration)                                       | [Jobs and workflows](/en/docs/data-platform/jobs-and-workflows)                                                       |
| **4. Compute**                     | Distributed Spark, instance types, GPUs, restricted pods with no cluster rights               | [Orchestration and compute](/en/platform/orchestration)                           | [Runtime images](/en/docs/data-platform/runtime-images)                                                               |
| **5. Lakehouse and SQL**           | Apache Iceberg tables, federated SQL with Trino, catalog, SQL editor, lineage                 | [Lakehouse and SQL](/en/platform/lakehouse)                                       | [Data and SQL](/en/docs/data-platform/data-and-sql)                                                                   |
| **6. Notebooks**                   | Jupyter, VS Code and RStudio in the browser, SSO, code assistant                              | [Notebooks](/en/platform/notebooks)                                               | [Workspaces](/en/docs/data-platform/workspaces)                                                                       |
| **7. ML and generative AI**        | Experiments, model registry, serving, drift, LLM gateway, RAG                                 | [Machine learning](/en/platform/ml) · [Generative AI](/en/platform/generative-ai) | [Machine learning](/en/docs/data-platform/ml)                                                                         |
| **8. AI agents and governance**    | MCP server, service accounts, human approval, SSO, RBAC, audit, costs                         | [AI agents](/en/ai-agents) · [Governance](/en/platform/governance)                | [AI agents (MCP)](/en/docs/data-platform/mcp) · [Roles and permissions](/en/docs/data-platform/roles-and-permissions) |
| **9. Deployment and operations**   | Helm chart, API replicas, offline, OpenShift, GitOps, observability, multi-tenancy            | [Deployment](/en/deployment) · [Architecture](/en/architecture)                   | [Installation](/en/docs/data-platform/installation) · [Architecture](/en/docs/data-platform/architecture)             |
| **10. Openness and reversibility** | Exported code, open formats, open source code (Apache 2.0), OpenAPI REST API, MLflow API, MCP | [Sovereignty](/en/sovereignty)                                                    | [REST API](/en/docs/data-platform/api) · [Sovereignty and architecture](/en/docs/data-platform/sovereignty)           |

## Family by family

### 1. Ingestion and connectors

PostgreSQL, Oracle, SQL Server and MySQL databases; CSV and Parquet files on S3; SFTP; REST APIs as
a source; a Hadoop and HDFS bridge; reading SAS data (`.sas7bdat`); change data capture (CDC). The
credentials of a source are **project secrets**, never fields of the pipeline.

### 2. Low-code pipelines to code

A pipeline is drawn by drag and drop and exported as **Pandas** or **PySpark**: the code can be
read, versioned and run without the Data Platform. Each step can be previewed on a sample, quality checks (not
null, uniqueness, range, freshness) are placed as steps, and a pipeline can be described in natural
language before it is reviewed.

### 3. Orchestration

Python, Spark, SQL, bash and notebook jobs, SAS programs and specialised types (dbt and others).
Graph workflows, cron scheduling, event triggers (a file arriving, another workflow finishing),
backfills over a date range, automatic retries and alerts.

### 4. Compute

Distributed Spark on your Kubernetes, instance types per project, GPU scheduling. Every pod follows
the **PSA restricted** profile, and the platform needs no cluster administration right.

### 5. Lakehouse and SQL

**Apache Iceberg** tables on your S3 storage, federated SQL with **Trino**, a catalog of layers,
databases, tables and fields, a SQL editor in the console, column-level lineage and AI-generated
dataset documentation.

### 6. Notebooks and workspaces

**Jupyter**, **VS Code** and **RStudio** in the browser, behind the same authentication as the
console, with access to the project's tables and buckets. The console also has a code assistant,
which uses the language model your installation or your tenant configures.

### 7. ML and generative AI

Experiment tracking and model registry, compatible with the MLflow client; models served over REST
behind your SSO, drift monitoring; an LLM gateway to local models or to providers you choose; RAG
on your documents.

### 8. AI agents and governance

An **MCP server** your agents drive under their own service account, a live activity feed,
revoking an agent in one gesture, human approval of sensitive actions and per-agent policies. OIDC,
SAML and LDAP/AD SSO, RBAC per project and per group, an audit log of human and agent actions,
encrypted secrets, quotas and costs per project.

### 9. Deployment and operations

A Helm chart, installed on your Kubernetes or your OpenShift, on premises, in a private cloud or
with a SecNumCloud-qualified or HDS-certified hosting provider, including offline. GitOps,
Prometheus metrics, OpenTelemetry, one realm per tenant, white labelling.

The API can run as several replicas, which coordinate through the platform's PostgreSQL database:
one of them is elected there for the background work that must not run twice. The chart installs one
replica by default.

Backup stops at the platform's own PostgreSQL database (tenants, projects, rights, identities, table
catalog): it can be recovered to a point in time when it is deployed with the project's PostgreSQL
chart and the operator of your installation has configured its backup storage. The platform offers
no backup or restore of your buckets (files and table data), your databases or your data stores, and
no restore of a single tenant. The one related setting: an adopted PostgreSQL cluster can be given
its own archive storage.

### 10. Openness and reversibility

Pipeline code is exported, data stays in open formats (Parquet, Iceberg, S3, SQL), the Data
Platform's code is **open source, under the Apache 2.0 license**, and everything the console does
goes through a **REST API described in OpenAPI**. On top of that: the MLflow API, the MCP protocol,
jobs that pull their code from a Git repository (dbt, dlt, dbmate, SAS), a Terraform provider and a
command line.

## If you arrive here from an old link

The former graal site published tutorials and per-tool integrations. They have been replaced by the
families above:

- **dbt, Dask, Beam, Airflow**: the jobs and workflows of family 3,
  [Orchestration](/en/platform/orchestration);
- **Debezium**: the change data capture of family 1, [Connectors](/en/platform/connectors);
- **Jenkins, Azure DevOps, Azure Data Factory**: the [REST API](/en/docs/data-platform/api) and the GitOps of
  family 9;
- **Migrating from Databricks**: the [platform migration](/en/use-cases/platform-migration) use
  case.

## Go further

- [The two products](/en/docs/products)
- [Architecture](/en/docs/data-platform/architecture)
- [Security and governance](/en/docs/data-platform/security)
- [AI agents (MCP)](/en/docs/data-platform/mcp)
