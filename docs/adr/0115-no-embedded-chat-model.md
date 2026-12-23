# ADR 0115 — No embedded conversation model: the tenant declares its own

**Date**: 2026-11-09 · **Status**: accepted (Vincent Devillers) · **Scope**: `deploy/graal` (`llm`
component), `runtime-images/llm-cpu`, `graal.systems.ai` · **Replaces** §3 of [ADR 0080](0080-llm-gateway-rag-and-governed-agents.md)
for conversation

## Context

ADR 0080 §3 baked Qwen2.5-0.5B into the `llm-cpu` image so that the gateway would answer without a GPU. This model
calls a tool but fails to conclude in JSON one time in two (`web/apps/mcp/CLAUDE.md`): it proves the technical path,
not a use. On dev and prod, tenants go through the operator platform's LLM gateway, declared as a provider.

## Decision

- The `llm-cpu` image now only serves embeddings (`nomic-embed-text`): RAG stays local and offline.
- `graal.ai.platform-provider.chat-models` is empty by default.
- A call that does not name a model takes the tenant's first active conversation model, in alphabetical order; with
  none, `model_required` says so.
- The provider remains the tenant's (`POST /llm/providers`): no platform key in the chart.

## Consequences

- A fresh installation, offline included, has no conversation until a provider is declared. Assistants, built-in
  agents and RAG answers then fail with an explicit error; RAG search works.
- `dev/smoke/ia-live.sh` declares a provider for the duration of its proof (`GRAAL_IA_LIVE_LLM_*`).
- The `llm` component goes from 2 CPUs and 3 Gi to 1 CPU and 1 Gi of limits.

## What would change our mind

An offline customer asking for a ready-to-use conversation: a model useful for that purpose, on GPU, and not the
return of a demonstration model.
