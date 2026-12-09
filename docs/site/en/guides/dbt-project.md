---
title: A dbt project, from archive to git repository
description: "Step-by-step guide: run a dbt project (build, run then test), give it its credentials through secrets, pull it from a git repository and read its run report."
---

**Goal**: run your dbt transformations on graal Data Platform, scheduled like any other job, with
their credentials outside the code, and find afterwards the result of each model and each test.

## Prerequisites

- `graalctl` connected, a project (`PROJECT_ID`) and an identity (`IDENTITY_ID`);
- the `dbt` type enabled on your installation (a **specialised** type: without its image, the API
  answers `501 feature_disabled`);
- for a local try-out: `pip install dbt-core dbt-duckdb`.

The platform's `dbt` image carries dbt-core and three adapters: **`postgres`**, **`trino`** and
**`duckdb`**. Any other adapter answers `501 feature_disabled` (`dbt-adapter/<nom>`).

## 1. Start from a project that runs without a warehouse

The [`dbt_examples`](https://github.com/graalsystems/examples/tree/main/dbt_examples) example contains
a minimal project (`jaffle_shop/`): two models, the second built on the first through `ref()`, and
`unique` / `not_null` tests. Its profile uses DuckDB: it runs without a database or credentials.

```bash
cd examples/dbt_examples
(cd jaffle_shop && dbt build --profiles-dir .)        # local try-out
tar -czf jaffle_shop.tar.gz -C jaffle_shop --exclude target --exclude logs .
```

## 2. Create the dbt job

```bash
ARCHIVE_KEY=$(graalctl libraries upload jaffle_shop.tar.gz)

cat > job.json <<JSON
{
  "name": "dbt-jaffle-shop",
  "identity_id": "$IDENTITY_ID",
  "timeout_seconds": 1800,
  "max_retries": 0,
  "libraries": [{ "type": "file", "key": "$ARCHIVE_KEY" }],
  "options": {
    "type": "dbt",
    "command": "build",
    "instance_type": "Standard_Development_D1_v1"
  }
}
JSON
JOB_ID=$(graalctl jobs create --project "$PROJECT_ID" -f job.json -o id)
graalctl jobs run "$JOB_ID" --follow
```

What happens in the run:

1. the archive (`.tar.gz`, `.tgz`, `.tar` or `.zip`) is extracted; an entry that would escape the
   project folder gets the archive refused;
2. the first `dbt_project.yml` found designates the project, and `profiles.yml` is looked for next to
   it (`options.profile`: another folder, relative to the project);
3. each command runs in turn, with the `options.target` target (`dev` by default);
4. a `GRAAL_RUN_RESULTS` line summarises each command, and becomes the run's result in the console.

## 3. Chain commands

`command` accepts a sequence, separated by spaces, commas, semicolons or `+`:

```json
"command": "seed run test"
```

The sequence stops at the first command that fails. Allowed commands: `build`, `run`, `test`,
`seed`, `snapshot`, `compile`, `parse`, `debug`, `list` (`ls`), `source freshness` and
`docs generate`. The others are refused **when the job is written** (`400 INVALID_DEFINITION`):
`deps` would pull packages from the internet, which runs cannot reach, and `docs serve` would open a
server. So put your dbt packages in the archive (`dbt_packages/`).

## 4. Connect a real warehouse, with no password in the profile

The secrets that the job's identity is allowed to read, and that the job lists in `secrets`, become
**environment variables** of the dbt process. The profile reads them through `env_var()`:

```yaml
# profiles.yml
jaffle_shop:
  target: prod
  outputs:
    prod:
      type: postgres
      host: "{{ env_var('PG_HOST') }}"
      port: 5432
      user: "{{ env_var('PG_USER') }}"
      password: "{{ env_var('PG_PASSWORD') }}"
      dbname: analytique
      schema: marts
      threads: 4
```

```bash
# one secret per sensitive value; its name becomes the variable name
SECRET_ID=$(graalctl api /secrets -k secret \
  -d '{"name":"PG_PASSWORD","data":"<password>"}' -o json | jq -r .id)

cat > dbt-secrets.json <<JSON
[
  { "op": "add", "path": "/secrets", "value": ["$SECRET_ID"] },
  { "op": "add", "path": "/options/target", "value": "prod" },
  { "op": "add", "path": "/options/env", "value": { "PG_HOST": "pg.example.internal", "PG_USER": "dbt" } }
]
JSON
graalctl jobs patch "$JOB_ID" -f dbt-secrets.json
```

Non-sensitive values (host, account) go in `options.env`; the password goes in a secret. The
identity must be allowed to read the secret (`Secret Reader` role on that secret: see
[Secure a project](/en/docs/data-platform/guides/secure-project)). A secret name that is not a shell
identifier (`PG-PASSWORD`) is ignored.

For a job's outbound traffic to a host on your network, declare it as a data connection of the
project (**Data connections** screen) and reference it in `options.connections`: the run's network
policy opens only those destinations.

## 5. Pull the project from a git repository

Rather than an archive to upload again at every change, the job can clone your repository at each
run:

```json
"options": {
  "type": "dbt",
  "command": "build",
  "target": "prod",
  "repository": {
    "type": "git",
    "url": "https://git.example.com/data/analytique.git",
    "revision": "main",
    "username": "graal-lecture",
    "password": "<read token>"
  },
  "project_dir": "transformations",
  "instance_type": "Standard_Development_D1_v1"
}
```

- `url` over `https`; the password is sealed in the job, never read back;
- `project_dir` and `profile` are then **relative to the repository** (no leading `/`, no `..`);
- the clone is done by a platform init container: the dbt image has no git.

## 6. Read the run report

```bash
RUN_ID=$(graalctl runs list --job "$JOB_ID" -o id | head -1)
graalctl api /jobs/$JOB_ID/runs/$RUN_ID/report
```

The report gives, for each model and each test, the outcome, the duration, the number of rows
affected and the message; it is kept for 30 days. The models' **lineage** (sources → models) is
emitted by the run and joins the platform's lineage graph (the console's **Lineage** screen).

## Variants

- **On the Iceberg lake through Trino**: a `type: trino` profile pointed at your organization's
  Trino, credentials in secrets as in step 4.
- **Source freshness**: `"command": "source freshness build"` stops the sequence if a source is
  stale.
- **Schedule after loading**: a `job` step for the dbt job in a
  [workflow](/en/docs/data-platform/guides/scheduled-pipeline), depending on the ingestion job.

## Pitfalls

| Symptom                                               | Cause                                                                                      |
| ----------------------------------------------------- | ------------------------------------------------------------------------------------------ |
| `400 INVALID_DEFINITION`: dbt command not allowed     | `deps`, `docs serve` or a typo in `command`                                                |
| `aucun dbt_project.yml dans /workspace`               | The archive is not in `libraries`, or its content is in a subfolder that is too deep       |
| `pas de profiles.yml dans …`                          | The profile is not next to the project: set `options.profile`                              |
| `Env var required but not provided: 'PG_PASSWORD'`    | The secret is not listed in `secrets`, or the identity is not allowed to read it           |
| `501 feature_disabled` (`dbt-adapter/…`)              | Adapter missing from the image: `postgres`, `trino` and `duckdb` only                      |

## Going further

- [Secrets and libraries](/en/docs/data-platform/secrets-and-libraries)
- [A scheduled pipeline](/en/docs/data-platform/guides/scheduled-pipeline)
- [The data catalog](/en/docs/data-platform/catalog): lineage and quality
