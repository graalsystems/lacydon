---
title: Architecture
description: Architecture of graal Data Platform — namespaced installation, components, images, network.
---

This page describes the architecture of **graal Data Platform**.

## Namespaced installation

The Data Platform installs into **two namespaces** of your Kubernetes cluster:

- an application namespace (console, API, platform services);
- a workload execution namespace (`graal-run` in the reference deployment), where user jobs and
  workspaces run.

The installation creates **no CRDs**, requires **no cluster-admin rights**, and creates no
namespace, `Role` or `RoleBinding`: your platform team provides those, with the execution
`ServiceAccount`. The only accounts the chart creates are those of its own pods, in the application
namespace.

## Pods

Every pod — including user workloads — follows the **PSA restricted** profile:

- `runAsNonRoot: true`;
- all Linux capabilities dropped (`drop: ["ALL"]`);
- seccomp profile `RuntimeDefault`.

Images (Python, Spark, Jupyter, VS Code…) come from a registry you control; no arbitrary
user-supplied image is ever run.

## Components

| Component       | Role                                                                            |
| --------------- | ------------------------------------------------------------------------------- |
| Keycloak        | One realm per tenant, directory federation possible                             |
| PostgreSQL      | Dedicated application database, and the Iceberg catalog (one schema per tenant) |
| S3 storage      | Buckets, files and Apache Iceberg tables                                        |
| Trino           | SQL engine on Iceberg tables and your existing databases                        |
| MLflow (facade) | Experiment tracking and model registry                                          |

## Secrets

Project secrets (credentials to your systems) are encrypted at rest (AES-256-GCM) in the
database, with a key derived per tenant from a root key you generate at installation (see
[installation](/en/docs/data-platform/installation)).

See also: [Security and governance](/en/docs/data-platform/security) · the site's
[Architecture page](/en/architecture) · [The two products](/en/docs/products).
