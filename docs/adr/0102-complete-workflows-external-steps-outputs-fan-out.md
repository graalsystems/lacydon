# ADR 0102: Complete workflows: call steps (HTTP, agent, inference, catalog), sensors, approval, step outputs, fan-out, locks

**Date**: 2026-11-03 · **Status**: proposed · **Scope**: `backend/app` (`WorkflowDag`, `WorkflowCondition`,
`WorkflowTemplate`, `WorkflowEngine`, `scheduler/planning/steps/*`, `WorkflowManager`, `WorkflowHandler`), contract
`merged.yaml` (additions), changelog `job-updates-2026-11-03-workflow-steps`, `web/apps/mcp`, `web/apps/console`
· **Builds on** [ADR 0046](0046-orchestration-lives-in-the-database-workflows-retries-backfill-triggers.md)
(database engine), [ADR 0071](0071-data-connections-of-a-project.md) (connections), [ADR 0063](0063-serving-by-deployment-and-graal-api-relay.md)
(serving), [ADR 0080](0080-llm-gateway-rag-and-governed-agents.md) (LLM gateway, RAG)

## Context

The engine of ADR 0046 keeps state in the database, retries, schedules, backfills and triggers. But as of 2026-11-03,
compared with Airflow, Prefect, Dagster, Kestra and Argo Workflows, the following was missing:

1. **the outputs of one step in the next**: only a `ConditionTask` read the published results
   (`GRAAL_RUN_RESULTS`); no step parameter could receive them;
2. **steps that are not a pod**: API call, agent call, inference, catalog (OpenMetadata,
   already used by client360): one had to write a bash job with `curl`;
3. **conditional waits** (sensors: an object arrives, an API answers, another job has succeeded) and
   **human approval**;
4. **dynamic fan-out** (one step per element of a list, N at a time), a **parallelism cap** per
   run, **named locks** between workflows (the `extract` / `extract-contracts` case of client360, deferred to
   v1.1 by `docs/design/client360-on-graal.md` L2 §2);
5. a **step on an infrastructure other** than the run's;
6. **declared parameters** (type, default, required, allowed values), a **validation** without writing, and
   in the console an editor that could only link a step to ONE previous step.

## Decision

### 1. Step outputs and templates

- Each attempt carries its **`outputs`** (`jsonb` column, 64 KiB at most, exposed by `WorkflowRunStep`): the
  results published by a job or a script (copied from the run at the end of the step), the response of a call step,
  the observation of a sensor, the decision of an approval, the list of outputs of the elements of a fan-out.
- **Expressions** (CLOSED grammar of `WorkflowCondition`, extended): references
  `steps.<step>.status|outputs|results|error`, `params.<name>`, `item`, `item_index`, `run.id|name|logical_date`,
  `workflow.id|name`, `attempt`, `response.status|body|headers` (sensor and HTTP call); paths `.key`, `["key"]`,
  `[0]`; function `len(x)`. `results` remains the historical alias of `outputs`.
- **Templates** `{{ expression }}` in the fields marked "template" in the contract (job, script,
  sub-workflow parameters; HTTP path, query, headers and body; prompt; FQN; prefix; `for_each`). Filters:
  `| json` (serializes), `| default('x')`, `| urlencode`. A string stands for itself, a number or boolean for its
  JSON writing, an object or list for its JSON, `null` for the empty string. A field that is a single `{{ … }}`
  keeps the typed value (`for_each`, `input`).
- **Nothing is executed**: neither Jinja, nor SpEL, nor shell. A referenced step must be an ANCESTOR of the step (checked at
  write time); `item` only exists in a step with `for_each`. A template is never interpolated into the TEXT
  of a script: a script receives its values through `GRAAL_WORKFLOW_PARAMETERS`.

### 2. New step types (executed by graal-api, without a pod)

