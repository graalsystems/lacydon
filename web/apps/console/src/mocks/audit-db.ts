// SPDX-License-Identifier: Apache-2.0
/**
 * MSW state of the audit log of ACTIONS (`GET /audit/actions`, R2.4). Shapes of the contract
 * (`AuditAction`), validated by `handlers.contract.test.ts`. Clock frozen on the design lab fixtures'
 * `NOW`: screenshots replay identically.
 *
 * The seed mixes the two kinds of principals the screen must distinguish: the human
 * (`USER`, token of the `graal-ui` console) and the MCP agent (`CLIENT`, `azp = agent-mcp`), with
 * RBAC refusals. 60 rows: more than one page (50), so that "Load more" has something to
 * load. Since F8.10 (2026-10-10), each row carries its `actor` (HUMAN, AGENT) and its `kind`
 * (READ for GET/HEAD, WRITE otherwise), and the seed contains READS, which the backend logs.
 */
import type { ContractAuditAction } from '@/features/security/audit-actions/audit-actions-api';
import { NOW } from '@/features/design-lab/fixtures';
import { CURRENT_USER, MOCK_PROJECT_ID } from './db';

const MINUTE = 60_000;
const at = (minutesAgo: number) => new Date(NOW.getTime() - minutesAgo * MINUTE).toISOString();

type Template = Pick<
  ContractAuditAction,
  'action' | 'operation_id' | 'method' | 'resource_type' | 'result' | 'http_status'
> & { path: (n: number) => string; resource?: (n: number) => string };

const AGENT_TEMPLATES: Template[] = [
  {
    action: '/job/create',
    operation_id: 'createJobForProject',
    method: 'POST',
    resource_type: 'job',
    result: 'ALLOWED',
    http_status: 201,
    path: () => `/api/v1/projects/${MOCK_PROJECT_ID}/jobs`,
    resource: (n) => `job_agent_${n}`,
  },
  {
    action: '/run/create',
    operation_id: 'createRunForJob',
    method: 'POST',
    resource_type: 'run',
    result: 'ALLOWED',
    http_status: 201,
    path: (n) => `/api/v1/jobs/job_agent_${n}/runs`,
  },
  {
    action: '/job/edit',
    operation_id: 'updateJob',
    method: 'PATCH',
    resource_type: 'job',
    result: 'ALLOWED',
    http_status: 200,
    path: (n) => `/api/v1/jobs/job_agent_${n}`,
    resource: (n) => `job_agent_${n}`,
  },
  {
    action: '/library/create',
    operation_id: 'uploadLibrary',
    method: 'POST',
    resource_type: 'library',
    result: 'ALLOWED',
    http_status: 201,
    path: () => '/api/v1/libraries',
  },
  {
    // F8.10: an authenticated read is logged too.
    action: '/job/read',
    operation_id: 'findJobsForProject',
    method: 'GET',
    resource_type: 'project',
    result: 'ALLOWED',
    http_status: 200,
    path: () => `/api/v1/projects/${MOCK_PROJECT_ID}/jobs`,
    resource: () => MOCK_PROJECT_ID,
  },
  {
    // An agent trying to create a project without the permission: refused by RBAC.
    action: '/project/create',
    operation_id: 'createProject',
    method: 'POST',
    resource_type: 'tenant',
    result: 'DENIED',
    http_status: 400,
    path: () => '/api/v1/projects',
    resource: () => 'energie-demo',
  },
];

