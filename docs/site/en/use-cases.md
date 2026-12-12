---
title: Use cases and guides
description: "From business need to step-by-step guide: which combination of jobs, workflows, tables, models and agents meets which need, and where to start."
---

This page starts from what you want to achieve and points to the guide that builds it, step by step,
with the exact commands. Every guide starts from an installation that answers and an account in your
tenant; the [quickstart](/en/docs/data-platform/quickstart) is their common prerequisite.

## By need

| You want to…                                                             | The guide                                                                                                    | What it uses                                                     |
| ------------------------------------------------------------------------ | ------------------------------------------------------------------------------------------------------------ | ---------------------------------------------------------------- |
| load a file from a partner and make it queryable in SQL                  | [Ingest a CSV and query it in SQL](/en/docs/data-platform/guides/csv-to-sql)                                 | Python job, `graal` module, Iceberg table, the tenant's Trino    |
| a reliable daily process that stops on bad data                          | [A scheduled pipeline, with retries and alerts](/en/docs/data-platform/guides/scheduled-pipeline)            | workflow, per-step retries, quality check, cron, alerts          |
| start a process when a file arrives, or when another system says so      | [Trigger on an event, replay the past](/en/docs/data-platform/guides/event-triggers-and-backfills)           | bucket triggers, run completion, signed webhook; backfill        |
| fix a month of past processing                                           | [Trigger on an event, replay the past](/en/docs/data-platform/guides/event-triggers-and-backfills)           | backfill, `GRAAL_LOGICAL_DATE`                                   |
| take over existing Spark processing                                      | [A Spark or PySpark job](/en/docs/data-platform/guides/spark-job)                                            | `spark` type, local and distributed mode, `graal` catalog        |
| take over Apache Beam pipelines                                          | [An Apache Beam pipeline](/en/docs/data-platform/guides/beam-pipeline)                                       | `beam` type, DirectRunner, FlinkRunner, Java and Python          |
| industrialise SQL transformations already written in dbt                 | [A dbt project](/en/docs/data-platform/guides/dbt-project)                                                   | `dbt` type, secrets as variables, git repository, run report     |
| make a customer's documents searchable, with their permissions           | [A document corpus in an Ecphoria store](/en/docs/data-platform/guides/document-corpus) | `dlt` jobs, managed `ecphoria` store, source permissions, resumable runs |
| give a team of data scientists a shared environment                      | [Notebooks shared by a team](/en/docs/data-platform/guides/team-notebooks)                               | groups, Jupyter attached to the project, parameterised `notebook` job |
| put a model into production and monitor it                               | [Train, register and serve a model](/en/docs/data-platform/guides/train-and-serve-model)                     | MLflow client, registry, REST endpoint, drift                    |
| hand operations or documentation tasks to an AI agent                    | [Connect an AI agent through the MCP server](/en/docs/data-platform/guides/ai-agent-mcp)                     | service account, OAuth, MCP tools, audit                         |
| keep the platform in git and in CI                                       | [Automate with the CLI and Terraform](/en/docs/data-platform/guides/automate-cli-terraform)                  | Terraform, `graalctl`, apply by name, GitHub Actions             |
| answer your CISO's questions                                             | [Secure a project](/en/docs/data-platform/guides/secure-project)                                             | groups, minimal identity, secrets, revocation, audit, Kerberos   |
| know why a run failed last night                                         | [Understand a failed run](/en/docs/data-platform/guides/debug-failed-run)                                    | status, events, log, report, restart                             |

## By profile

**Data engineer.** Start with [the CSV in SQL](/en/docs/data-platform/guides/csv-to-sql), then
[the scheduled pipeline](/en/docs/data-platform/guides/scheduled-pipeline). Depending on what you already have:
[Spark](/en/docs/data-platform/guides/spark-job), [Beam](/en/docs/data-platform/guides/beam-pipeline) or
[dbt](/en/docs/data-platform/guides/dbt-project). Keep
[Understand a failed run](/en/docs/data-platform/guides/debug-failed-run) at hand.

**Data scientist.** [Shared notebooks](/en/docs/data-platform/guides/team-notebooks), then
[train and serve a model](/en/docs/data-platform/guides/train-and-serve-model). The example project
[`demand-forecast`](https://github.com/graalsystems/examples/tree/main/projects/demand-forecast)
combines the two into a weekly pipeline.

**Platform and operations team.** [Automate with the CLI and Terraform](/en/docs/data-platform/guides/automate-cli-terraform),
[secure a project](/en/docs/data-platform/guides/secure-project), then
[connect an AI agent](/en/docs/data-platform/guides/ai-agent-mcp) for the first triage of incidents.

**CISO and governance.** [Secure a project](/en/docs/data-platform/guides/secure-project), then
[Security and governance](/en/docs/data-platform/security) and
[Sovereignty and architecture](/en/docs/data-platform/sovereignty).

## Complete business cases

The guides above each show one building block. The site's use-case pages assemble them around a
business need:

- [Forecast electricity consumption, every morning](/en/use-cases/energy-forecasting): ingestion,
  scheduled pipeline, served model;
- [Predictive maintenance: alert before the breakdown](/en/use-cases/predictive-maintenance);
- [Fraud and claims: explained scores](/en/use-cases/fraud-and-claims);
- [From datalab to production, without a rewrite](/en/use-cases/datalab-to-production): notebooks, then
  scheduled jobs;
- [A sovereign document assistant, on your documents](/en/use-cases/document-assistant);
- [Migrate from Saagie, Hadoop or a data SaaS](/en/use-cases/platform-migration): Spark, HiveQL,
  Kerberos.

With [graal Agentic Platform](/en/agentic-platform), the [Data + Agentic](/en/use-cases/data-agentic) cases
show an agent that operates the Data Platform through its MCP server, under human approval.

## The example code

The [github.com/graalsystems/examples](https://github.com/graalsystems/examples) repository contains one
example per job type, each with its `job.json`, and two complete projects
(`energy-consumption`, `demand-forecast`) that deploy in a single command. The guides refer to them.

## Go further

- [Quickstart](/en/docs/data-platform/quickstart)
- [Concepts and vocabulary](/en/docs/data-platform/concepts)
- [Capabilities overview](/en/docs/data-platform/scope)
