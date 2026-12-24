// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { AuthError } from '../auth/token.ts';
import { ConfigError, UnknownTenantError } from '../config.ts';

/**
 * Translation of an error into an MCP tool response.
 *
 * Principle: **contract errors are passed up as they are**. A `501 feature_disabled` is not
 * an outage — it is the normal response of a feature disabled by the v1 scope (rule 2 of
 * `CLAUDE.md`: never 404). The calling agent must be able to tell it apart from an incident, so the
 * payload carries `kind`, `status`, `code` and a plain explanation.
 */

export type ToolErrorKind =
  | 'feature_disabled'
  | 'unauthorized'
  | 'forbidden'
  | 'not_found'
  | 'api_error'
  | 'auth_error'
  | 'config_error'
  | 'unknown_tenant'
  | 'out_of_scope'
  | 'precondition_failed'
  | 'unavailable'
  | 'rate_limited'
  | 'query_refused'
  | 'query_failed'
  | 'transport_error'
  // Agent governance, enforced by graal-api (ADR 0080 §6): explicit policy refusals.
  | 'agent_revoked'
  | 'agent_not_allowed'
  | 'agent_outside_hours'
  | 'agent_rate_limited'
  // COMPUTE guardrails of the policy, at run launch: type, cost, capacity.
  | 'agent_compute_not_allowed'
  | 'agent_cost_limit'
  | 'agent_capacity_limit'
  | 'approval_pending'
  | 'approval_rejected'
  | 'approval_invalid'
  // LLM gateway (ADR 0080 §2): the project's token budget is exhausted.
  | 'llm_quota_exceeded';

export type ToolErrorPayload = {
  error: true;
  kind: ToolErrorKind;
  message: string;
  status?: number;
  code?: string;
  hint?: string;
  /** `Retry-After` of the response (503/504, 429), in seconds: the agent can retry after that delay. */
  retry_after_seconds?: number;
  /** Refusal of a replay (`APPROVAL_PENDING`…): the approval in question. */
  approval_id?: string;
  details?: unknown;
};

/** Local refusal: the agent goes outside the scope its configuration grants it. */
export class OutOfScopeError extends Error {
  readonly hint: string;
  constructor(message: string, hint: string) {
    super(message);
    this.name = 'OutOfScopeError';
    this.hint = hint;
  }
}

/**
 * Local refusal: the installation lacks something the tool cannot make up
 * (an identity, an instance type). Fixing it is a human action, hence `hint`.
 */
export class PreconditionError extends Error {
  readonly hint: string;
  constructor(message: string, hint: string) {
    super(message);
    this.name = 'PreconditionError';
    this.hint = hint;
  }
}

/** The codes of `queryDataWarehouse` (graal-api, `system.StandardErrorCodes`) and what they tell the agent. */
const QUERY_ERRORS: Record<string, { kind: ToolErrorKind; hint: string }> = {
  DATAWAREHOUSE_QUERY_INVALID: {
    kind: 'query_refused',
    hint: 'A single read statement (SELECT, WITH, SHOW, DESCRIBE, EXPLAIN): rewrite the query.',
  },
  DATAWAREHOUSE_QUERY_FORBIDDEN: {
    kind: 'query_refused',
    hint: 'The query reads outside the warehouse (other schema, other catalog, other tenant): read only the tables that `SHOW TABLES` returns. Do not retry as is.',
  },
  DATAWAREHOUSE_TABLE_FORBIDDEN: {
    kind: 'query_refused',
    hint: 'You cannot read one of the tables, or it does not exist: use a table the catalogue lists, or ask its owner for access. Do not retry as is.',
  },
  DATAWAREHOUSE_QUERY_FAILED: {
    kind: 'query_failed',
    hint: 'The engine refused the query (syntax, unknown column or table): read `message`, fix it, retry.',
  },
  DATAWAREHOUSE_QUERY_TIMEOUT: {
    kind: 'query_failed',
    hint: 'The query exceeded the allotted time: narrow it (WHERE, LIMIT, fewer columns) before retrying.',
  },
};

/**
 * The refusals of agent governance (graal-api, `AgentGovernanceManager`, ADR 0080 §6) and of the
 * gateway budget. Each one tells the agent to do something different: stop (revoked, rejected),
 * change course (out of policy), wait (hours, rate, approval pending), ask for a new approval
 * (different fingerprint, already consumed, expired).
 */
