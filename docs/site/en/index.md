---
title: Data Platform overview
description: 'The documentation of graal Data Platform, the self-hostable data & AI platform: from source to model in production, on your infrastructure.'
---

This documentation is the one for **graal Data Platform**: from source to model in production, on
your infrastructure. It is a self-hostable data & AI platform: it installs on your Kubernetes and
takes you from exploration to production, without your data leaving your infrastructure. Your teams
drive it from the console, and your AI agents through the open MCP protocol, with the same rights.

graal publishes two products, both open source, under the Apache 2.0 license: the Data Platform and
[graal Agentic Platform](/en/agentic-platform). The two platforms are independent and
complementary; the [two products](/en/docs/products) page says what each one does and how they fit
together.

## Where to start

| You want to…                                   | Go to                                                      |
| ---------------------------------------------- | ---------------------------------------------------------- |
| place the Data Platform among the two products | [The two products](/en/docs/products)                      |
| understand the vocabulary before the rest      | [Concepts and vocabulary](/en/docs/data-platform/concepts) |
| **a first job that runs, today**               | [Quickstart](/en/docs/data-platform/quickstart)            |
| see every capability at a glance               | [Capabilities overview](/en/docs/data-platform/scope)      |
| install the platform on your cluster           | [Installation](/en/docs/data-platform/installation)        |
| connect an AI agent                            | [AI agents (MCP)](/en/docs/data-platform/mcp)              |
| answer your CISO                               | [Security and governance](/en/docs/data-platform/security) |
| understand why it does not start               | [Troubleshooting](/en/docs/data-platform/troubleshooting)  |
| see examples end to end                        | [Examples](/en/docs/data-platform/examples)                |
| start from a need and build it step by step    | [Use cases and guides](/en/docs/data-platform/use-cases)   |
| understand why a run failed                    | [Understand a failed run](/en/docs/data-platform/guides/debug-failed-run) |
| know what is open source, and which version    | [Editions and versions](/en/docs/data-platform/editions)   |

## What the Data Platform does

- **Connectors**: relational databases, files, S3, SFTP, REST APIs, Hadoop and SAS, with
  credentials kept as project secrets.
- **Low-code pipelines**: draw a pipeline, export it as Pandas or PySpark code, turn it into a job.
- **Jobs and workflows**: Python, Spark, SQL, bash, notebooks; graph workflows, cron, event
  triggers; live logs.
- **Lakehouse and SQL**: Apache Iceberg tables on your S3, SQL with Trino, a catalog of layers,
  databases, tables and fields.
- **Notebooks**: Jupyter, VS Code and RStudio in the browser, behind your SSO.
- **Machine learning**: experiments and model registry, compatible with the MLflow client.
- **AI agents (MCP)**: read and write tools under the agent's own account, no deletion tool
  enabled by default, every action attributed and notified.
- **Governance**: roles and rights per project, groups, audit, costs per project.

The detail, family by family, with the pages that cover each one:
[capabilities overview](/en/docs/data-platform/scope).

## Go further

- [Quickstart](/en/docs/data-platform/quickstart) · [Concepts](/en/docs/data-platform/concepts)
- [Use cases and step-by-step guides](/en/docs/data-platform/use-cases)
- [Architecture](/en/docs/data-platform/architecture) · [Security and governance](/en/docs/data-platform/security)
- Site pages: [graal Data Platform](/en/platform) · [Run by your agents](/en/ai-agents) ·
  [graal Agentic Platform](/en/agentic-platform) · [Comparison](/en/comparison)
