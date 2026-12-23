# ADR 0009 — The low-code engine is a stateless service

**Date**: 2026-09-24 · **Status**: accepted · **Scope**: `lowcode/`, and one
consequence to be decided on the `backend/` side

## Context

The low-code engine was imported from the legacy as is at J1. It carried, in addition
to its function (a DAG as input, Pandas/PySpark/Dask/Flink/Beam/Java code
as output), three things that are not part of it:

1. **Zeppelin sessions** (`src/etl/session/**`) — the "live preview", which the
   v1 scope explicitly files under **remove**;
2. **a template gallery** (`src/etl/marketplace/**`) synchronized from
   GitHub, with `OWNER="graalsystems"`, `REPO="catalog"` and a **hardcoded tree
   SHA** never refreshed; the v1 scope files it under **hide**;
3. **a Postgres schema `s_lowcode` driven by Liquibase**, which only existed
   to store sessions and templates.

That third point had a disproportionate cost. Liquibase is Java:
`pyliquibase` required `apt-get install -y openjdk-11-jdk` **in the Python
image**. A full JDK, a second migration chain to maintain, and an
image that could no longer be small — for two tables.

It also had a security cost: the legacy ConfigMap
(`low-code-configmap.yaml`) delivered `DATABASE_URL`, `CLIENT_SECRET` and
`GITHUB_TOKEN` to the engine. Yet this service **runs visitors over a user-supplied
DAG**. The less it holds, the better off the platform is.

## Decision

**`lowcode/` is an internal, stateless and secretless service.** It talks neither
to a database, nor to Keycloak, nor to the platform's object storage: it receives a
DAG, it returns text.

Concretely:

- `src/etl/session/**`, `src/etl/marketplace/**`, `src/etl/database/**`,
  `src/etl/db/**`, `liquibase.properties`, `init.sql` and `postgres.Dockerfile`
  are removed;
- the `github.com/graalsystems/sdk` SDK, `pyliquibase`, `oauthlib`,
  `requests-oauthlib` and the image's JDK disappear with them;
- the configuration is reduced to `HOST`, `PORT`, `WORKERS`, `LOG_CONFIG` and
  `LOWCODE_ROOT_PATH`. None is confidential — which is what allows the
  `deploy/graal` chart to mount **no `secretRef`** on this pod.

**What is kept, and must not be confused**: `sqlalchemy`,
`psycopg2-binary`, `pyarrow`, `pandas` and `adlfs` remain runtime
dependencies. They serve `POST /tasks/{task_id}/metadata`, which reads a
**sample of the user's source** to infer its columns. This
is not application storage.

**The DAG → code visitors are all kept**, including those used by the
preview. `Dag.get_notebook_code()` — which returns the code line by line rather than as
an archive — is kept: it is the form the console editor will need,
its former Zeppelin caller changes nothing about that.

## Consequences

- The image goes from "Python + JDK 11 + poetry" to a `python:3.13-slim` pinned
  by digest, with `USER 10001`, read-only rootfs, no JDK. The forced
  `runAsUser` that `deploy/graal/templates/lowcode.yaml` applies "in the meantime"
  can be removed (it remains harmless).
- **The template gallery will have to be reimplemented elsewhere.** Its place is
  `graal-api`, which already has Postgres, Liquibase, authentication and
  multi-tenancy — not a second persistence subsystem in an internal Python
  service. In v1 it is hidden: the corresponding operations of the
  contract answer **501 `feature_disabled`**, in line with rule 2 of
  `CLAUDE.md`. Nothing in the public contract changes because of this removal,
  since `lowcode` is never exposed directly.
- The legacy templates are **not migrated**: they lived in a GitHub
  tree pinned to a 2023 SHA, in a `graalsystems/catalog` repository whose
  access is not guaranteed. To be rebuilt from the example DAGs if the
  gallery comes back.
- Going back is done with `git revert`: the removed code stays in
  the history of the `lowcode/modernisation` branch.
- The e2e tests of the sessions go with the rest, as does the
  `apache/zeppelin:0.10.0` container of `docker-compose.test.yaml`.