const HUMAN_TEMPLATES: Template[] = [
  {
    action: '/project/read',
    operation_id: 'findProjectById',
    method: 'GET',
    resource_type: 'project',
    result: 'ALLOWED',
    http_status: 200,
    path: () => `/api/v1/projects/${MOCK_PROJECT_ID}`,
    resource: () => MOCK_PROJECT_ID,
  },
  {
    action: '/project/edit',
    operation_id: 'updateProject',
    method: 'PATCH',
    resource_type: 'project',
    result: 'ALLOWED',
    http_status: 200,
    path: () => `/api/v1/projects/${MOCK_PROJECT_ID}`,
    resource: () => MOCK_PROJECT_ID,
  },
  {
    action: '/assignment/create',
    operation_id: 'createRoleAssignment',
    method: 'POST',
    resource_type: 'assignment',
    result: 'ALLOWED',
    http_status: 201,
    path: () => '/api/v1/assignments',
  },
  {
    action: '/secret/read',
    operation_id: 'findSecretById',
    method: 'GET',
    resource_type: 'secret',
    result: 'DENIED',
    http_status: 400,
    path: () => '/api/v1/secrets/sec_s3_energie',
    resource: () => 'sec_s3_energie',
  },
];

function seed(): ContractAuditAction[] {
  const lines: ContractAuditAction[] = [];
  for (let n = 0; n < 60; n++) {
    const agent = n % 3 !== 2;
    const templates = agent ? AGENT_TEMPLATES : HUMAN_TEMPLATES;
    // One counter per kind of principal: each template comes back, for humans as for the agent.
    const template = templates[Math.floor(n / 3) % templates.length]!;
    const resource = template.resource?.(n);
    const projectScoped =
      template.path(n).includes(`/projects/${MOCK_PROJECT_ID}`) ||
      template.action?.startsWith('/job/') ||
      template.action?.startsWith('/run/');
    lines.push({
      id: `aud_${String(n).padStart(3, '0')}`,
      tenant_id: 'energie-demo',
      created: at(n * 7 + 3),
      principal_type: agent ? 'CLIENT' : 'USER',
      principal_id: agent ? 'agent-mcp' : CURRENT_USER.id,
      principal_name: agent ? 'agent-mcp' : CURRENT_USER.username,
      azp: agent ? 'agent-mcp' : 'graal-ui',
      ...(projectScoped ? { project_id: MOCK_PROJECT_ID } : {}),
      resource_type: template.resource_type,
      ...(resource ? { resource_id: resource } : {}),
      action: template.action,
      operation_id: template.operation_id,
      method: template.method,
      path: template.path(n),
      result: template.result,
      http_status: template.http_status,
      request_id: `req-${String(n).padStart(4, '0')}`,
      ip: agent ? '10.42.0.17' : '203.0.113.24',
      actor: agent ? 'AGENT' : 'HUMAN',
      kind: template.method === 'GET' || template.method === 'HEAD' ? 'READ' : 'WRITE',
    });
  }
  // Three of the newest human lines: a query through the SQL endpoint with a personal token (ADR 0139), one
  // written before the token id was kept, and a route whose type has no page in the console.
  const lakeQuery = {
    action: '/query/create',
    method: 'POST',
    path: '/v1/statement',
    resource_type: 'datawarehouse',
    kind: 'READ' as const,
  };
  Object.assign(lines[2]!, lakeQuery, {
    operation_id: undefined,
    resource_id: 'dwh_conso',
    azp: 'personal-token:pt_1',
    external_ref: '20261225_235341_00042_k7m2q',
  });
  Object.assign(lines[5]!, lakeQuery, { operation_id: undefined, azp: 'personal-token' });
  Object.assign(lines[8]!, {
    action: '/follower/read',
    operation_id: 'get_project_followers',
    method: 'GET',
    resource_type: 'follower',
    resource_id: undefined,
    kind: 'READ' as const,
  });
  return lines;
}

let state: ContractAuditAction[] = seed();

export function resetAuditDb(): void {
  state = seed();
}

export const auditDb = {
  /** From the most recent to the oldest, like the backend (`created` then `id` descending). */
  actions: () =>
    [...state].sort(
      (a, b) => (b.created ?? '').localeCompare(a.created ?? '') || (b.id ?? '').localeCompare(a.id ?? ''),
    ),
};
