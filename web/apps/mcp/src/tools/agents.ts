// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';
import { AGENT_NAMES } from '../agents/definitions.ts';
import { DEFAULT_MAX_STEPS, MAX_STEPS_CEILING, runAgent } from '../agents/runtime.ts';
import { id, isoDate, pick } from './shared.ts';
import { defineTool } from './types.ts';

/**
 * La gouvernance des agents vue par un agent (ADR 0080 §6) — les agents connus, leur fil d'appels,
 * l'état d'une validation — et `run_agent`, qui lance un agent intégré (`src/agents/`).
 *
 * Tout est en LECTURE : l'administration des politiques, la révocation et la décision sur une
 * validation sont des gestes HUMAINS (un approbateur ré-authentifié, jamais un jeton machine). Aucun
 * outil ne les expose. `get_approval_status` ne rend pas le corps de l'action figée (scellé par le
 * coffre côté graal-api) : son état et son résumé suffisent à décider de rejouer.
 */

const JSON_TYPE = 'application/json';

const POLICY_FIELDS = [
  'id',
  'name',
  'allowed_operations',
  'allowed_projects',
  'max_requests_per_hour',
  'active_hours',
  'approval_operations',
  'compute_limits',
  'revoked',
  'revoked_reason',
];

export const listAgents = defineTool({
  name: 'list_agents',
  title: 'List governed agents',
  description:
    'The machine principals (identities, applications, MCP agents) seen by graal, with their policy: allowed ' +
    'operations and projects, hourly cap, active hours, operations that need human approval, compute guardrails ' +
    '(compute_limits: allowed instance and job types, maximum run duration, concurrent runs, estimated cost per run ' +
    'and per day: what run_job / create_job may launch), revocation; and their activity over the last hour (calls, ' +
    'denials, pending approvals).',
  readOnly: true,
  inputShape: {},
  operations: [{ method: 'GET', path: '/agents', operationId: 'findAgents' }],
  async run(context) {
    const { data } = await context.api.call<unknown[]>({ method: 'GET', path: '/agents', accept: JSON_TYPE });
    const agents = Array.isArray(data) ? data : [];
    return {
      total: agents.length,
      agents: agents.map((agent) => {
        const out = pick(agent, [
          'principal_id',
          'name',
          'governed',
          'revoked',
          'last_seen',
          'calls_last_hour',
          'denied_last_hour',
          'pending_approvals',
        ]);
        const policy = (agent as { policy?: unknown } | null)?.policy;
        out['policy'] = policy ? pick(policy, POLICY_FIELDS) : null;
        return out;
      }),
    };
  },
});

export const listAgentActivity = defineTool({
  name: 'list_agent_activity',
  title: 'List agent activity',
  description:
    'The recorded calls of agents, newest first: operation, project, outcome (allowed, denied, ' +
    'approval_required, approved_replay), HTTP status and the reason of a denial. Filter by agent ' +
    '(principal_id), by project, or from a date.',
  readOnly: true,
  inputShape: {
    principal_id: id('Agent (principal id, list_agents). Omitted: every agent.').optional(),
    project_id: id('Project. Omitted: every project.').optional(),
    since: isoDate('Only calls at or after this date (ISO 8601).').optional(),
    limit: z.number().int().min(1).max(500).optional().describe('How many events (1-500, default 50).'),
  },
  operations: [{ method: 'GET', path: '/agent-activity', operationId: 'findAgentActivity' }],
  async run(context, args) {
    const query: Record<string, unknown> = { limit: args.limit ?? 50 };
    if (args.principal_id) query['principal_id'] = args.principal_id;
    if (args.project_id) query['project_id'] = args.project_id;
    if (args.since) query['since'] = args.since;
    const { data } = await context.api.call<unknown[]>({
      method: 'GET',
      path: '/agent-activity',
      query,
      accept: JSON_TYPE,
    });
    const events = Array.isArray(data) ? data : [];
    return {
      total: events.length,
      events: events.map((event) =>
        pick(event, [
          'id',
          'created',
          'principal_id',
          'operation_id',
          'method',
          'path',
          'project_id',
          'outcome',
          'status',
          'reason',
          'approval_id',
        ]),
      ),
    };
  },
});

