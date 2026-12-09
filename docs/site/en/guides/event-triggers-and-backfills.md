---
title: Trigger on an event, replay the past
description: "Step-by-step guide: start a job when a file arrives, when another run ends or through a signed webhook, then replay a schedule over past dates (backfill)."
---

**Goal**: go beyond time-based scheduling alone. A job starts when a file arrives in a
bucket, when another workflow finishes, or when a third-party system calls a signed webhook; and
when a fix requires it, you replay a month of past processing in one request.

## Prerequisites

- a project (`PROJECT_ID`) and a job or workflow to trigger (for example those of the
  [scheduled pipeline](/en/docs/data-platform/guides/scheduled-pipeline));
- the right to start a run of the target, and to read the source;
- `graalctl` logged in to your tenant.

Triggers are created through the API (`POST /projects/{projectId}/triggers`), through the console
(**Triggers** menu) or by an agent (`create_trigger` MCP tool).

## 1. When a file arrives in a bucket

```bash
BUCKET_ID=$(graalctl api /buckets -o json | jq -r '(.content? // .)[0].id')

cat > trigger-fichier.json <<JSON
{
  "name": "nouveau-releve",
  "type": "object_created",
  "source_kind": "bucket",
  "source_id": "$BUCKET_ID",
  "prefix": "entrant/releves/",
  "target_kind": "job",
  "target_id": "$JOB_ID",
  "infrastructure_id": "$INFRA_ID"
}
JSON
graalctl api /projects/$PROJECT_ID/triggers -d @trigger-fichier.json
```

Each object dropped under `entrant/releves/` starts a run of the job. Objects **already present** when
the trigger is created do not set it off. The run receives the trigger's identifier in
`GRAAL_TRIGGER` and the description of the event in `GRAAL_TRIGGER_EVENT`.

`infrastructure_id` says where the run starts; without it, it is the infrastructure of the target's cron
schedule.

## 2. When another run ends

```bash
cat > trigger-chaine.json <<JSON
{
  "name": "apres-le-pipeline-energie",
  "type": "run_completed",
  "source_kind": "workflow",
  "source_id": "$WF_ENERGIE",
  "statuses": ["complete"],
  "target_kind": "workflow",
  "target_id": "$WF_RAPPORT"
}
JSON
graalctl api /projects/$PROJECT_ID/triggers -d @trigger-chaine.json
```

`statuses` chooses which endings trigger: `complete` (the default), `failed`, `killed`. A
trigger on `["failed"]` starts, for example, a diagnostic or remediation job.

This is the way to chain two workflows owned by different teams, without merging them into
a single graph.

## 3. Through a signed webhook

```bash
cat > trigger-webhook.json <<JSON
{ "name": "fin-export-erp", "type": "webhook", "target_kind": "job", "target_id": "$JOB_ID" }
JSON
graalctl api /projects/$PROJECT_ID/triggers -d @trigger-webhook.json -o json | jq '{id, hook_url, secret}'
```

The response returns `hook_url` (the public address to call) and `secret`, **only once**: store it
in the calling system's vault. A new secret is obtained with
`POST /triggers/{triggerId}/secret`.

The caller signs each request; no token is required:

```bash
BODY='{"lot":"2026-11-30","lignes":12840}'
TS=$(date +%s)
SIG=$(printf '%s.%s' "$TS" "$BODY" | openssl dgst -sha256 -hmac "$TRIGGER_SECRET" -hex | sed 's/^.* //')

curl -s -X POST "$HOOK_URL" \
  -H 'Content-Type: application/json' \
  -H "X-Graal-Timestamp: $TS" \
  -H "X-Graal-Signature: sha256=$SIG" \
  -H "X-Graal-Delivery: export-erp-2026-11-30" \
  -d "$BODY"
```

- `202` response: a run is started;
- the timestamp must be within five minutes of the server's clock;
- `X-Graal-Delivery` deduplicates: a delivery already received starts nothing and answers `200`;
- a JSON body of 3,000 characters at most is passed to the run in `GRAAL_TRIGGER_EVENT`;
- every refusal (unknown or disabled trigger, wrong signature, timestamp out of range) returns the
  same `401`, without saying which.

## 4. See what a trigger started

```bash
graalctl api /projects/$PROJECT_ID/triggers           # the triggers, without their secret
graalctl api /triggers/<TRIGGER_ID>/events            # each event and the run it started
```

To suspend a trigger without losing it:

```bash
graalctl api -X PATCH /triggers/<TRIGGER_ID> -d '[{"op":"replace","path":"/enabled","value":false}]'
```

## 5. Replay a schedule over past dates (backfill)

A backfill creates **one run per occurrence of the target's cron schedule** over the requested
range. Each run receives the date it processes in `GRAAL_LOGICAL_DATE`: your code must read
this variable rather than today's date.

```python
import os, datetime
jour = datetime.date.fromisoformat(os.environ["GRAAL_LOGICAL_DATE"][:10])
```

To replay November, three runs at a time at most:

```bash
cat > backfill.json <<'JSON'
{ "start": "2026-11-01T00:00:00Z", "end": "2026-11-29T23:59:59Z", "max_parallel": 3 }
JSON
BF=$(graalctl api /jobs/$JOB_ID/backfills -d @backfill.json -o json | jq -r .id)
graalctl api /jobs/$JOB_ID/backfills/$BF        # total, pending, launched, succeeded, failed
```

- the target must have a **cron** schedule: it is what provides the occurrences;
- `end` cannot be in the future;
- `max_parallel` ranges from 1 to 5;
- the runs go through the same path as a manual run, quotas included;
- a workflow is replayed the same way: `POST /workflows/{workflowId}/backfills`;
- a running backfill is cancelled with `DELETE /jobs/{jobId}/backfills/{backfillId}`.

## Pitfalls

| Symptom                                          | Cause                                                                                      |
| ------------------------------------------------ | ------------------------------------------------------------------------------------------ |
| The bucket trigger does not start                | The file was already there when the trigger was created, or it is not under `prefix`      |
| `401` on the webhook                             | Signature computed on a different body (spaces, line break), or clock skew                 |
| The backfill is refused                          | The target has no cron schedule, or `end` is in the future                                 |
| All the backfill's runs process the same date    | The code reads today's date instead of `GRAAL_LOGICAL_DATE`                                |

## Go further

- [A scheduled pipeline](/en/docs/data-platform/guides/scheduled-pipeline)
- [Jobs and workflows](/en/docs/data-platform/jobs-and-workflows)
- [AI agents (MCP)](/en/docs/data-platform/mcp): `create_trigger`, `list_trigger_events`,
  `create_backfill`, `get_backfill`
