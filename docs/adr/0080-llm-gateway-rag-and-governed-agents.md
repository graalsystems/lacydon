# ADR 0080 — The LLM gateway, RAG, assistants and agent governance live in an `ai` context of graal-api

**Date**: 2026-10-10 · **Status**: accepted on 2026-11-15 (§6 reduced) · **Scope**: `backend/` (new context
`graal.systems.ai`, assembly filter `graal.systems.app.agents`), `deploy/graal` (`llm`
component), `runtime-images/llm-cpu`, `web/apps/{console,mcp}` · **Register lines**: F7.5, F7.6,
F7.7, F8.3–F8.7, F6.3, F2.6, F5.6 (notes 3.5, 3.6, 3.7, 3.8 and 3.10 of
`docs/strategy/gap-register.md`)

## Context

The website advertises sovereign generative AI (LLM gateway on the customer's models, RAG on their
documents, code assistant, pipeline described in natural language, dataset documentation)
and governed agents (per-agent policies, human validation of sensitive actions, immediate
revocation, live call feed). None of this existed (`0 vllm, litellm, ollama, openai,
pgvector`). The "complete graal" program of 2026-10-10 requires these functions to run by
default, without 501.

## Decision

### 1. A tenth context, `ai`, in graal-api

Gateway, RAG, assistants, drift and agent governance form the
`graal.systems.ai` context (usual hexagonal layers: model, `port`, `adapter`, `domain`, `api`,
`jdbc`, `upstream`). It keeps its tables in an `s_ai` schema (changelog
`db.changelog-ai-master.xml`). It depends only on the platform; what it needs from the other
contexts goes through `app` bridges (`AiBridges`) or, to check existence and
attachment, through a read-only query on their tables (same choice as
`R2dbcSocialRepositoryAdapterImpl`). `ModularityTest` and `HexagonalArchitectureTest` go from nine to
ten contexts. Why not `system`: it is already the largest context, and other lots are working
on it in parallel.

### 2. The gateway is in graal-api, OpenAI-compatible

- `POST /llm/v1/chat/completions` (SSE if `stream: true`), `POST /llm/v1/embeddings`,
  `GET /llm/v1/models`, under `/api/v1`. An OpenAI client (Continue, jupyter-ai, LangChain, the
  `openai` SDK) plugs into it through its base URL.
- **Two ways to authenticate**: a graal token (user, agent, identity; permission
  `/llm/use` on the project named by `X-Graal-Project`), or a **project key** `gk1.<tenant>.<id>.<secret>`
  (`Authorization: Bearer`), accepted UNDER `/api/v1/llm/v1/` ONLY, like a run token under
  `/iceberg/` (ADR 0029). The key is stored only as a SHA-256 digest; it is returned in clear text
  once, at creation; it can be revoked.
- **Providers** per tenant (`/llm/providers`, URL of an OpenAI-compatible server: vLLM, Ollama,
  llama.cpp, TGI…, key sealed by the vault of ADR 0015) and **models** exposed under an alias
  (`/llm/models`). A **platform** provider (`graal.ai.platform-provider.*`, the chart's `llm`
  component) serves all tenants by default.
- Token **budgets** per project and per day or per month (`/llm/budgets`): atomic reservation
  before the call (prompt estimate + `max_tokens`), reconciliation after. Beyond that: **429
  `llm_quota_exceeded`** with `Retry-After`. Without a written budget, a default cap applies
  (`graal.ai.default-daily-token-limit`).
- **Masking of personal data** before sending to the model (email, phone, IBAN checked
  by its check digits, NIR checked by its check digits, SIREN/SIRET checked with Luhn), enabled by default per project.
- **Usage log** (`/llm/usages`): metadata only (model, tokens, latency, status,
  number of maskings, caller). Never the content. Each call is also a line of the action
  audit log (R2.4), like any write.
- Errors in OpenAI format (`{"error":{"message","type","code"}}`) on `/llm/v1/**`; graal format
  elsewhere.

### 3. The default model runs without a GPU

The chart deploys `llm` (Ollama, MIT) with a small open model **baked into the image**
(`runtime-images/llm-cpu`: Qwen2.5-0.5B-Instruct, Apache-2.0, and nomic-embed-text v1.5,
Apache-2.0): no download at runtime, hence nothing to open for egress, and air-gapped
installation remains possible. PSA restricted pod, uid 10001, read-only rootfs. vLLM (Apache-2.0)
on GPU is a provider like any other.

### 4. RAG in graal's PostgreSQL

Indexes, documents and chunks in `s_ai`; vectors as `real[]`. If the `vector` extension
(pgvector) is available, graal-api creates it and sets up a partial HNSW index per RAG index (dimension
known at creation) and search uses the `<=>` operator; otherwise cosine similarity is
computed in SQL. The function therefore works everywhere, and faster where pgvector is installed. Ingestion:
text, Markdown, PDF (PDFBox, Apache-2.0), or the result of a read-only query on a
warehouse (one row = one chunk). Sourced answer: retrieved chunks are numbered, the model
must cite `[n]`, the response returns the sources.

### 5. Assistants on the gateway

