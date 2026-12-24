# Lacydon

<p align="center">
  <strong>From data source to model in production, on your own infrastructure.</strong><br>
  The open-source core of graal Data Platform: a sovereign data &amp; AI platform,<br>
  self-hostable on any Kubernetes, driven by your teams <em>and</em> by your AI agents.
</p>

<p align="center">
  <a href="https://github.com/graalsystems/lacydon/releases/latest"><img src="https://img.shields.io/github/v/release/graalsystems/lacydon?style=flat-square&label=release&color=2563eb" alt="Latest release"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-Apache%202.0-16a34a?style=flat-square" alt="Apache 2.0"></a>
  <a href="https://graal.systems/docs/data-platform"><img src="https://img.shields.io/badge/docs-graal.systems-111827?style=flat-square&logo=readthedocs&logoColor=white" alt="Documentation"></a>
  <img src="https://img.shields.io/badge/Kubernetes-%E2%89%A5%201.29-326ce5?style=flat-square&logo=kubernetes&logoColor=white" alt="Kubernetes 1.29 or later">
  <img src="https://img.shields.io/badge/OpenShift-ready-ee0000?style=flat-square&logo=redhatopenshift&logoColor=white" alt="OpenShift">
  <img src="https://img.shields.io/badge/offline-air--gapped-475569?style=flat-square" alt="Air-gapped installation">
  <br>
  <img src="https://img.shields.io/badge/Apache%20Iceberg-lakehouse-2b6cb0?style=flat-square&logo=apache&logoColor=white" alt="Apache Iceberg">
  <img src="https://img.shields.io/badge/Trino-SQL-dd00a1?style=flat-square&logo=trino&logoColor=white" alt="Trino">
  <img src="https://img.shields.io/badge/Spark-distributed-e25a1c?style=flat-square&logo=apachespark&logoColor=white" alt="Spark">
  <img src="https://img.shields.io/badge/MLflow-compatible-0194e2?style=flat-square&logo=mlflow&logoColor=white" alt="MLflow">
  <img src="https://img.shields.io/badge/AI%20agents-MCP-7c3aed?style=flat-square" alt="MCP">
  <img src="https://img.shields.io/badge/Java%2025-Spring%20Boot%204-6db33f?style=flat-square&logo=springboot&logoColor=white" alt="Java 25, Spring Boot 4">
</p>

<p align="center">
  <a href="#-run-it-locally"><b>Get started</b></a> ·
  <a href="https://graal.systems/docs/data-platform"><b>Documentation</b></a> ·
  <a href="INSTALL.md"><b>Install on Kubernetes</b></a> ·
  <a href="docs/site/en/mcp.md"><b>AI agents (MCP)</b></a> ·
  <a href="docs/adr/"><b>ADRs</b></a> ·
  <a href="CONTRIBUTING.md"><b>Contribute</b></a>
</p>

---

**Lacydon installs on your Kubernetes and takes you from exploration to production without your data
ever leaving your infrastructure.** Connectors, low-code pipelines that export to code, jobs and
workflows, an Iceberg lakehouse and SQL, notebooks, machine learning: the whole data & AI lifecycle
in a single platform. Your teams drive it from the console; your AI agents drive it over the open
MCP protocol, with the same permissions, and every one of their actions is attributed.

> Open source (Apache 2.0) · self-hostable · no CRDs and no cluster-admin rights · open formats, exported code, reversible.

## ✨ What the platform does

<table>
<tr>
<td width="50%" valign="top">

### 🔌 Connectors
PostgreSQL, Oracle, SQL Server, MySQL, CSV and Parquet files on S3, SFTP, REST APIs, a Hadoop and
HDFS bridge, SAS data. Credentials are **project secrets**, never pipeline fields.

</td>
<td width="50%" valign="top">

### 🧩 Low-code pipelines → code
Draw a pipeline with drag and drop and **export it as Pandas or PySpark**: the code can be reviewed,
versioned and run without the platform. Per-step preview and quality checks.

