---
title: Table maintenance
description: Merge small files, expire old snapshots and remove orphan files of an Iceberg table, on demand, on your organization's Trino.
---

A table written in small batches piles up small files and versions, and reads get slower. From a table page of
the [data catalog](/en/docs/data-platform/catalog), in the **Statistics** tab, or through the API, you can ask for
three operations on it:

| Operation              | What it does                                                        | Permission        |
| ---------------------- | ------------------------------------------------------------------- | ----------------- |
| Merge small files      | rewrites the small data files into larger ones                      | `/catalog/edit`   |
| Expire old snapshots   | removes the table versions older than the retention                 | `/catalog/delete` |
| Remove orphan files    | deletes the files older than the retention that no version refers to | `/catalog/delete` |

The last two delete for good: you cannot go back to an expired version. The retention is **7 days at least**.

Merging does not delete the files it replaces: they remain while a version of the table uses them. To free storage,
ask later for **both** expiring old snapshots and removing orphan files, once those versions are older than the
retention.

## What you need

The work is done by your organization's **dedicated Trino**, with the lake catalog. It is not started for you: a
request made while it is stopped waits, and fails after 24 hours. Maintenance uses the resources of that engine
while it runs.

## Following a request

A request is queued, then runs in the background. The page shows its state (queued, running, succeeded, failed,
cancelled), who asked, how long it took and, before and after, the number of data files, their average size, the
size of the current version and the number of snapshots. There is one request at a time per table; one that has
not started can be cancelled. Finished requests are kept 180 days.

Writes can go on while files are merged.

## Through the API

```bash
TABLE="$GRAAL_API/layers/$LAYER/databases/$DATABASE/tables/$TABLE_ID"

# merge the files smaller than 128 MB, then expire the snapshots older than 14 days
curl -s -X POST "$TABLE/maintenance" \
  -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT" -H "Content-Type: application/json" \
  -d '{"operations": ["optimize", "expire_snapshots"], "retention_days": 14, "merge_below_mb": 128}'

# the last requests
curl -s "$TABLE/maintenance" -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT"
```

The platform does not plan maintenance by itself: call the API from your own scheduler when you want it to run
regularly.

## For the operator

| Setting                                            | Default | Effect                                     |
| -------------------------------------------------- | ------- | ------------------------------------------ |
| `GRAAL_ICEBERG_MAINTENANCE_ENABLED`                | `true`  | off: the API answers 501                   |
| `GRAAL_ICEBERG_MAINTENANCE_STATEMENT_TIMEOUT`      | `PT1H`  | longest a single operation may run         |
| `GRAAL_ICEBERG_MAINTENANCE_CONCURRENCY`            | `4`     | requests run at once, one per organization |
| `GRAAL_ICEBERG_MAINTENANCE_ENGINE_WAIT`            | `PT24H` | wait for a running engine before failing   |
| `GRAAL_ICEBERG_MAINTENANCE_HISTORY_RETENTION_DAYS` | `180`   | age of the finished requests erased; `0` keeps them |

Engines deployed before this function was added must be redeployed to refuse a shorter retention set by session.
