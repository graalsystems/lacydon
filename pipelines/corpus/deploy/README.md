# Deploying the corpus pipeline

This directory contains templates to instantiate: five jobs and two workflows. Nothing in it is
applicable as is; all identifiers and secrets are `<...>` placeholders.

## Jobs (`jobs/*.json`)

Type `dlt`, one job per stage (`extract`, `clean`, `load`, `acl-refresh`, `verify`), module
`graal_corpus.<step>`, `project_dir` `pipelines/corpus`, `python_path` `pipelines/corpus/src` (both
are read from the repository root, not one from the other). To replace:

- `repository`: URL, revision and credentials of the repository cloned by the init container;
- `connections`: the `id` of an `http` connection of the project to the git repository host (`base_url`
  `https://<host>`): it is what opens network egress for the clone; for `extract` with SharePoint, also an
  unauthenticated `http` connection to `https://<tenant>.sharepoint.com`, where Graph redirects downloads (to be removed without
  SharePoint);
- `docker_image`: the `runtime-images/corpus` image, by its digest or the CI tag;
- the `connection_id` of the bindings.

Bindings (prefixes to respect, or to change through `CORPUS_PREFIX_*`):

| Stage | Bindings |
|---|---|
| extract | `CONFLUENCE` and/or `GRAPH` (type `http`, role `source`), `STORE` (type `s3`, role `destination`) |
| clean | `STORE` |
| load, verify | `STORE`, `ECPHORIA` (Ecphoria data store) |
| acl-refresh | `CONFLUENCE` and/or `GRAPH`, `STORE`, `ECPHORIA` |

Delete the bindings of the sources you do not use.

The `ECPHORIA` binding designates the connection of type `ecphoria` that the platform creates in the project for
a managed data store of engine `ecphoria` (ADR 0109 extended; the `id` of this connection replaces
`<ECPHORIA_STORE_CONNECTION_ID>`). It provides `ECPHORIA_BASE_URL`, `ECPHORIA_API_KEY`,
`ECPHORIA_TENANT` (`default`) and, only if the store address is https, `ECPHORIA_SSLROOTCERT`
(the store serves plain http today: the variable is then absent). The binding **role**
is the access mode:

| Stage | Role | Key delivered | Permission required of the job identity |
|---|---|---|---|
| load, acl-refresh, verify | `destination` | write key (`write-api-key`) | `/datastore/edit` on the data store |

`verify` requires the write key: the counts of `GET /documents/stats` (`documents`, `restricted`) are only complete
for write, service and administration keys, a read-only key only sees unrestricted
documents. With the `source` role, `verify` stops with a configuration error (code 2) rather than declaring a gap
that does not exist.

The administration key can never be bound to a job. The key arrives through the run's Secret, never in
clear text in the Job. The store's NetworkPolicy already admits the tenant's run pods. The store
must be in the same project as the job (a connection from another project is refused), deployed, and its
image pinned by the operator (without an image, its creation answers 501). This binding ran on a cluster
on 2026-12-13; the templates themselves are validated against the contract, not yet launched as is.

The OAuth token of a binding is not renewed during a run: `extract` stops on its own
(`CORPUS_MAX_RUNTIME_MINUTES`, or token expiry) and resumes on the next run. The job timeout
(`timeout_seconds`) must remain longer than this duration.

## Workflows (`workflows/*.json`)

- `corpus-sync`: every night, extract, clean, load of each container (`for_each` on the
  `containers` input, four in parallel), then `verify`. The following steps run even if a
  previous one failed (`trigger_rule: all_done`), because each stage is resumable.
- `corpus-acl-refresh`: every hour, re-reads the permissions and fixes the ACLs.

A cron schedule requires `infrastructure_id`: replace `<ID_INFRASTRUCTURE>`. Also replace the
`ref` `<ID_JOB_...>` with the identifiers of the jobs created.

The `containers` input is a list of `<source>/<container>` (`confluence/ENG`,
`sharepoint/<siteId>/<driveId>`). It is obtained with:

```sh
python -m graal_corpus.containers target=confluence
python -m graal_corpus.containers target=sharepoint site=<siteId>
```

The two workflows sometimes overlap: the container lock makes one of them wait or skip
(code 75), without corrupting the manifest.

The templates are validated against `backend/protocol/src/main/resources/merged.yaml` by
`tests/test_deploy_payloads.py`.
