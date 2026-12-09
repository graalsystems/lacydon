---
title: Quickstart
description: From zero to a Python job that runs and whose logs you read — the exact call sequence, with the three traps that cost an hour each.
---

This page leads to **a first successful run** on graal Data Platform: get a token, create a
project, upload code, create a job, start it, read its logs. Everything goes through the API — the same one the console uses,
there is no privileged API reserved for the interface.

**Prerequisites**: an installation that answers (see [installation](/en/docs/data-platform/installation)), an
account in your tenant's authentication realm, and the `Project Owner` or `Tenant Administrator`
role.

## 0. The two headers that never change

Every request carries:

```
Authorization: Bearer <token>
X-Tenant: <your-tenant>
```

**`X-Tenant` is what selects the authentication realm**, not the URL. A request without that header
is not "for the default tenant": it is incomplete.

## 1. Get a token

```bash
GRAAL_API=https://app.example.com/api/v1
TENANT=energie-demo

TOKEN=$(curl -s -X POST \
  "https://identity.example.com/realms/$TENANT/protocol/openid-connect/token" \
  -d grant_type=password -d client_id=graal-ui \
  -d "username=$USER_EMAIL" -d "password=$USER_PASSWORD" \
  | python3 -c 'import sys,json; print(json.load(sys.stdin)["access_token"])')
```

The password flow is **off by default** on the console's client
(`GRAAL_KEYCLOAK_UI_DIRECT_ACCESS_GRANTS=false`): it only works on an installation that has opened it,
typically a development one. Elsewhere, use an application's credentials:

```bash
TOKEN=$(curl -s -X POST \
  "https://identity.example.com/realms/$TENANT/protocol/openid-connect/token" \
  -d grant_type=client_credentials -d "client_id=$APP_ID" -d "client_secret=$APP_SECRET" \
  | python3 -c 'import sys,json; print(json.load(sys.stdin)["access_token"])')
```

The password flow remains convenient for a try-out. For anything durable — a script, an integration, an
agent — create an **application** and use its machine credentials rather than your own (see
[roles and permissions](/en/docs/data-platform/roles-and-permissions)).

## 2. Create a project

The media type carries the resource name. **This is the first trap**:

```bash
curl -s -X POST "$GRAAL_API/projects" \
  -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT" \
  -H 'Content-Type: application/vnd.graal.systems.v1.project+json' \
  -d '{"name":"conso-energie","description":"First project"}'
```

:::caution[The media type is the CONTRACT's, to the letter]
`application/vnd.graal.systems.v1.<type>+json`, where `<type>` is the exact resource name in the
contract: `instance-type` and not `instancetype`, `blobmetadata` and not `blob-metadata`. Getting
it wrong does not produce a helpful message — it produces a media-type refusal.
:::

## 3. Create the execution identity

A job runs **under an identity**, which is not you.

```bash
curl -s -X POST "$GRAAL_API/identities" \
  -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT" \
  -H 'Content-Type: application/vnd.graal.systems.v1.identity+json' \
  -d '{"name":"exec-conso","description":"Execution identity for the project jobs"}'
```

:::caution[Without an identity, the run receives neither code nor secret]
`identity_id` is required only when the job declares secrets (otherwise 400 `MISSING_PARAMETER`). But
the identity is what fetches the libraries and secrets when the run starts: without it, the job's file
never reaches `/workspace`. Create it first.
:::

## 4. Upload the code

A job's code is not pasted into its definition: it arrives through a **library**. You upload the
file, the API returns a key, and the scheduler copies it into `/workspace` before start-up.

```bash
cat > first_job.py <<'PY'
import os
print("run:", os.environ.get("GRAAL_RUN"))
print("hello from graal")
PY

KEY=$(curl -s -X POST "$GRAAL_API/libraries" \
  -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT" \
  -F file=@first_job.py \
  | python3 -c 'import sys,json; print(json.load(sys.stdin)[0]["key"])')
```

## 5. Create the job

```bash
JOB=$(curl -s -X POST "$GRAAL_API/projects/$PROJECT_ID/jobs" \
  -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT" \
  -H 'Content-Type: application/vnd.graal.systems.v1.job+json' \
  -d "{
    \"name\": \"first-job\",
    \"identity_id\": \"$IDENTITY_ID\",
    \"timeout_seconds\": 900,
    \"max_retries\": 0,
    \"libraries\": [{\"type\": \"file\", \"key\": \"$KEY\"}],
    \"options\": {
      \"type\": \"python\",
      \"file\": \"first_job.py\",
      \"instance_type\": \"Standard_Development_D1_v1\"
    }
  }" | python3 -c 'import sys,json; print(json.load(sys.stdin)["id"])')
```

This first job is of type `python`. The other types (`bash`, `spark`, `lowcode` and the
specialised types) are described on the [jobs and workflows](/en/docs/data-platform/jobs-and-workflows) page.

## 6. Start a run

```bash
curl -s -X POST "$GRAAL_API/jobs/$JOB/runs" \
  -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT" \
  -H 'Content-Type: application/vnd.graal.systems.v1.jobrun+json' \
  -d "{\"infrastructure_id\": \"$INFRA_ID\"}"
```

:::caution[`infrastructure_id` is mandatory]
Without it (or without `device_id`, for a run on an edge device), the API answers that **at least
one infrastructure** is needed. List the ones on your
installation with `GET /infrastructures` and pick one.
:::

## 7. Read the logs

Logs are paginated **by cursor**, not by page: you call again with the cursor returned by the
previous call and you get the continuation. That is what makes it possible to follow a run live
without re-reading from the beginning.

```bash
curl -s "$GRAAL_API/jobs/$JOB/runs/$RUN/logs" \
  -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT" -D -
```

The response's `X-Cursor` header is what you send back on the next request, as the `cursor`
parameter (`…/logs?cursor=<value>`). With `graalctl`, all of the above fits in one command:
`graalctl jobs run "$JOB" --follow`.

## If nothing happens

A run that starts and never completes, **with no message**, almost always has the same cause: the
internal URL of the API is not configured, so the workload cannot call the platform back to report
progress. It is the most expensive failure on the list because every visible signal is green — see
[troubleshooting](/en/docs/data-platform/troubleshooting).

## What next

- [Use cases and guides](/en/docs/data-platform/use-cases) — twelve complete walkthroughs, from a CSV
  queried in SQL to a served model
- [Concepts and vocabulary](/en/docs/data-platform/concepts) — if a word on this page was unclear
- [Secrets and libraries](/en/docs/data-platform/secrets-and-libraries) — let your job reach a database
- [Jobs and workflows](/en/docs/data-platform/jobs-and-workflows) — schedule, chain
- [REST API](/en/docs/data-platform/api) — pagination, errors, edits through JSON Patch
- [AI agents (MCP)](/en/docs/data-platform/mcp) — have an agent do all of the above
