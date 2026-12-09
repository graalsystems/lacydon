---
title: Runtime images
description: The workload runtime images, their digest-pinned base, their unprivileged identity, and how to designate others.
---

Your teams' workloads — jobs and workspaces — run inside runtime images published separately from
the platform. They do not follow the product's version number: a security fix on an image must not
wait for a graal Data Platform release.

## The base images

| Image         | Base             | Used for                                                         |
| ------------- | ---------------- | ---------------------------------------------------------------- |
| `toolbox`     | Alpine           | `bash` jobs and init containers (copies, waits, preparation)     |
| `lowcode`     | Alpine           | init container of `lowcode` jobs: it fetches the translated code |
| `python`      | Python 3.11 slim | `python` jobs, and `lowcode` ones translated to Pandas           |
| `spark-py`    | Apache Spark 3.5 | `spark` jobs                                                     |
| `jupyter`     | scipy-notebook   | Jupyter workspace                                                |
| `code-server` | code-server      | VS Code workspace                                                |
| `rstudio`     | rocker/rstudio   | RStudio workspace                                                |

**Shared properties, verified at build time:**

- **unprivileged identity by default** (uid 10001), without having to force the user at launch;
- **base pinned by digest**, not by a moving tag: two builds of the same definition produce the
  same image;
- **tested under simulated restricted constraints** (all Linux capabilities dropped, no new
  privileges), that is, under real execution conditions.

## Where they are pulled from

Runtime images are **public**: they contain no customer code, no configuration and no secret — only
public packages. This allows anonymous pulls, without distributing registry credentials to the
nodes that execute workloads. The only exceptions, images under a third-party license (the GPU
variants, under NVIDIA licenses), live in a private repository: the platform hands each run that
needs one a read-only credential, deleted with it.

The rule that follows is strict: **nothing confidential, and never a customer image, in that
repository**.

## Designating another image

Each runtime type resolves its image through a configuration table. You can point it at your own
image — for example a Python image hardened by your security team, or derived from ours with your
internal libraries.

The specialised types (`docker`, `dbt`, `dask`, `flink`, `ray`) are served the same way: one
image per type, designated in that table. A runtime **with no configured image answers
`501 feature_disabled`** rather than attempting a launch bound to fail.

## Go further

- [Jobs and workflows](/en/docs/data-platform/jobs-and-workflows)
- [Security and governance](/en/docs/data-platform/security)
- [Installation](/en/docs/data-platform/installation)