const GOVERNANCE_ERRORS: Record<string, { kind: ToolErrorKind; hint: string }> = {
  AGENT_REVOKED: {
    kind: 'agent_revoked',
    hint: 'This agent has been revoked by a human: stop, retry nothing, tell the user.',
  },
  AGENT_OPERATION_NOT_ALLOWED: {
    kind: 'agent_not_allowed',
    hint: 'The agent’s policy does not allow this operation: do not retry, take another route or ask a human to widen the policy.',
  },
  AGENT_PROJECT_NOT_ALLOWED: {
    kind: 'agent_not_allowed',
    hint: 'The agent’s policy does not allow this project: stay within the allowed projects.',
  },
  AGENT_OUTSIDE_HOURS: {
    kind: 'agent_outside_hours',
    hint: 'Outside the agent’s activity hours (UTC): do not retry before the next allowed window.',
  },
  AGENT_RATE_LIMITED: {
    kind: 'agent_rate_limited',
    hint: 'The agent’s hourly request limit is reached: wait for Retry-After, do not chain calls.',
  },
  // Compute guardrails of the policy (graal-api, `AgentComputeManager`), judged at run launch: the API
  // message names the limit AND the allowed list; the agent picks another type, another size, or stops.
  AGENT_JOB_TYPE_NOT_ALLOWED: {
    kind: 'agent_compute_not_allowed',
    hint: 'The agent’s policy does not allow this job type (the message lists the allowed types): choose an allowed type, do not retry as is.',
  },
  AGENT_INSTANCE_TYPE_NOT_ALLOWED: {
    kind: 'agent_compute_not_allowed',
    hint: 'The agent’s policy does not allow this instance type (the message lists those that are): rerun with an allowed `instance_type` (list_instance_types), or ask a human to widen the policy.',
  },
  AGENT_RUN_DURATION_UNENFORCEABLE: {
    kind: 'agent_compute_not_allowed',
    hint: 'The policy caps the duration of a run, and a continuous job has no deadline to cap: run a non-continuous job.',
  },
  AGENT_RUN_COST_EXCEEDED: {
    kind: 'agent_cost_limit',
    hint: 'The estimated maximum spend of this run (price × deadline) exceeds the policy limit: take a smaller instance type, or a job with a shorter deadline, or ask a human to raise the limit.',
  },
  AGENT_RUN_COST_UNBOUNDED: {
    kind: 'agent_cost_limit',
    hint: 'The policy caps the cost of a run, and this run has no deadline to bound it: run a non-continuous job, with a deadline (timeout_seconds).',
  },
  AGENT_RUN_COST_UNKNOWN: {
    kind: 'agent_cost_limit',
    hint: 'The policy caps the cost, and the price grid has no price for this instance type: choose a priced type, or ask a human to price this one. Do not retry as is.',
  },
  AGENT_CONCURRENT_RUNS_EXCEEDED: {
    kind: 'agent_capacity_limit',
    hint: 'Too many runs of this agent are already in progress (policy limit): wait for a run to finish (list_runs), then launch again; do not launch in bursts.',
  },
  AGENT_DAILY_COST_EXCEEDED: {
    kind: 'agent_capacity_limit',
    hint: 'The estimated spend limit of the last 24 h is reached: do not launch again before Retry-After (runs leave the window), or ask a human to raise the limit.',
  },
  APPROVAL_PENDING: {
    kind: 'approval_pending',
    hint: 'The approval has not been given yet: follow get_approval_status, then replay with the same approval_id once "approved".',
  },
  APPROVAL_REJECTED: {
    kind: 'approval_rejected',
    hint: 'A human rejected the action: do not replay it, tell the user.',
  },
  APPROVAL_MISMATCH: {
    kind: 'approval_invalid',
    hint: 'The replayed request is not the one that was approved: replay with EXACTLY the same arguments, or call the tool again without approval_id for a new request.',
  },
  APPROVAL_ALREADY_USED: {
    kind: 'approval_invalid',
    hint: 'This approval has already been used (it is valid once): call the tool again without approval_id for a new request.',
  },
  APPROVAL_EXPIRED: {
    kind: 'approval_invalid',
    hint: 'The approval has expired: call the tool again without approval_id for a new request.',
  },
  APPROVAL_NOT_FOUND: {
    kind: 'approval_invalid',
    hint: 'Unknown approval (or one of another agent): call the tool again without approval_id for a new request.',
  },
  llm_quota_exceeded: {
    kind: 'llm_quota_exceeded',
    hint: 'The project’s token budget is exhausted: do not retry before Retry-After; an administrator can raise the budget (/llm/budgets).',
  },
};

/** The governance (and LLM budget) codes that `toToolErrorPayload` names. */
export const GOVERNANCE_CODES = Object.keys(GOVERNANCE_ERRORS);