const NEXT_STEP: Record<string, string> = {
  pending: 'Waiting for a human decision: check again later, do not replay yet.',
  approved:
    'Approved: call the same tool again with EXACTLY the same arguments plus approval_id. It passes once.',
  rejected: 'Rejected by a human: do not replay; tell the user.',
  consumed: 'Already used: the approved action ran. A new action needs a new approval.',
  expired: 'Expired: call the tool again without approval_id to ask for a new approval.',
};

export const getApprovalStatus = defineTool({
  name: 'get_approval_status',
  title: 'Get the status of an approval',
  description:
    'The status of a human approval requested for an action of an agent (the approval_id of a pending_approval ' +
    'result): pending, approved, rejected, consumed or expired, who decided and when, and what to do next. ' +
    'An agent can always read its own approvals.',
  readOnly: true,
  inputShape: { approval_id: id('Id of the approval (from a pending_approval result).') },
  operations: [{ method: 'GET', path: '/approvals/{approvalId}', operationId: 'findAgentApprovalById' }],
  async run(context, args) {
    const { data } = await context.api.call<Record<string, unknown>>({
      method: 'GET',
      path: `/approvals/${encodeURIComponent(args.approval_id)}`,
      accept: JSON_TYPE,
    });
    // Jamais `body` : c'est l'action figée, scellée par le coffre de graal-api.
    const out = pick(data, [
      'id',
      'status',
      'operation_id',
      'method',
      'path',
      'project_id',
      'summary',
      'requested',
      'expires',
      'decided_by',
      'decided_at',
      'comment',
      'consumed_at',
      'outcome_status',
    ]);
    return { ...out, next_step: NEXT_STEP[String(out['status'])] ?? null };
  },
});

export const runAgentTool = defineTool({
  name: 'run_agent',
  title: 'Run a built-in graal agent',
  description:
    'Run one of the built-in agents of graal on a project, through the LLM gateway and under the identity and ' +
    'policy of this session. exploitation: diagnoses a failed run, read-only (runs, logs, job, run files) and ' +
    'returns the probable cause, the log lines quoted as evidence and a proposed action. data-engineer: turns ' +
    'a need into a low-code DAG verified by the engine (catalog, templates, generate_pipeline, verify_dag) and ' +
    'explains it; it never creates a job. Returns the status (completed, max_steps, token_limit, ' +
    'pending_approval, llm_error), the structured result and every tool call made.',
  readOnly: true,
  inputShape: {
    agent: z.enum(AGENT_NAMES).describe('Which built-in agent to run.'),
    project_id: id('Project the agent works on (every tool call is scoped to it; tokens are charged to it).'),
    input: z
      .string()
      .min(1)
      .max(8000)
      .describe('What to do, in natural language (a failed run to explain, a pipeline need).'),
    max_steps: z
      .number()
      .int()
      .min(1)
      .max(MAX_STEPS_CEILING)
      .optional()
      .describe(`Cap on model calls (default ${DEFAULT_MAX_STEPS}, at most ${MAX_STEPS_CEILING}).`),
    model: z
      .string()
      .min(1)
      .max(128)
      .regex(/^[A-Za-z0-9][A-Za-z0-9._:/-]*$/, 'model: letters, digits, ".", "_", ":", "/" or "-" only')
      .optional()
      .describe(
        'Alias of the model (list_llm_models). Omitted: GRAAL_AGENT_MODEL, else the gateway default.',
      ),
  },
  operations: [
    {
      method: 'POST',
      path: '/llm/v1/chat/completions',
      operationId: 'createChatCompletion',
      when: 'à chaque étape ; les outils de la liste blanche appellent ensuite leurs propres opérations',
    },
  ],
  async run(context, args) {
    // Import différé : le catalogue contient cet outil (pas de cycle à l'évaluation des modules).
    const { TOOLS } = await import('./index.ts');
    return runAgent(context, {
      agent: args.agent,
      projectId: args.project_id,
      input: args.input,
      tools: TOOLS,
      maxSteps: args.max_steps,
      model: args.model,
    });
  },
});

export const agentReadTools = [listAgents, listAgentActivity, getApprovalStatus, runAgentTool];