</td>
</tr>
<tr>
<td valign="top">

### ⏱️ Jobs and workflows
Python, Spark, SQL, bash, notebooks, SAS programs, dbt… Graph workflows, cron, event triggers,
backfills, automatic retries, live logs.

</td>
<td valign="top">

### 🗄️ Lakehouse and SQL
**Apache Iceberg** tables on your S3, federated SQL with **Trino**, a layered catalog (databases,
tables, fields), a SQL editor in the console.

</td>
</tr>
<tr>
<td valign="top">

### 📓 Notebooks and workspaces
Jupyter, VS Code and RStudio in the browser, behind your SSO.

</td>
<td valign="top">

### 🧠 Machine learning
Experiments and a model registry **compatible with the MLflow client**, model serving, distributed
and GPU compute.

</td>
</tr>
<tr>
<td valign="top">

### 🤖 Driven by your AI agents
An **MCP server**: read and write tools under the agent's own account, no delete tool enabled
by default, every action attributed and notified.

</td>
<td valign="top">

### 🛡️ Governance
Per-project roles and permissions, groups, SSO (OIDC, Kerberos), audit, per-project costs, one
NetworkPolicy per execution.

</td>
</tr>
</table>

The details, family by family: [capability overview](docs/site/en/scope.md).

## 🚀 Run it locally

All you need is Docker (an engine with compose v2), plus `bash` ≥ 4, `curl`, `jq` and `openssl` — no
JDK, no Node, no Kubernetes:

```bash
git clone https://github.com/graalsystems/lacydon.git
cd lacydon
dev/up.sh
```

On the first run, the API, the console and the low-code engine are built inside their images (a few
minutes, mostly downloading dependencies); later runs start in about two minutes.
Then:

| | |
| :-- | :-- |
| **Console** | http://localhost:8090 — "Platform administrator" button, user `platform-admin` |
| **Password** | `grep PLATFORM_ADMIN_PASSWORD dev/.env` (generated on the first run, `dev/.env` is gitignored) |
| **API** | http://localhost:8080/api/v1 |
| **Outgoing email** | http://localhost:8025 (Mailpit) |
| **Stop · start over** | `dev/up.sh --down` · `dev/up.sh --reset` |

If a port is already taken, move it in `dev/.env` (template: `dev/.env.example`); that is also where you set
the certificate authority of a corporate proxy that intercepts TLS (`GRAAL_BUILD_CA_FILE`). This stack has
no Kubernetes: launching runs, workspaces or managed warehouses requires the k3d loop
([`dev/k3d/`](dev/k3d/)); to build and test each part, see [`CONTRIBUTING.md`](CONTRIBUTING.md).

**Next:** the [quickstart](docs/site/en/quickstart.md) runs a first job, and the
[use cases](docs/site/en/use-cases.md) build, step by step, a scheduled pipeline, a dbt project,
an AI agent connected over MCP…

## ☸️ Install on Kubernetes

[`INSTALL.md`](INSTALL.md) installs the platform on **any conformant cluster** with the
Helm charts in [`deploy/`](deploy/) and their *vanilla* profile: no CRDs, no cluster-level
objects, no admin rights for `graal-api`, every pod in Pod Security **restricted**.
The same guide covers **OpenShift** (`restricted-v2` SCC) and **air-gapped** installation
(`deploy/airgap/`: charts, images and digest manifest). The `graalctl` command line and the
`graalsystems` Terraform provider describe the platform as code
([CLI and Terraform](docs/site/en/cli-and-terraform.md)).

## 🏗️ Architecture

