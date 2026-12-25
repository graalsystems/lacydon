# ADR 0133 — The SQL engine of a tenant asks graal-api before each read

**Date**: 2026-12-24 · **Status**: proposed · **Scope**: `backend/app` (`system/lake`, `system/iceberg`,
the dedicated-engine templates), chart (`polaris.engineDecisions`).

## Context

An add-on module (ADR 0130) may narrow what a person sees of a lake table — rows filtered, columns masked — or
record who read what. graal-api reads the lake for people through the dedicated Trino of the tenant, with one
account for reads and one for writes: the engine knows neither who is asking nor what they may see. Rewriting the
SQL before it is sent would mean parsing every statement as the engine does, and would miss whatever we parse
differently.

Trino has an access control that asks a server speaking the protocol of Open Policy Agent. What Trino 483 does
with it was measured on a running engine:

- one question per operation; the content of `opa.context-file` travels in the body of each;
- the session user is repeated in each question; an impersonation is asked about like any other operation;
- masks and row filters apply to aggregates, predicates, joins, time travel and copies;
- an answer to the row filters **without a `result`** returns every row; every other kind of broken answer refuses;
- an engine refuses to rewrite a table it gets a mask for (`INSERT`, `ALTER TABLE … EXECUTE`);
- `SHOW STATS` computes its bounds on all the rows; `EXPLAIN (TYPE IO)` lists no table when a mask empties the plan;
- the estimates of `EXPLAIN` come from the same bounds: they fall to zero one step above the highest value of the
  whole table, whoever asks.

## Decision

1. **graal-api answers the protocol itself** (`POST /api/v1/lake-decisions/{tenantId}/{datawarehouseId}/{question}`),
   with no policy server in between. The route is in the contract, like every other, and does not exist through the
   ingress: the public host refuses it, and so does graal-api when a proxy relayed the request. The engine proves
   itself with a key of its own warehouse and generation, derived like its passwords, mounted from its Secret and sent
   in the body. The key is checked first; the current and previous generations are accepted.
2. **Every doubt refuses.** A failure answers 503, never an empty object; every success carries `result`.
3. **graal-api says who is asking.** It keeps authenticating with its two accounts and opens each session as a user
   that names the reader (`lake~user~…`, `plan~…`, `lakew~job~…`). The engine lets those accounts, and only them,
   take such a name, and the rights on the lake move from the accounts to the names.
4. **A person is masked, a job is refused.** A job writes what it reads: it gets no mask and no filter, and is
   refused a masked column or a filtered table. The platform itself and table maintenance are not restricted, and
   no module is asked about them.
5. **Metadata tables** (`t$files`, `t$snapshots`…) tell the values of the whole table: they are read only by
   someone nothing of the table is hidden from, over every column the engine has at that moment.
6. **A view that runs as its owner is refused**, whoever the owner is: whoever can write a view (a Spark job, through
   the REST catalog) chooses that owner, the platform included. A view that runs as the caller is judged like a table,
   then the tables under it are judged as the caller; a module is asked about it as a table the catalog does not know.
7. **An engine changes when it is restarted, and only then.** It takes today's access rules, whole, and today's
   addresses (graal-api, the storage): what may be read does not depend on the day an engine was created. Its other
   files stay as they were created, like the image of its pods. The warehouse remembers whether its engine was last
   configured to ask (`engine_decisions`), and graal-api opens its sessions accordingly.
   `graal.lake.engine-decisions`: `auto` (engines started while a module governs the lake) or `always`.

## What does not change

- Without a module, and with `auto`, engines are configured byte for byte as before.
- The read-only account handed to clients of an engine never saw the lake, and still does not. No run (dbt,
  Airflow, notebook) receives an account of the dedicated engine that sees the lake: nothing else changes when an
  engine starts asking.

## Consequences

- A query of the lake costs the engine a few calls to graal-api; answers are computed once per query and table.
  Two replicas of graal-api share nothing and need not.
- graal-api down means no query on the lake of an engine that asks.
- **Installing a module requires restarting each engine** (`POST /datawarehouses/{id}/rotate`, or stop then
  start). Until then, reads of the lake through that engine are refused, with a message that says to restart it. So
  does an update of the platform that changes the rules or the addresses. An engine created before the platform served
  the lake stays without it, restarted or not: its pods have no credential for it. Create it again.
- On an engine that asks, table functions (`table_changes`…) and any operation not listed in `LakeDecisions` are
  refused, also to someone who may read everything.
- `SHOW STATS` is not a statement graal-api accepts from anyone.
- `EXPLAIN`, on an engine that asks, plans without the statistics of the tables (`iceberg.statistics_enabled`, set by
  graal-api on every plan and accepted from a plan only): it shows no estimate, and may differ from the plan of the
  query when it runs.
- The plan of a statement (`EXPLAIN (TYPE IO)`) can only hold it to the schema of the organization: what a person
  may read is decided by the questions of the engine, never deduced from the plan.