| Type | What it does |
|---|---|
| `http` | Call to an API through an **`http` connection of the project** (base, secret, CIDRs allowed by `graal.connections.allowed-cidrs`) or a **public** URL (`DestinationPolicy.STRICT`). Expected statuses, success condition on the response |
| `agent` | `llm`: completion through the LLM gateway (project budget, masking), grounded on a RAG index; `a2a`: an Agent2Agent agent (`message/send` then `tasks/get`). ~~`agentic_platform`: a *work item* in graal Agentic Platform~~: **removed on 2026-11-12, §7** |
| `inference` | `endpoint` (project serving, ADR 0063 relay), `llm` (gateway), `openai` (compatible server: vLLM, TGI, Ollama…), `kserve_v2` (Triton, KServe, MLServer) |
| `catalog` | OpenMetadata: `run_ingestion` (and wait), `get_entity`, `check_quality` (fails beyond `max_failures`), `add_lineage` |
| `wait` | Sensor: `http` (until a condition), `object` (objects under a prefix of a bucket), `run` (a successful run of a job or workflow of the project since the start of the run); `poke_interval_seconds`, `soft_fail` |
| `approval` | Waiting for a human decision: `POST /workflows/{id}/runs/{runId}/steps/{step}/decision`; optional `approvers`, `on_timeout` |

**Execution**: an external step is a `running` attempt that the engine advances at every tick (leader).
A call leaves **detached** from the tick (never blocking for other runs), under a **lease** (`lease_until`) that
prevents two simultaneous calls; its intermediate states (id of the *work item*, of the A2A task, of the ingestion
run) are written in `state` before the next wait (`next_poll_at`). A lost START call
(graal-api stopped during the call, lease expired without a result) makes the attempt fail (**at most once**,
like a job attempt reserved without a run, ADR 0046 §2), and the retry (`retries`) applies. Status
polls are idempotent and retried.

**Security**: no destination is free. A connection designates the host (declared by whoever edits the project) and
carries its secret (bound to the project and the host, ADR 0071); a raw URL must be public; `Authorization`,
`Cookie`, `Host`, `Proxy-*` are refused as headers; no redirect followed; response read up to 1 MiB at most,
64 KiB kept. Permissions are checked at write time AND at launch, under the launcher's authorization
(`WorkflowManager#checkTasks`): project connection (`/project/edit`, the permission to use a connection),
endpoint (`/endpoint/read`), RAG index and gateway (the project's `/llm/use`, at launch), bucket
(`/bucket/read`), observed job or workflow (`/job/read`, `/workflow/read`), infrastructure or device of a step
(`/infrastructure/read`, `/device/read`), and always `/run/create` on the project. The calls then leave
under the tenant's system identity, like step runs.

### 3. Fan-out, parallelism, locks, per-step target

- **`for_each`** on any step (except `approval`, milestones, `condition`, `error`): the list is rendered when the step
  launches (1,000 elements at most), one attempt `<step>[i]` per element, `max_parallel` at a time (default 4,
  64 at most), retries per element; the step succeeds if all elements succeed, its outputs are
  `{"items": [...]}`.
- **`max_parallel_tasks`** (workflow): steps in flight at once in a run. **Absent: 16** since 2026-11-05
  (`graal.system.workflow-runner.max-parallel-tasks-default`, `GRAAL_WORKFLOW_MAX_PARALLEL_TASKS_DEFAULT`); a workflow
  may ask for up to 256. Without a bound, a `for_each` of 500 elements launched 500 runs, refused beyond the tenant's
  quota: failed steps instead of a queue.
- **`lock`** (step): named lock of the project; a step waits as long as another `running` step of the same project
  holds the same lock (read from the database at the tick, under the single leader; a race between two simultaneous leaders remains
  theoretically possible, as ADR 0046 says).
- **`infrastructure_id` / `device_id`** (job, script): the step's target replaces the run's.

### 4. Definition

- **`inputs`**: declared parameters (`string`, `number`, `boolean`, `json`, `date`), default, required, `enum`;
  checked at launch (400 `WORKFLOW_INVALID` that names the parameter), defaults set in the run.
- **`POST /projects/{projectId}/workflows/validate`**: full validation without writing (`valid`, `errors`,
  `levels`).
- **`position`** of a step and **`description`**: for the console's graphical editor, with no effect on
  execution.

### 5. Security review of 2026-11-03 (applied)

- **Controlled arming**: creating or modifying a trigger, or creating a backfill that targets a workflow, replays the step
  check of a manual launch UNDER THE CALLER (`WorkflowManagerInputPort#checkLaunchable`): these runs then
  leave under the system identity; without this check, `/run/create` alone was enough to have a connection, the
  LLM gateway or a bucket used through this detour (the defect already existed for job steps).
- **Redacted outputs**: the value of any key with a secret-like name (`token`, `secret`, `password`, `authorization`,
  `api_key`, `credential`, `cookie`, `private_key`) becomes `***` before writing, at any depth: a reader of the
  workflow reads the outputs without having the permissions with which the call was made.
- **Dedicated call pool** (`workflow-step-calls`, 32 threads, queue of 10,000): a slow destination does not saturate the
  `boundedElastic` on which the rest of graal-api depends; a Reactor timeout interrupts the thread, hence the body read.
- **Human approval**: approvers FROZEN in the step state when it starts; ~~a machine token (application,
  agent, MCP server) only decides if it is named among them~~; decision body read after the permission.
  **Amended on 2026-11-12 (deliverable G5', independence criterion IND-8: no product decides a human validation
  of the other)**: an author could name an Application (machine account `client_credentials`) in `approvers`, and
  this Application's token then decided the approval. From now on a machine token (Application, job
  identity, agent, device, MCP server in Application mode) **never** decides (403), named or not; and an `approvers`
  that names a tenant Application or job identity is refused (400 `WORKFLOW_INVALID` that names it) at
  write, validation, launch and replay (`WorkflowManager#checkApprovers`, in `checkTasks`). A
  workflow written before keeps its step waiting for a person and can no longer be relaunched until the list is
  corrected. Proofs: `WorkflowStepsContextTest#approversNeverNameAMachineAccount`, `#aMachineTokenNeverDecides`.