```mermaid
flowchart TB
    U["👩‍💻 Teams<br/>console · graalctl · Terraform"] --> API
    AG["🤖 AI agents<br/>MCP server"] --> API
    API["graal-api<br/>Spring Boot modular monolith<br/>REST API · Kubernetes scheduler"]
    API --> LC["lowcode<br/>DAG → Pandas / PySpark"]
    API --> PG[("PostgreSQL")]
    API --> KC["Keycloak<br/>SSO · OIDC · Kerberos"]
    API -- "one pod per run,<br/>one NetworkPolicy per run" --> RUN["graal-run namespace<br/>Spark · Python · SQL · notebooks · serving"]
    RUN --> S3[("S3<br/>Iceberg tables")]
    RUN --> SRC["Your sources<br/>databases · files · APIs · Hadoop · SAS"]
```

| Directory | Contents |
| :-- | :-- |
| [`backend/`](backend/) | Spring Boot modular monolith (REST API, Kubernetes scheduler) |
| [`lowcode/`](lowcode/) | DAG → code service (Pandas, PySpark…) |
| [`runtime-images/`](runtime-images/) | Workload images: Spark, Flink, Beam, Ray, Dask, Trino, Airflow, dbt, Jupyter, RStudio, MLflow, Superset… |
| [`web/`](web/) | React console, MCP server, CLI, design tokens (the graal.systems website lives in `graalsystems/website`) |
| [`deploy/`](deploy/) | Helm charts: `graal` (umbrella), `keycloak`, `postgres`, `graal-runtime` (permissions of `graal-api` on `graal-run`) |
| [`dev/`](dev/) | Local development loop (compose, k3d, seed, smoke) |
| [`docs/`](docs/) | ADRs, guides, runbooks, and the source of the public documentation (`docs/site/`, FR and EN) |

## 🏷️ The name

"graal" remains the vendor's brand (GRAAL.SYSTEMS SAS) and the name of the commercial product; Lacydon
names the free core, its repository and its documentation. The name comes from the inlet where the Phocaeans
founded Massalia, today the Old Port of Marseille.

> **What the name does not change**: the CLI (`graalctl`), the Java packages (`graal.systems.*`), the
> variables (`GRAAL_*`), the images (`graal-*`) and the domains (`*.graal.systems`) keep their names
> (`names-communautaires.md` §1). You drive Lacydon with `graalctl`.

A companion product, independent and complementary: graal Agentic Platform,
[`graalsystems/tranibor`](https://github.com/graalsystems/tranibor), which can hand its long-running
computations to Lacydon through its MCP server.

## 📚 Documentation

The public documentation is published at
**[graal.systems/docs/data-platform](https://graal.systems/docs/data-platform)**
([English version](https://graal.systems/en/docs/data-platform)); its source is
[`docs/site/`](docs/site/).

| Getting started | Going further |
| :-- | :-- |
| [Concepts and vocabulary](docs/site/en/concepts.md) | [Architecture](docs/site/en/architecture.md) · [Sovereignty](docs/site/en/sovereignty.md) |
| [Quickstart](docs/site/en/quickstart.md) | [Security and governance](docs/site/en/security.md) · [Roles and permissions](docs/site/en/roles-and-permissions.md) |
| [Jobs and workflows](docs/site/en/jobs-and-workflows.md) | [REST API](docs/site/en/api.md) · [AI agents (MCP)](docs/site/en/mcp.md) |
| [Data and SQL](docs/site/en/data-and-sql.md) | [Troubleshooting](docs/site/en/troubleshooting.md) · [ADRs](docs/adr/) |

## 🤝 License, contributing, security

Lacydon is released under the Apache 2.0 license ([`LICENSE`](LICENSE), [`NOTICE`](NOTICE)).
Contributions are welcome: see [`CONTRIBUTING.md`](CONTRIBUTING.md) (commits signed off under the *Developer
Certificate of Origin*, no CLA; issues and PRs in English). To report a
vulnerability, see [`SECURITY.md`](SECURITY.md) — never use a public issue.

Questions, bugs and feature requests: use
[issues](https://github.com/graalsystems/lacydon/issues/new/choose). Everyone is expected to follow the
[code of conduct](CODE_OF_CONDUCT.md).