type ErrorBody = { message?: string; reason?: string; hint?: string; code?: string };

/**
 * Error body, in graal format (`{code, message}`) or OpenAI format (`{error: {message, type, code}}`,
 * that of `/llm/v1/**`): both are brought to the same shape.
 */
function errorBody(body: unknown): ErrorBody {
  if (typeof body !== 'object' || body === null) return {};
  const inner = (body as { error?: unknown }).error;
  if (typeof inner === 'object' && inner !== null) {
    const openAi = inner as { message?: unknown; code?: unknown };
    return {
      ...(typeof openAi.message === 'string' ? { message: openAi.message } : {}),
      ...(typeof openAi.code === 'string' ? { code: openAi.code } : {}),
    };
  }
  return body as ErrorBody;
}

/** The code of an API error, flat (graal) or nested (OpenAI). */
export function errorCode(error: ApiError): string | undefined {
  return error.code ?? errorBody(error.body).code;
}

/**
 * An agent write subject to human approval: graal-api answered **202**
 * `{code: "approval_required", approval_id, status: "pending", approval_url, replay_header}` and
 * EXECUTED NOTHING. It is not an outage: the tool returns a `pending_approval` result
 * (`pendingApproval`), the agent waits for the decision then replays with `approval_id`.
 */
export class ApprovalRequiredError extends Error {
  readonly approvalId: string;
  readonly approvalUrl: string | undefined;
  readonly replayHeader: string;
  readonly method: string;
  readonly path: string;
  constructor(body: Record<string, unknown>, method: string, path: string) {
    super(typeof body['message'] === 'string' ? body['message'] : 'A human must approve this action.');
    this.name = 'ApprovalRequiredError';
    this.approvalId = String(body['approval_id'] ?? '');
    this.approvalUrl = typeof body['approval_url'] === 'string' ? body['approval_url'] : undefined;
    this.replayHeader =
      typeof body['replay_header'] === 'string' ? body['replay_header'] : 'X-Graal-Approval';
    this.method = method;
    this.path = path;
  }
}

/** Is the body of a 202 the governance one (and not a business 202, e.g. starting a workspace)? */
export function isApprovalRequired(body: unknown): body is Record<string, unknown> {
  return (
    typeof body === 'object' &&
    body !== null &&
    (body as { code?: unknown }).code === 'approval_required' &&
    typeof (body as { approval_id?: unknown }).approval_id === 'string'
  );
}

export type PendingApproval = {
  status: 'pending_approval';
  pending_approval: true;
  tool: string;
  approval_id: string;
  approval_url?: string;
  replay_header: string;
  operation: string;
  message: string;
  next_steps: string;
};

/** Structured result (not an error) of a tool whose action awaits human approval. */
export function pendingApproval(
  tool: string,
  error: ApprovalRequiredError,
  replayable: boolean,
): PendingApproval {
  return {
    status: 'pending_approval',
    pending_approval: true,
    tool,
    approval_id: error.approvalId,
    ...(error.approvalUrl ? { approval_url: error.approvalUrl } : {}),
    replay_header: error.replayHeader,
    operation: `${error.method} ${error.path}`,
    message: `${error.message} — nothing was executed.`,
    next_steps: replayable
      ? `A re-authenticated human must approve the request (console, "Approvals" screen). Follow get_approval_status with approval_id=${error.approvalId}, then call ${tool} again with EXACTLY the same arguments and approval_id=${error.approvalId}: the request goes through once.`
      : `A human must approve this read (console, "Approvals" screen); this tool cannot replay it: tell the user.`,
  };
}

