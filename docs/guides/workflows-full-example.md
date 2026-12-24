# A complete workflow, end to end (ADR 0102)

**Date**: 2026-11-03 · **Status**: example definition; read by the application's mapper and validated by the graph
(`WorkflowDag`) in `WorkflowExampleTest`, which re-reads THIS file; **never run on k3d or on dev**.

A data refresh by dlt, with what ADR 0102 adds: a lock on the dlt state shared between two workflows,
reused step outputs, fan-out per source, quality and OpenMetadata ingestion, summary by an agent,
human approval, notification. The identifiers (`job-*`, `conn-*`) are to be replaced with those of the project.

```json
{
  "name": "client360-rafraichissement",
  "max_active_runs": 1,
  "max_parallel_tasks": 4,
  "inputs": [
    { "name": "mode", "type": "string", "default": "delta", "enum": ["delta", "full"] },
    { "name": "sources", "type": "json", "default": "[\"boond\", \"pennylane\", \"entra\"]" }
  ],
  "tasks": [
    { "type": "wait", "name": "mocks-prets", "sensor": "http", "connection_id": "conn-mocks", "path": "/health",
      "condition": "response.status == 200", "poke_interval_seconds": 30, "timeout_seconds": 900 },
    { "type": "job", "name": "extract", "ref": "job-extract", "depends": ["mocks-prets"],
      "for_each": "{{ params.sources }}", "max_parallel": 1, "lock": "dlt-client360",
      "parameters": ["source={{ item }}", "mode={{ params.mode }}"], "retries": 2, "retry_delay_seconds": 60 },
    { "type": "job", "name": "transform", "ref": "job-dbt-build", "depends": ["extract"], "lock": "marts" },
    { "type": "job", "name": "policies", "ref": "job-apply-policies", "depends": ["transform"], "trigger_rule": "all_done" },
    { "type": "catalog", "name": "quality", "provider": "openmetadata", "connection_id": "conn-openmetadata",
      "action": "check_quality", "entity": "analytics.analytics.marts.fct_pnl", "max_failures": 0, "depends": ["policies"] },
    { "type": "catalog", "name": "lineage", "provider": "openmetadata", "connection_id": "conn-openmetadata",
      "action": "run_ingestion", "pipeline": "analytics.lineage_pipeline", "depends": ["policies"], "timeout_seconds": 3600 },
    { "type": "agent", "name": "resume", "provider": "llm", "depends": ["quality", "lineage"],
      "prompt": "Summarize for the committee: {{ steps.transform.outputs | json }}; quality {{ steps.quality.outputs.success }}/{{ steps.quality.outputs.total }}.",
      "output_format": "text" },
    { "type": "approval", "name": "publish", "depends": ["resume"], "message": "{{ steps.resume.outputs.text }}",
      "timeout_seconds": 86400, "on_timeout": "skip" },
    { "type": "http", "name": "teams", "connection_id": "conn-teams", "method": "POST", "path": "/webhook",
      "body": "{\"text\": \"Published marts: {{ steps.resume.outputs.text | json }}\"}", "depends": ["publish"] }
  ]
}
```

What each line does:

| # | Step | Mechanism |
|---|---|---|
| 1 | `mocks-prets` | HTTP sensor: waits for the API to be healthy, 15 min at most |
| 2 | `extract` | one job run per source (`for_each`), one at a time, under the `dlt-client360` lock that the contracts workflow also holds: the two no longer overlap |
| 3 | `transform` → `policies` | `dbt build`, then permissions reapplied even if dbt fails (`all_done`) |
| 4 | `quality`, `lineage` | OpenMetadata: table quality tests, lineage ingestion awaited until it ends; in parallel |
| 5 | `resume` | the project's LLM gateway (budget, masking) summarizes what the steps published |
| 6 | `publish` | a human approves (`POST …/steps/publish/decision`); with no decision within 24 h, the step is skipped |
| 7 | `teams` | a webhook through a project connection, the agent's text as body |