- **Escaped values**: in the `path` of a call or a sensor, a rendered value is an encoded segment (never a
  `/`, `?`, `..` of its own); in a JSON body, the inside of a JSON string. `| json` and `| raw` remain explicit.
- **No oracle**: for a `run` sensor, the read permission comes before the lookup, a single message.

**Hardening of 2026-11-04**: the step client (`WorkflowHttp`, Apache HttpClient 5) resolves the name ONCE,
checks EVERY address obtained (a single forbidden one is enough to refuse) and connects to those addresses, with no second
resolution: the DNS rebinding window is closed (the TLS certificate is still verified against the name); a raw URL only targets
ports 80 and 443; each call has a global deadline (cancellation beyond it, a body served drop by drop no longer
holds a thread); at most `graal.system.workflow-runner.calls-per-tenant` (8) calls in flight per tenant per
replica, the following ones wait for the next tick.

**Decisions of 2026-11-05 (Vincent)**:

1. **Shared egress IP.** Step calls leave from graal-api's IP, common to all the tenants of a
   deployment. Self-hosted: nothing to do, one installation serves one customer. SaaS: **an IP allow list is not
   a boundary between tenants**: a third-party API protects itself with the connection's secret (token, password,
   mTLS), never with the IP alone; this is written here and in the gap register. A dedicated egress IP per tenant
   (egress proxy per tenant) will be a paid option, built at a customer's first request.