export function toToolErrorPayload(error: unknown): ToolErrorPayload {
  if (error instanceof ApiError) {
    const body = errorBody(error.body);
    if (error.isFeatureDisabled) {
      return {
        error: true,
        kind: 'feature_disabled',
        status: 501,
        code: 'feature_disabled',
        message:
          body.message ??
          'This feature is disabled on this installation (v1 scope). This is not an outage: the REST contract remains stable and answers 501 `feature_disabled`, never 404.',
        hint: body.hint ?? 'Do not retry: take another route or tell the user.',
        details: error.body,
      };
    }
    // 503 `DATABASE_BUSY` / 504 `DATABASE_TIMEOUT` (R2DBC pool, 2eb44025): the OPPOSITE of a 501.
    // The feature exists, the database is momentarily busy: retrying makes sense, after Retry-After.
    if (error.isBusy) {
      const delay = error.retryAfterSeconds;
      return {
        error: true,
        kind: 'unavailable',
        status: error.status,
        ...(error.code ? { code: error.code } : {}),
        message:
          body.message ??
          body.reason ??
          `The graal database is momentarily ${error.status === 504 ? 'too slow' : 'busy'} (HTTP ${error.status}).`,
        hint:
          delay === undefined
            ? 'Retry in a few seconds, once; if it persists, tell the user.'
            : `Retry in ${delay} s (Retry-After), once; if it persists, tell the user.`,
        ...(delay === undefined ? {} : { retry_after_seconds: delay }),
        details: error.body,
      };
    }
    // Agent governance and LLM budget: the named code wins over the status (a 429
    // AGENT_RATE_LIMITED is not a general rate limit, a 403 AGENT_REVOKED is not an RBAC one).
    const code = errorCode(error);
    const governance = code ? GOVERNANCE_ERRORS[code] : undefined;
    if (code && governance) {
      const delay = error.retryAfterSeconds;
      const approvalId = (error.body as { approval_id?: unknown } | undefined)?.approval_id;
      return {
        error: true,
        kind: governance.kind,
        status: error.status,
        code,
        message: body.message ?? body.reason ?? `graal-api refused the agent’s call (${code}).`,
        hint: governance.hint,
        ...(delay === undefined ? {} : { retry_after_seconds: delay }),
        ...(typeof approvalId === 'string' ? { approval_id: approvalId } : {}),
        details: error.body,
      };
    }
    // 429: the client has already waited and replayed once (`api/client.ts`, debt 4). What gets here
    // is a second refusal, or an announced wait too long to be done on the agent's behalf.
    if (error.status === 429) {
      const delay = error.retryAfterSeconds;
      return {
        error: true,
        kind: 'rate_limited',
        status: 429,
        ...(error.code ? { code: error.code } : {}),
        message:
          body.message ?? body.reason ?? 'Too many requests: graal is rate limiting this caller (HTTP 429).',
        hint:
          delay === undefined
            ? 'Slow down: wait before retrying, and do not chain calls in a loop.'
            : `Wait ${delay} s (Retry-After) before retrying; do not chain calls in a loop.`,
        ...(delay === undefined ? {} : { retry_after_seconds: delay }),
        details: error.body,
      };
    }
    // SQL queries (`queryDataWarehouse`, `query_sql`): a refusal of the query is not an outage,
    // nor is an engine failure. The contract code tells them apart; the agent rewrites its query.
    const query = code ? QUERY_ERRORS[code] : undefined;
    if (query) {
      return {
        error: true,
        kind: query.kind,
        status: error.status,
        code: code!,
        message: body.message ?? body.reason ?? `The SQL query was refused (HTTP ${error.status}).`,
        hint: body.hint ?? query.hint,
        details: error.body,
      };
    }
    const kind: ToolErrorKind =
      error.status === 401
        ? 'unauthorized'
        : error.status === 403
          ? 'forbidden'
          : error.status === 404
            ? 'not_found'
            : 'api_error';
    return {
      error: true,
      kind,
      status: error.status,
      ...(code ? { code } : {}),
      message: body.message ?? body.reason ?? `The graal API answered HTTP ${error.status}.`,
      ...(body.hint ? { hint: body.hint } : {}),
      ...(kind === 'forbidden'
        ? { hint: body.hint ?? 'The agent’s role does not cover this resource (per-project RBAC).' }
        : {}),
      details: error.body,
    };
  }

  if (error instanceof AuthError) {
    return {
      error: true,
      kind: 'auth_error',
      ...(error.status === undefined ? {} : { status: error.status }),
      message: error.message,
      hint: 'Check the tenant’s graal Application (client credentials) and that Keycloak is reachable.',
      ...(error.detail ? { details: error.detail } : {}),
    };
  }

  if (error instanceof UnknownTenantError) {
    return {
      error: true,
      kind: 'unknown_tenant',
      message: error.message,
      hint: 'The tenant is set by the server configuration, not by a tool argument.',
      details: { known: error.known },
    };
  }

  if (error instanceof OutOfScopeError) {
    return { error: true, kind: 'out_of_scope', message: error.message, hint: error.hint };
  }

  if (error instanceof PreconditionError) {
    return { error: true, kind: 'precondition_failed', message: error.message, hint: error.hint };
  }

  if (error instanceof ConfigError) {
    return { error: true, kind: 'config_error', message: error.message };
  }

  return {
    error: true,
    kind: 'transport_error',
    message: error instanceof Error ? error.message : String(error),
    hint: 'The graal API may be unreachable.',
  };
}