`POST /assist/code` (complete, explain, generate), `POST /graphs/generate` (pipeline described in
natural language → low-code DAG constrained by the schema guide, stripped of any clear-text S3 key, then
checked by the engine, with one correction if the engine refuses), `POST /assist/tables/describe`
(catalog schema + sample read with the caller's permissions + profile → proposed description;
`apply: true` writes it to the catalog, marked `graal.ai.description = generated` until human
validation). All count against the project budget.

In workspaces, Continue (code-server) and jupyter-ai (Jupyter) connect to the
gateway as to any OpenAI server: base URL `…/api/v1/llm/v1` and a project
key. No key is injected into the pod spec (rule 9 of `backend/CLAUDE.md`): the user
creates their own in the console.

### 5 bis. Drift of served models

`POST /endpoints/{endpointId}/samples` logs a served model's inputs (table
`s_ai.inference_sample`); `GET /endpoints/{endpointId}/drift` compares a reference window
(by default the 7 preceding days) with the current window (24 h): PSI per variable (bins at the
reference quantiles, or categories) and two-sample Kolmogorov-Smirnov with its p-value.
This is the interface that serving feeds; Evidently (Apache-2.0), cited by note 3.7, remains an
option for richer reports.

### 6. Agent governance: in graal-api, not only in the MCP

> **Amendment of 2026-11-15 (decision D14, `docs/strategy/offer-2026-11/proposal.md` §2.4): §6 reduced.**
> graal keeps, for any MCP client, the IAM of **its** API (scope, caps, `AGENT_REVOKED` revocation) and the
> validations for ungoverned clients. The work decision engine is in Choregos: **one write, one
> decision**. No new validation feature in graal, no graal `approval` just before an `a2a` step that
> already validates, and the 202 `approval_required` is not turned into an error. Tenant agents (#752):
> closed; `exploitation`, `data-engineer` and narrow data assistants remain. The text below describes the
> built state; it is not extended.

- **Policy** per agent (`/agent-policies`): an identity or an Application (its `clientId`),
  the permitted contract operations (`operationId` patterns), the projects, a cap on requests per
  hour, hours of activity, the operations **subject to validation**.
- An assembly `WebFilter` (`AgentPolicyWebFilter`, after the security chain) maps
  each request of a machine token to its `operationId` (`ContractOperations`) and applies the
  policy: **explicit 403** outside the policy, **403 `AGENT_REVOKED`** as soon as revoked (on the next
  request, without waiting for the token to expire), **202 `approval_required`** for an operation
  subject to validation.
- **Validation**: the request is stored (body encrypted by the vault, digest, expiry);
  the "Approvals" screen shows it; the approver must be a **re-authenticated** human
  (token `auth_time` less than 5 minutes old), different from the agent and from the creator of its identity.
  The agent replays its request with `X-Graal-Approval: <id>`: it goes through once, if its digest is
  the one that was approved. Both actors are in the audit log.
- **Live feed**: every call by an agent (permitted, refused, pending) is recorded and broadcast
  over SSE (`GET /agent-activity/stream`); the "Agents" screen shows it. Between replicas, the identifier
  of each call goes through `ReplicaBus` (`LISTEN`/`NOTIFY`, channel `graal_agent_activity`) and each
  replica reads it back from the database; the list (`GET /agent-activity`) is in the database.
- **Built-in agents** (operations, data engineer): a TypeScript runtime in `apps/mcp` that
  reuses the MCP tools in-process, on the gateway, under the identity and policy of each
  agent.

### 7. MCP

Twelve tools added, all **read** tools (their `POST`s create nothing, but consume the
project budget): `llm_chat`, `list_llm_models`, `list_rag_indexes`, `search_documents`,
`ask_documents`, `generate_pipeline`, `describe_table` (always `apply: false`; writing remains
`set_table_description`), `get_drift`, `list_agents`, `list_agent_activity`,
`get_approval_status`, `run_agent`. The count of ADR 0033 goes from **58 to 70 tools: 53 read,
17 write, of which 4 destructive opt-in, 66 by default** (`READ_TOOL_COUNT`,
`WRITE_TOOL_COUNT`, `TOOL_COUNT`, `DEFAULT_TOOL_COUNT` in `src/tools/index.ts`, checked by
`test/contract.test.ts`). No tool exposes the decision on a validation, the policies,
revocation, keys or budgets: these are human actions. Every existing write returns a
202 `approval_required` as a `pending_approval` result and accepts `approval_id`, which replays the
same request with `X-Graal-Approval` on its single write request; the refusals of §6 and the 429
`llm_quota_exceeded` are named `kind`s. `run_agent` (and `pnpm -C web/apps/mcp agent`) launches the
built-in `exploitation` and `data-engineer` agents, whose allow lists contain only
reads.

## Consequences

- One more context, schema and chart component; the architecture guards count ten
  contexts.
- Prompt content never leaves graal-api for a log. Masking is rule-based: it
  does not claim to find everything (a proper name is not masked); Presidio remains a future option.
- The MCP server is no longer the only guardrail for agents: an agent that calls the API directly is
  subject to the same policy.

## What would change our mind

- A need for advanced multi-provider routing (fallback, balancing): LiteLLM (MIT) upstream, the
  graal gateway keeping keys, budgets and log.