2. **`max_parallel_tasks` absent = 16** (§3), adjustable by the platform.
3. **A cron without infrastructure is refused everywhere.** `WorkflowDag#checkWritable` refuses with 400 `WORKFLOW_INVALID` a
   cron-scheduled workflow without `infrastructure_id` or `device_id`: creation, modification, apply by name and
   `POST …/workflows/validate`, hence the console, the API and the MCP server (which sets the infrastructure exposed by default).
   Before, saving succeeded and every occurrence ended in 400. The Oozie import of a coordinator takes
   `infrastructure_id` (additive contract field, required to apply; `import_oozie` resolves it like `run_job`).
   The console editor preselects the tenant's only usable infrastructure and its message leads to the field.
   **Same day, continued**: the target of a cron is READ by whoever sets it (`ScheduleTarget`, jobs and workflows: creation,
   modification that changes the target, `validate`): `/infrastructure/read` or `/device/read`, otherwise a 400 that names it.
   Occurrences leave under the system identity: without this check, `/workflow/edit` or `/job/edit` was enough to run
   runs on an infrastructure that the author cannot target by hand. Chart: `api.workflowMaxParallelTasksDefault`
   (empty = 16, refused outside 1-256).
Same day: an `on_alert` webhook (SLA alert) received neither an `id` nor a signing secret, and a `secret` sent by the
client stayed in the JSON: `NotificationSecrets` only walked `on_start`, `on_success` and `on_failure`. It
now covers all four lists (`NotificationSecretsTest`).

**Proofs on k3d (2026-11-05).** `dev/smoke/orchestration.sh`: `complete` (outputs, condition, `for_each` under
a lock, `run` sensor, approval) and `external` (http sensor, OpenAI-compatible inference, http call whose body
references `steps.resume.outputs.text | json` and `run.id`, against a FAKE local server reached through an `http` connection of the
project) green, the eight other scenarios too; the live MCP suite passes 17/17. Nothing has yet called a real
OpenMetadata, the Agentic Platform, an A2A agent or a real inference server.
Replayed the same day after the decisions of 2026-11-05 (image of 9da5aeaf1: cap 16, cron without a target refused,
`ScheduleTarget`): `cron` green in 291 s (2 runs, graal-api cut, 3 occurrences caught up, unique names), `complete`
green in 33 s; Kubernetes RBAC identical before and after.

### 6. Versions and four eyes (2026-11-04)

- **Revisions**: each creation and each modification that changes the definition writes a revision
  (`s_system.workflow_revision`, increasing number, author, full definition). `GET /workflows/{id}/revisions` lists them
  (most recent first, without the definition), `GET /workflows/{id}/revisions/{n}` returns one with its definition;
  restoring means saving that definition (a new revision). Same permission as reading the workflow.
- **`forbid_self_approval`** on an `approval` step: the run's launcher cannot decide it (403).

### 7. Removal of the `agentic_platform` provider from the `agent` step (2026-11-12, deliverables G1 and G8)

**Why.** Vincent's decision of 12/11 (proposal "The graal offering: two products, one vendor", §2, independence
criterion IND-4): the two products only talk to each other through public protocols: MCP, A2A, OIDC, signed
webhooks ([ADR 0082](0082-two-open-source-products.md) §2). The `agentic_platform` provider, added on 2026-11-04,
called the **private** REST API of the Agentic Platform (`POST /projects/{p}/work-items`, then `GET /work-items/{id}` and its
fields `state_outcome`, `workflow_status`, `pending_request`): a contract imported from a third-party product, which that product
changes at every minor version; a **person** token with full scope in the connection (a machine account cannot
provide it); never run against the product (§5 above: "Nothing has yet called … the Agentic Platform");
no customer. To have an Agentic Platform agent work from a workflow: the `a2a` provider, under a
machine account of the other product.

**What changes.**
- `provider` ∈ {`llm`, `a2a`} (`AgentTask.PROVIDERS`), and the seven fields that only existed for the removed
  provider leave the contract, the domain, the console and the MCP server: `agent_project`, `agent_workflow`, `title`,
  `fields`, `labels`, `budget_usd`, `accept_outcomes`.
- **Explicit refusal, not 501.** Rule 2 of the repository ("a disabled function answers 501 `feature_disabled`") targets an
  *operation* of the contract that exists and that a flag or a missing port turns off: a 501 says "it exists, it is off,
  an operator can turn it back on". Here no operation is disabled (creating, modifying, validating, launching a workflow
  still answer) and the value no longer exists anywhere: nothing turns it back on. It is therefore refused like any unknown
  value of a closed step field: **400 `WORKFLOW_INVALID`** "step 'x': unknown provider '…' (a2a, llm)".
- **A workflow written before fails closed and explicitly**, at every door, never routed to `llm` (the old `default` of
  `AgentStepExecutor.start` did that): it can be **read back** (`GET`, removed fields are ignored on read); it is
  refused at **write** (creation, PATCH, apply: `WorkflowDag.checkWritable`), at **validation**
  (`/workflows/validate`), at **launch** and at **replay** (400, graph check BEFORE writing the run:
  `WorkflowManager.checkGraph`); a run **already in progress** ends `failed`, "invalid graph: …" (`WorkflowEngine`);
  and the executor itself raises the same explicit error (`AgentStepExecutor.unknownProvider`), last line.
- **Non-additive contract correction, the second** (after `StreamPage`, 2026-10-30): one enumeration value and
  seven properties of a request schema removed. Allowed here because no client sent them and keeping them
  would leave another product's contract inside graal's; written and pinned in
  `ContractStabilityTest#agentProvidersAreLlmAndA2aOnly`.
- **Guards (G8).** `docs/check-independence.sh` v2 refuses, outside `docs/`, the tokens of the Agentic
  Platform's private API (`/work-items`, `state_outcome`, `workflow_status`, `pending_request`, `agentic_platform`,
  `chg_` followed by at least 20 characters) in addition to its name; red on `52c5f7dd2` (58 lines, the name rule saw
  none of them), green after this removal (`--rev <revision>` to replay it). `AgentProvidersTest` pins the
  providers to {`llm`, `a2a`}: constant, class constants, contract enumeration, validation.

**What is not verified.** No dev or prod database was re-read: an existing workflow carrying this
provider is not inventoried (query in the PR description). The refusal is the same whether there are any or not.

## Consequences

- Contract: +2 paths, +2 operations, +10 schemas; everything is additive and `NON_EMPTY`. `Task.timeout_seconds` goes from a
  maximum of 86,400 to 604,800 (7 days, reserved for sensors and approvals: the server refuses beyond one day for
  the other types): a widening of the bound, with no effect on an existing client.
- MCP: +1 read, +3 writes: **133 tools, 93 read, 40 write of which 7 destructive, 126 by default**:
  `validate_workflow` (read), `create_workflow`, `update_workflow` (apply by name: the server's only `PUT`,
  a written exception to rule 5 of `web/CLAUDE.md`), `decide_workflow_step` (non-destructive, notified; its description
  asks for an explicit human instruction, and graal-api remains the judge: `/run/create`, `approvers`);
  `get_workflow_run_steps` returns `outputs` and `progress`, `run_workflow` accepts `parameters`.
- Console: a graph editor (nodes, multiple links, panel per type, JSON view, live validation) and a
  run page that shows outputs, progress and approval buttons.
- External steps consume graal-api time (detached calls on `boundedElastic`), no pod: they
  are not billed as runs.

## What would change our mind

- Heavy or numerous calls (thousands of HTTP calls per run): execute them in an `http-runner` pod of the
  runs namespace (network isolation by NetworkPolicy rather than by `DestinationPolicy`).
- A need for a pinned address (`DataConnection.address`) for a call MADE BY graal-api: today only
  graal-api's DNS resolution applies (the `address` only applies to runs, `hostAliases`).

## Amendment of 2026-11-15 (decision D14, MCP + A2A)

- On the graal side only: the `agent` step has two providers, `llm` and `a2a` (the `agentic_platform` provider is
  removed, §7). The `approval` step remains a **data** validation; no graal `approval` just before an `a2a` that
  already validates (one write, one decision, taken in the Agentic Platform).
- Neither cron nor backfill enters Choregos. The journey on the Choregos side falls under its ADR 0113.
- The ADR status (proposed) is not changed by this amendment.
