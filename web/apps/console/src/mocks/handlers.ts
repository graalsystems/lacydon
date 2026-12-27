// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import {
  connectionBindingProblems,
  MAX_CONNECTION_BINDINGS,
  RESERVED_BINDING_PREFIXES,
  type BindingIssue,
} from '@/features/jobs/connection-bindings';
import { sqoopConnectionProblems } from '@/features/jobs/sqoop-connection';
import { isJobType, PROVEN_JOB_TYPES } from '@/features/jobs/types';
import { runtimeEnv } from '@/lib/env';
import { accessHandlers, MASKED_PASSWORD } from './access-handlers';
import { adminHandlers } from './admin-handlers';
import { aiHandlers } from './ai-handlers';
import { forbiddenFor, projectReader, withoutAdmin } from './no-admin';

/** The permissions to create a data resource (ADR 0096), which an ordinary member does not have. */
const DATA_RESOURCE_CREATE = [
  '/stream/create',
  '/datawarehouse/create',
  '/datastore/create',
  '/bucket/create',
  '/catalog/create',
];
import { auditHandlers } from './audit-handlers';
import { billingHandlers } from './billing-handlers';
import { GRAAL_INSTANCE_TYPES, graalCatalogRequested } from './pricing-db';
import { pricingHandlers } from './pricing-handlers';
import { clientErrorsHandlers } from './client-errors-handlers';
import { styleHandlers } from './style-handlers';
import { moduleHandlers } from './module-handlers';
import { secretStoreHandlers } from './secret-store-handlers';
import { kerberosHandlers } from './kerberos-handlers';
import { kerberosK2Handlers } from './kerberos-k2-handlers';
import { scimHandlers } from './scim-handlers';
import { personalTokenHandlers } from './personal-tokens-handlers';
import { mfaHandlers } from './mfa-handlers';
import { catalogueHandlers } from './catalog-handlers';
import { datastoreHandlers } from './datastore-handlers';
import { dataHandlers } from './data-handlers';
import { l07Handlers } from './l07-handlers';
import { egressHandlers } from './egress-handlers';
import { connectionDb } from './l07-db';
import { lowcodeHandlers } from './lowcode-handlers';
import { searchHandlers } from './search-handlers';
import { usageHandlers } from './usage-handlers';
import { mlHandlers } from './ml-handlers';
import { sessionsHandlers } from './sessions-handlers';
import { orchestrationHandlers } from './orchestration-handlers';
import {
  alertsHandlers,
  declaresAi,
  featureDisabled as aiDisabled,
  legacyWebhooks,
  revealOnce,
} from './alerts-handlers';
import { socialHandlers } from './social-handlers';
import { workloadsHandlers } from './workloads-handlers';
import {
  AGENT_ASSIGNMENT_ID,
  AGENT_IDENTITY_ID,
  applyPatch,
  CURRENT_USER,
  db,
  type ContractJob,
  INSTANCE_TYPES,
  logsFor,
  MOCK_PROJECT_ID,
  page,
  permissionsFor,
  servedInstanceType,
} from './db';

/**
 * MSW handlers — paths and shapes strictly those of `packages/api/contract/merged.yaml`.
 * The media type is the contract's (`application/vnd.graal.systems.v1.<resource>+json`):
 * the @graal/api mutator accepts any `Content-Type` containing "json", so a regression
 * on this point would show.
 */
const MEDIA = (resource: string) => ({
  'Content-Type': `application/vnd.graal.systems.v1.${resource}+json`,
});

const base = () => runtimeEnv().apiUrl.replace(/\/+$/, '');
const route = (path: string) => `${base()}${path}`;

/**
 * ADR 0111: p50, p95 and failure rate of finished runs (the duration comes from `run.duration_seconds`,
 * platform).
 */
const jobDurationStats = (finished: ReturnType<typeof db.runs>) => {
  const durations = finished
    .map(
      (run) =>
        (db.runMeasures(run.id).measures as { name: string; value: number }[]).find(
          (item) => item.name === 'run.duration_seconds',
        )?.value,
    )
    .filter((value): value is number => typeof value === 'number')
    .sort((x, y) => x - y);
  if (finished.length === 0) return { window_days: 30, finished: 0 };
  const at = (q: number) => durations[Math.min(durations.length - 1, Math.ceil(q * durations.length) - 1)];
  return {
    window_days: 30,
    finished: finished.length,
    ...(durations.length > 0 ? { duration_p50_seconds: at(0.5), duration_p95_seconds: at(0.95) } : {}),
    failure_rate: finished.filter((run) => run.status === 'failed').length / finished.length,
  };
};

const notFound = (code: string, message: string) =>
  HttpResponse.json({ code, message }, { status: 404, headers: MEDIA('error') });

/**
 * `JobManager#createRunForJob` and `WorkflowManager#createRun`: a run without `infrastructure_id`
 * (nor `device_id`) answers 400 `MISSING_PARAMETER`, with the offending field (ADR 0014 §1). It is the
 * answer the "Run" button received when it sent `{}`.
 */
const missingInfrastructure = () =>
  HttpResponse.json(
    {
      code: 'MISSING_PARAMETER',
      message: 'Parameter infrastructure_id is mandatory',
      errors: [
        {
          field: 'infrastructure_id',
          code: 'MISSING_PARAMETER',
          message: 'Parameter infrastructure_id is mandatory',
        },
      ],
    },
    { status: 400, headers: MEDIA('error') },
  );

/** Body of a `POST …/runs`: the infrastructure (required) and the optional parameters. */
async function runInput(request: Request): Promise<{ infrastructure_id?: string; parameters?: string[] }> {
  const text = await request.text();
  return text ? (JSON.parse(text) as { infrastructure_id?: string; parameters?: string[] }) : {};
}

/**
 * Response of a disabled feature: 501 `feature_disabled`, NEVER 404 (rule 2 of CLAUDE.md).
 * The console must show it as "feature unavailable" — this is what the Costs tab of a job
 * detail checks.
 */
const featureDisabled = (reason: string) =>
  HttpResponse.json(
    { code: 'feature_disabled', message: 'Feature disabled', reason },
    { status: 501, headers: MEDIA('error') },
  );

/** The refusals of `JobManager#checkOptions` for an `apachesqoop` job (ADR 0071), `undefined` if it holds. */
function invalidSqoop(options: Record<string, unknown>) {
  const problems = sqoopConnectionProblems(options);
  if (problems.includes('missingConnect')) {
    return HttpResponse.json(
      {
        code: 'MISSING_PARAMETER',
        message: 'Parameter connection_id (or --connect in command) is mandatory',
      },
      { status: 400, headers: MEDIA('error') },
    );
  }
  if (problems.length > 0) {
    return HttpResponse.json(
      {
        code: 'INVALID_DEFINITION',
        message:
          'connection_id: the connection provides --connect, --username and the password; ' +
          'remove them from command and password_env',
      },
      { status: 400, headers: MEDIA('error') },
    );
  }
  return undefined;
}

/** The text of `ConnectionBindingRules` for a refusal (English, like the server), which names the binding. */
function bindingRefusal(issue: BindingIssue, bindings: unknown[], projectId: string): string {
  const at = `connection_bindings[${issue.index}]`;
  const id = String((bindings[issue.index] as { connection_id?: unknown } | undefined)?.connection_id ?? '');
  switch (issue.problem) {
    case 'tooMany':
      return `connection_bindings: a job binds at most ${MAX_CONNECTION_BINDINGS} connections, this one ${bindings.length}`;
    case 'connectionRequired':
      return `${at}.connection_id is required`;
    case 'roleInvalid':
      return `${at}.role must be source or destination`;
    case 'prefixInvalid':
      return `${at}.prefix must match ^[A-Z][A-Z0-9_]{0,47}$`;
    case 'prefixReserved':
      return `${at}.prefix ${issue.detail ?? ''} is reserved ([${RESERVED_BINDING_PREFIXES.join(', ')}] and their sub-prefixes are variables of the platform)`;
    case 'prefixDuplicate':
      return `${at}.prefix ${issue.detail ?? ''} is used twice in this job`;
    case 'prefixOverlap':
      return `${at}.prefix and ${issue.detail ?? ''} overlap (one extends the other): their variables could collide`;
    case 'connectionUnknown':
      return `${at}: ${id} is not a data connection of project ${projectId}`;
    case 'connectionUnsupported':
      return `${at}: connection ${id} is of type ${issue.detail ?? ''}, a run receives the connections of type [postgresql, mysql, mariadb, sqlserver, oracle], http or s3 only (cite it in options.connections to open its network egress)`;
    case 'connectionIncomplete':
      return `${at}: connection ${id} has no host, base_url or bucket_id`;
    case 'envCollision':
      return `${at}: options.env already sets ${issue.detail ?? ''}, a variable of this binding`;
  }
}

/**
 * The refusals of `JobManager.checkConnectionBindings` (ADR 0109, creation and PATCH): 400 `JOB_INVALID` that
 * names the binding. The connections are those of the job's PROJECT (another one does not exist there).
 */
function invalidBindings(options: Record<string, unknown> | undefined, projectId: string) {
  const bindings = options?.['connection_bindings'];
  if (!Array.isArray(bindings) || bindings.length === 0) return undefined;
  const [first] = connectionBindingProblems(bindings as Record<string, unknown>[], {
    connections: connectionDb.list(projectId),
    env: options?.['env'],
  });
  if (!first) return undefined;
  return HttpResponse.json(
    { code: 'JOB_INVALID', message: `Job invalid: ${bindingRefusal(first, bindings, projectId)}` },
    { status: 400, headers: MEDIA('error') },
  );
}

export function handlers() {
  return [
    // Public tenant → realm lookup: the only operation without X-Tenant.
    http.get(route('/tenants/:tenantId'), ({ params }) => {
      const tenant = db.tenant(String(params['tenantId']));
      if (!tenant) return notFound('tenant_not_found', 'Tenant unknown.');
      return HttpResponse.json(tenant, { headers: MEDIA('tenant') });
    }),

    // List of tenants: reserved to the platform administrator since f65384f9 — an
    // ordinary user receives 403. The e2e simulate it with `sessionStorage['graal.mock.tenants']
    // = 'forbidden'` (mocks only), to prove that the selector falls back to the current tenant.
    http.get(route('/tenants'), () =>
      typeof sessionStorage !== 'undefined' && sessionStorage.getItem('graal.mock.tenants') === 'forbidden'
        ? HttpResponse.json(
            { code: 'UNAUTHORIZED', message: 'Platform administrator only.' },
            { status: 403, headers: MEDIA('error') },
          )
        : HttpResponse.json(db.tenants(), { headers: MEDIA('tenant') }),
    ),

    // Current principal and effective permissions: foundation of the `Can` pattern.
    http.get(route('/me'), () => HttpResponse.json(CURRENT_USER, { headers: MEDIA('user') })),

    http.get(route('/permissions'), ({ request }) => {
      const url = new URL(request.url);
      const resourceType = url.searchParams.get('resource_type') ?? '';
      // `sessionStorage['graal.mock.no-admin'] = '1'` (e2e, mocks only): an ORDINARY member,
      // without `/tenant/admin` — to prove that the actions reserved to the administrator are greyed.
      const permissions = permissionsFor(resourceType);
      if (projectReader() && resourceType === 'project')
        return HttpResponse.json(permissions.filter((permission) => permission.endsWith('/read')));
      // Neither `/tenant/admin` nor the permission to share (`/<type>/grant`, 6d75ab2f): an ordinary member.
      return HttpResponse.json(
        withoutAdmin()
          ? permissions.filter(
              // `/lowcode/execute`: the Tenant Member holds only `/lowcode/read` (`iam-updates-1.4-lowcode`).
              (permission) =>
                permission !== '/tenant/admin' &&
                // Lot L08: neither administration of the gateway nor of agents.
                permission !== '/llm/admin' &&
                permission !== '/agent/admin' &&
                permission !== '/lowcode/execute' &&
                // ADR 0096: the Tenant Member creates no data resource (no stream, warehouse,
                // bucket or layer) — Data Engineer, Tenant Privileged or a project role can.
                !DATA_RESOURCE_CREATE.includes(permission) &&
                !permission.endsWith('/grant'),
            )
          : permissions,
      );
    }),

    // `GET /infrastructures`: in `admin-handlers.ts` (lot L5), which also serves the ones created.

    http.get(route('/instance-types'), () =>
      // `graal.mock.instance-catalog = 'graal'`: the real catalog, which the price list prices (`pricing-db.ts`).
      HttpResponse.json(
        (graalCatalogRequested() ? GRAAL_INSTANCE_TYPES : INSTANCE_TYPES).map(servedInstanceType),
        {
          headers: MEDIA('instance-type'),
        },
      ),
    ),

    http.get(route('/graphs'), ({ request }) => {
      const url = new URL(request.url);
      const type = url.searchParams.get('type');
      const number = Number(url.searchParams.get('page') ?? 0);
      // The server default (PageUtils), the one the contract has declared since 2026-10-31.
      const size = Number(url.searchParams.get('size') ?? 20);
      const graphs = db.graphs().filter((graph) => !type || graph.type === type);
      return HttpResponse.json(page(graphs, number, size), { headers: MEDIA('graph') });
    }),

    http.post(route('/graphs'), async ({ request }) => {
      const input = (await request.json()) as { name?: string };
      if (!input?.name) {
        return HttpResponse.json(
          { code: 'invalid_graph', message: 'Invalid graph', reason: 'The name is required.' },
          { status: 400, headers: MEDIA('error') },
        );
      }
      return HttpResponse.json(db.createGraph(input), { status: 201, headers: MEDIA('graph') });
    }),

    http.get(route('/graphs/:graphId'), ({ params }) => {
      const graph = db.graph(String(params['graphId']));
      if (!graph) return notFound('graph_not_found', 'Unknown graph.');
      return HttpResponse.json(graph, { headers: MEDIA('graph') });
    }),

    http.patch(route('/graphs/:graphId'), async ({ params, request }) => {
      const operations = (await request.json()) as { op: string; path: string; value?: unknown }[];
      const graph = db.patchGraph(String(params['graphId']), operations);
      if (!graph) return notFound('graph_not_found', 'Unknown graph.');
      return HttpResponse.json(graph, { headers: MEDIA('graph') });
    }),

    http.delete(route('/graphs/:graphId'), ({ params }) => {
      if (!db.deleteGraph(String(params['graphId']))) return notFound('graph_not_found', 'Unknown graph.');
      return new HttpResponse(null, { status: 204 });
    }),

    /**
     * `POST /code?download&source=etl&destination=<language>` — code generation from a DAG
     * ("Export" button). It is the `code` module that relays the DAG to the low-code service and returns an
     * archive; `POST /tasks/actions` (served since #54, `lowcode-handlers.ts`) serves here only for
     * "Verify" (`type: verify`). Here: a text
     * file realistic enough for act 3 to be seen, dumb enough to promise nothing.
     */
    http.post(route('/code'), async ({ request }) => {
      const url = new URL(request.url);
      if (!url.searchParams.has('download')) return notFound('not_found', 'Route unknown.');
      const destination = url.searchParams.get('destination') ?? 'pyspark';
      const form = await request.formData();
      const file = form.get('file');
      const dag =
        typeof file === 'object' && file !== null && 'text' in file ? JSON.parse(await file.text()) : {};
      return new HttpResponse(generatedCode(destination, dag), {
        headers: {
          'Content-Type': 'application/zip',
          'Content-Disposition': 'attachment; filename="etl_code_archive.zip"',
        },
      });
    }),

    // --- governance (act 7b): roles, assignments, audit, identities, notifications -----------

    http.get(route('/roles/:roleId/permissions'), ({ params }) => {
      const roleId = String(params['roleId']);
      if (!db.role(roleId)) return notFound('role_not_found', 'Unknown role.');
      // `application/json` media type in the contract as in the backend (not a vnd).
      return HttpResponse.json(db.rolePermissions(roleId));
    }),

    http.put(route('/roles/:roleId/permissions'), async ({ params, request }) => {
      const role = db.role(String(params['roleId']));
      if (!role) return notFound('role_not_found', 'Unknown role.');
      if (role.type !== 'custom') {
        return HttpResponse.json(
          { code: 'ROLE_READ_ONLY', message: 'Built-in role' },
          { status: 400, headers: MEDIA('error') },
        );
      }
      const permissions = (await request.json()) as string[];
      return HttpResponse.json(db.setRolePermissions(String(params['roleId']), permissions));
    }),

    http.get(route('/permissions/catalog'), () => HttpResponse.json(db.permissionCatalogue())),

    http.get(route('/roles/:roleId'), ({ params }) => {
      const role = db.role(String(params['roleId']));
      if (!role) return notFound('role_not_found', 'Unknown role.');
      return HttpResponse.json(role, { headers: MEDIA('role') });
    }),

    http.delete(route('/roles/:roleId'), ({ params }) => {
      if (!db.deleteRole(String(params['roleId']))) return notFound('role_not_found', 'Unknown role.');
      // The backend answers 202 Accepted without body on IAM deletions.
      return new HttpResponse(null, { status: 202 });
    }),

    // Bare array, like `GET /projects`: the contract has no page here.
    http.get(route('/roles'), () => HttpResponse.json(db.roles(), { headers: MEDIA('role') })),

    http.post(route('/roles'), async ({ request }) => {
      if (!(request.headers.get('Content-Type') ?? '').includes('vnd.graal.systems.v1.role+json')) {
        // The backend does not find the route without the exact media type: we reproduce the 404.
        return notFound('not_found', 'Unknown route (expected Content-Type: role+json).');
      }
      const input = (await request.json()) as {
        name?: string;
        description?: string;
        permissions?: string[];
      };
      if (!input?.name) {
        return HttpResponse.json(
          { code: 'invalid_role', message: 'Invalid role', reason: 'The name is required.' },
          { status: 400, headers: MEDIA('error') },
        );
      }
      if (db.roles().some((role) => role.name === input.name)) {
        return HttpResponse.json(
          {
            code: 'role_already_exists',
            message: 'Role already exists',
            reason: 'A role already has this name.',
            errors: { name: 'A role already has this name.' },
          },
          { status: 409, headers: MEDIA('error') },
        );
      }
      return HttpResponse.json(
        db.createRole({
          name: input.name,
          ...(input.description ? { description: input.description } : {}),
          ...(input.permissions ? { permissions: input.permissions } : {}),
        }),
        { status: 201, headers: MEDIA('role') },
      );
    }),

    http.get(route('/assignments/:assignmentId'), ({ params }) => {
      const assignment = db.assignment(String(params['assignmentId']));
      // 6d75ab2f: by id, an ordinary member reads only their own — the others are 404, not 403.
      if (withoutAdmin() && assignment?.principal_id !== CURRENT_USER.id)
        return notFound('assignment_not_found', 'Unknown assignment.');
      if (!assignment) return notFound('assignment_not_found', 'Unknown assignment.');
      return HttpResponse.json(assignment, { headers: MEDIA('assignment') });
    }),

    http.delete(route('/assignments/:assignmentId'), ({ params }) => {
      if (!db.deleteAssignment(String(params['assignmentId'])))
        return notFound('assignment_not_found', 'Unknown assignment.');
      return new HttpResponse(null, { status: 202 });
    }),

    http.get(route('/assignments'), ({ request }) => {
      const url = new URL(request.url);
      const resourceType = url.searchParams.get('resource_type');
      const resourceId = url.searchParams.get('resource_id');
      // 6d75ab2f: the GLOBAL list is reserved to /tenant/admin; per resource, complete for whoever
      // can share it (/<type>/grant), otherwise ONE'S OWN only — an ordinary member here.
      if (withoutAdmin() && !(resourceType && resourceId)) return forbiddenFor('/tenant/admin');
      const rows = db
        .assignments(resourceType && resourceId ? { resourceType, resourceId } : undefined)
        .filter((row) => !withoutAdmin() || row.assignment?.principal_id === CURRENT_USER.id);
      return HttpResponse.json(rows, { headers: MEDIA('roleprincipalassignment') });
    }),

    http.post(route('/assignments'), async ({ request }) => {
      const input = (await request.json()) as {
        resource_type?: string;
        resource_id?: string;
        principal_type?: string;
        principal_id?: string;
        role_id?: string;
        expires_at?: string;
      };
      if (!input.role_id || !input.principal_id || !input.resource_id) {
        return HttpResponse.json(
          {
            code: 'invalid_assignment',
            message: 'Invalid assignment',
            reason: 'Role, principal and resource are required.',
          },
          { status: 400, headers: MEDIA('error') },
        );
      }
      const created = db.createAssignment({
        resource_type: input.resource_type ?? 'project',
        resource_id: input.resource_id,
        principal_type: input.principal_type ?? 'user',
        principal_id: input.principal_id,
        role_id: input.role_id,
        ...(input.expires_at ? { expires_at: input.expires_at } : {}),
      });
      return HttpResponse.json(created, { status: 201, headers: MEDIA('assignment') });
    }),

    // 9a9b9a95: the tenant audit is reserved to /tenant/admin or /audit/read.
    http.get(route('/auditlogs'), () =>
      withoutAdmin()
        ? forbiddenFor('/tenant/admin, /audit/read')
        : HttpResponse.json(db.auditLogs(), { headers: MEDIA('auditlog') }),
    ),

    http.get(route('/identities'), () => HttpResponse.json(db.identities(), { headers: MEDIA('identity') })),

    // `UserManager#anon`: the password is returned masked (`***************`), never absent.
    http.get(route('/users'), () =>
      HttpResponse.json(
        db.users().map((user) => ({ ...user, password: MASKED_PASSWORD })),
        { headers: MEDIA('user') },
      ),
    ),

    // Internal shape of the backend (`{icon, to, subject, body, vars}`), not the contract schema.
    http.get(route('/notifications'), ({ request }) => {
      const size = Number(new URL(request.url).searchParams.get('size') ?? 20);
      const tenant = request.headers.get('X-Tenant') ?? undefined;
      return HttpResponse.json(
        db
          .notifications()
          .slice(-size)
          .map((notification) => ({ ...notification, tenant_id: notification.tenant_id ?? tenant })),
        { headers: MEDIA('notification') },
      );
    }),

    http.post(route('/notifications'), async ({ request }) => {
      const input = (await request.json()) as {
        icon?: string;
        to?: string;
        subject?: string;
        body?: string;
        vars?: Record<string, unknown>;
        link?: string;
      };
      const tenant = request.headers.get('X-Tenant');
      db.addNotification({
        icon: input.icon ?? 'info',
        to: input.to ?? CURRENT_USER.id,
        subject: input.subject ?? '',
        body: input.body ?? '',
        vars: input.vars ?? {},
        created: new Date().toISOString(),
        ...(input.link ? { link: input.link } : {}),
        ...(tenant ? { tenant_id: tenant } : {}),
        sender: { type: 'user', id: CURRENT_USER.id, name: CURRENT_USER.username },
      });
      return new HttpResponse(null, { status: 201 });
    }),

    // --- workflows: detail, runs, events --------------------------------------

    http.get(route('/workflows/:workflowId/stats'), ({ params }) => {
      const workflowId = String(params['workflowId']);
      if (!db.workflow(workflowId)) return notFound('workflow_not_found', 'Workflow unknown.');
      const runs = db.workflowRuns(workflowId);
      const count = (status: string) => runs.filter((run) => run.status === status).length;
      return HttpResponse.json(
        {
          total: runs.length,
          completed: count('succeeded'),
          failed: count('failed'),
          running: count('running') + count('retrying'),
          unknown: count('queued') + count('pending') + count('skipped') + count('cancelled'),
        },
        { headers: MEDIA('stats') },
      );
    }),

    http.get(route('/workflows/:workflowId/runs/:runId/events'), ({ params }) => {
      const workflowId = String(params['workflowId']);
      const runId = String(params['runId']);
      if (!db.workflowRun(runId)) return notFound('run_not_found', 'Run unknown.');
      return HttpResponse.json(db.workflowRunEvents(workflowId, runId), { headers: MEDIA('event') });
    }),

    http.get(route('/workflows/:workflowId/runs/:runId'), ({ params }) => {
      const run = db.workflowRun(String(params['runId']));
      if (!run) return notFound('run_not_found', 'Run unknown.');
      return HttpResponse.json(run, { headers: MEDIA('workflowrun') });
    }),

    http.patch(route('/workflows/:workflowId/runs/:runId'), async ({ params, request }) => {
      const operations = (await request.json()) as { op: string; path: string; value?: unknown }[];
      const run = db.patchWorkflowRun(String(params['runId']), operations);
      if (!run) return notFound('run_not_found', 'Run unknown.');
      // `jobrun` media type, like the backend (`WorkflowHandler#updateRun`) — deviation of the contract, see
      // `handlers.contract.test.ts`.
      return HttpResponse.json(run, { headers: MEDIA('jobrun') });
    }),

    http.delete(route('/workflows/:workflowId/runs/:runId'), ({ params }) => {
      if (!db.deleteWorkflowRun(String(params['runId']))) return notFound('run_not_found', 'Run unknown.');
      return new HttpResponse(null, { status: 204 });
    }),

    http.get(route('/workflows/:workflowId/runs'), ({ params }) => {
      const workflowId = String(params['workflowId']);
      if (!db.workflow(workflowId)) return notFound('workflow_not_found', 'Workflow unknown.');
      return HttpResponse.json(db.workflowRuns(workflowId), { headers: MEDIA('workflowrun') });
    }),

    http.post(route('/workflows/:workflowId/runs'), async ({ params, request }) => {
      const input = await runInput(request);
      if (!input.infrastructure_id) return missingInfrastructure();
      // ADR 0102: a declared required parameter, with neither value nor default, refuses the launch.
      const given = new Set((input.parameters ?? []).map((parameter) => parameter.split('=', 1)[0]));
      const missing = (db.workflow(String(params['workflowId']))?.inputs ?? []).find(
        (declared) => declared.required && !declared.default && !given.has(declared.name),
      );
      if (missing)
        return HttpResponse.json(
          {
            code: 'WORKFLOW_INVALID',
            message: `Workflow invalid: parameter ${missing.name} is required`,
            reason: `Parameter ${missing.name} is required`,
          },
          { status: 400, headers: MEDIA('error') },
        );
      const run = db.createWorkflowRun(
        String(params['workflowId']),
        'Camille Martin',
        input.infrastructure_id,
        input.parameters,
      );
      if (!run) return notFound('workflow_not_found', 'Workflow unknown.');
      // 201 and `jobrun` media type, like the backend (`WorkflowHandler#createRunForWorkflow`).
      return HttpResponse.json(run, { status: 201, headers: MEDIA('jobrun') });
    }),

    http.get(route('/workflows/:workflowId'), ({ params }) => {
      const workflow = db.workflow(String(params['workflowId']));
      if (!workflow) return notFound('workflow_not_found', 'Workflow unknown.');
      return HttpResponse.json(workflow, { headers: MEDIA('workflow') });
    }),

    http.patch(route('/workflows/:workflowId'), async ({ params, request }) => {
      const operations = (await request.json()) as { op: string; path: string; value?: unknown }[];
      // The webhooks of a workflow are signed like those of a job (`WorkflowManager`, 2026-10-19).
      if (declaresAi(operations)) return aiDisabled();
      const legacy = legacyWebhooks(structuredClone(db.workflow(String(params['workflowId']))));
      const workflow = db.patchWorkflow(String(params['workflowId']), operations);
      if (!workflow) return notFound('workflow_not_found', 'Workflow unknown.');
      return HttpResponse.json(revealOnce(workflow, legacy), { headers: MEDIA('workflow') });
    }),

    http.delete(route('/workflows/:workflowId'), ({ params }) => {
      if (!db.deleteWorkflow(String(params['workflowId'])))
        return notFound('workflow_not_found', 'Workflow unknown.');
      return new HttpResponse(null, { status: 204 });
    }),

    // Billing outside the v1 scope: the contract answers 501, not 404.
    // `GET /costs`: in `admin-handlers.ts` (lot L5) — tenant and project served, job and workflow as 501.

    http.post(route('/projects'), async ({ request }) => {
      const input = (await request.json()) as { name?: string };
      if (!input?.name) {
        return HttpResponse.json(
          { code: 'invalid_project', message: 'Invalid project', reason: 'The name is required.' },
          { status: 400, headers: MEDIA('error') },
        );
      }
      if (db.projects().some((project) => project.name === input.name)) {
        return HttpResponse.json(
          {
            code: 'project_already_exists',
            message: 'Project already exists',
            reason: 'A project already has this name in this organization.',
            errors: { name: 'A project already has this name.' },
          },
          { status: 409, headers: MEDIA('error') },
        );
      }
      return HttpResponse.json(db.createProject(input), { status: 201, headers: MEDIA('project') });
    }),

    http.get(route('/projects/:projectId/workflows'), ({ params, request }) => {
      const projectId = String(params['projectId']);
      if (!db.project(projectId)) return notFound('project_not_found', 'Unknown project.');
      const url = new URL(request.url);
      const number = Number(url.searchParams.get('page') ?? 0);
      const size = Number(url.searchParams.get('size') ?? 20);
      return HttpResponse.json(page(db.workflows(projectId), number, size), { headers: MEDIA('workflow') });
    }),

    http.post(route('/projects/:projectId/workflows'), async ({ params, request }) => {
      const projectId = String(params['projectId']);
      if (!db.project(projectId)) return notFound('project_not_found', 'Unknown project.');
      const input = (await request.json()) as Record<string, never>;
      return HttpResponse.json(revealOnce(db.createWorkflow(projectId, input)), {
        status: 201,
        headers: MEDIA('workflow'),
      });
    }),

    // ADR 0105, lot H5: the Oozie import. The translator is on the graal-api side; the fake returns a plausible
    // report and refuses an XML without <workflow-app> like it (400 INVALID_DEFINITION).
    http.post(route('/projects/:projectId/imports/oozie'), async ({ params, request }) => {
      const projectId = String(params['projectId']);
      if (!db.project(projectId)) return notFound('project_not_found', 'Unknown project.');
      const input = (await request.json()) as {
        workflow_xml?: string;
        dry_run?: boolean;
        name_prefix?: string;
      };
      if (!input.workflow_xml?.includes('<workflow-app')) {
        return HttpResponse.json(
          { code: 'INVALID_DEFINITION', reason: 'workflow_xml: <workflow-app> root element expected' },
          { status: 400, headers: MEDIA('error') },
        );
      }
      const prefix = input.name_prefix ?? 'sales-daily';
      const dryRun = input.dry_run !== false;
      return HttpResponse.json(
        {
          dry_run: dryRun,
          workflow: { name: prefix, type: 'workflow', ...(dryRun ? {} : { id: 'wf_oozie', created: true }) },
          jobs: [
            {
              name: `${prefix}-agregat`,
              type: 'spark',
              node: 'agregat',
              ...(dryRun ? {} : { id: 'job_oz1', created: true }),
            },
            {
              name: `${prefix}-loading`,
              type: 'hive',
              node: 'loading',
              ...(dryRun ? {} : { id: 'job_oz2', created: true }),
            },
          ],
          schedule: '30 3 * * *',
          timezone: 'Europe/Paris',
          untranslated: [
            {
              node: 'cleanup',
              type: 'pig',
              reason: 'Pig: no Pig in graal, rewrite in Spark or low-code',
            },
          ],
          unresolved: [],
          missing: [],
          actions: 3,
          translated_actions: 2,
        },
        {
          status: dryRun ? 200 : 201,
          headers: { 'Content-Type': 'application/vnd.graal.systems.v1.oozieimport+json' },
        },
      );
    }),

    http.get(route('/jobs/:jobId/stats'), ({ params }) => {
      const jobId = String(params['jobId']);
      if (!db.job(jobId)) return notFound('job_not_found', 'Job unknown.');
      const runs = db.runs(jobId);
      const count = (status: string) => runs.filter((run) => run.status === status).length;
      return HttpResponse.json(
        {
          total: runs.length,
          completed: count('succeeded'),
          failed: count('failed'),
          running: count('running') + count('retrying'),
          unknown: count('queued') + count('pending') + count('skipped') + count('cancelled'),
          ...jobDurationStats(runs.filter((run) => run.status === 'succeeded' || run.status === 'failed')),
        },
        { headers: MEDIA('stats') },
      );
    }),

    http.patch(route('/jobs/:jobId'), async ({ params, request }) => {
      const operations = (await request.json()) as { op: string; path: string; value?: unknown }[];
      if (!db.job(String(params['jobId']))) return notFound('job_not_found', 'Job unknown.');
      // Alerts (2026-10-19): `ai` as 501; ids and secrets of the new webhooks, returned once.
      if (declaresAi(operations)) return aiDisabled();
      const legacy = legacyWebhooks(structuredClone(db.job(String(params['jobId']))));
      // ADR 0109: the bindings of the PATCHED job are judged before any write (nothing is applied on refusal).
      const candidate = structuredClone(db.job(String(params['jobId']))!) as Record<string, unknown>;
      for (const operation of operations) applyPatch(candidate, operation);
      const refused = invalidBindings(
        candidate['options'] as Record<string, unknown> | undefined,
        String(candidate['project_id'] ?? ''),
      );
      if (refused) return refused;
      const job = db.patchJob(String(params['jobId']), operations);
      if (!job) return notFound('job_not_found', 'Job unknown.');
      return HttpResponse.json(revealOnce(job, legacy), { headers: MEDIA('job') });
    }),

    http.get(route('/jobs/:jobId'), ({ params }) => {
      const job = db.job(String(params['jobId']));
      if (!job) return notFound('job_not_found', 'Job unknown.');
      return HttpResponse.json(job, { headers: MEDIA('job') });
    }),

    // `findJobs` (2026-11-06): all the tenant's jobs, paginated, filterable by `type` as in the backend
    // (`JobHandler#findJobs`). Read by "Used by" of secrets (`Job.secrets`).
    http.get(route('/jobs'), ({ request }) => {
      const url = new URL(request.url);
      const type = url.searchParams.get('type');
      const number = Number(url.searchParams.get('page') ?? 0);
      const size = Number(url.searchParams.get('size') ?? 20);
      const jobs = db
        .tenantJobs(request.headers.get('X-Tenant'))
        .filter((job) => !type || job.options?.type === type);
      return HttpResponse.json(page(jobs, number, size), { headers: MEDIA('job') });
    }),

    // Bare array, in the contract (`type: array`) as in the backend: no page here.
    http.get(route('/projects'), ({ request }) =>
      HttpResponse.json(db.projects(request.headers.get('X-Tenant')), { headers: MEDIA('project') }),
    ),

    http.get(route('/projects/:projectId'), ({ params }) => {
      const project = db.project(String(params['projectId']));
      if (!project) return notFound('project_not_found', 'Unknown project.');
      return HttpResponse.json(project, { headers: MEDIA('project') });
    }),

    // 2026-10-23 — project settings: `updateProject` (200, the project) and `deleteProjectById` (202).
    http.patch(route('/projects/:projectId'), async ({ params, request }) => {
      const operations = (await request.json()) as { op: string; path: string; value?: unknown }[];
      if (operations.some((operation) => operation.path === '/name' && !operation.value)) {
        return HttpResponse.json(
          { code: 'MISSING_PARAMETER', message: 'Parameter name is mandatory' },
          { status: 400, headers: MEDIA('error') },
        );
      }
      const project = db.patchProject(String(params['projectId']), operations);
      if (!project) return notFound('PROJECT_NOT_FOUND', 'Unknown project.');
      return HttpResponse.json(project, { headers: MEDIA('project') });
    }),

    http.delete(route('/projects/:projectId'), ({ params }) =>
      db.deleteProject(String(params['projectId']))
        ? new HttpResponse(null, { status: 202 })
        : notFound('PROJECT_NOT_FOUND', 'Unknown project.'),
    ),

    http.get(route('/projects/:projectId/jobs'), ({ params, request }) => {
      const projectId = String(params['projectId']);
      if (!db.project(projectId)) return notFound('project_not_found', 'Unknown project.');
      const url = new URL(request.url);
      const type = url.searchParams.get('type');
      const number = Number(url.searchParams.get('page') ?? 0);
      const size = Number(url.searchParams.get('size') ?? 200);
      const jobs = db.jobs(projectId).filter((job) => !type || job.options?.type === type);
      return HttpResponse.json(page(jobs, number, size), { headers: MEDIA('job') });
    }),

    /**
     * `createJobForProject`. Like the backend (C10, allowlist of types): an **unproven** type
     * (register §0) answers `501 feature_disabled` naming the type — no resource created; a
     * type unknown to the register, 400; a name already taken in the project, 409. Otherwise 201 and the `Job`.
     *
     * Turnkey Sqoop (ADR 0071): the `connection_id` rules (`JobManager#checkOptions`) go
     * BEFORE the mock's allowlist, so that the wizard sees the backend's refusal: connection +
     * `--connect`/`--username`/`password_env` → 400 `INVALID_DEFINITION`; neither connection nor `--connect`
     * → 400 `MISSING_PARAMETER`. A valid definition then receives the 501 of an unproven type.
     */
    http.post(route('/projects/:projectId/jobs'), async ({ params, request }) => {
      const projectId = String(params['projectId']);
      if (!db.project(projectId)) return notFound('project_not_found', 'Unknown project.');
      if (!(request.headers.get('Content-Type') ?? '').includes('vnd.graal.systems.v1.job+json')) {
        return notFound('not_found', 'Unknown route (expected Content-Type: job+json).');
      }
      const input = (await request.json()) as Omit<ContractJob, 'id' | 'project_id'>;
      const type = input?.options?.type;
      if (!input?.name || !isJobType(type)) {
        return HttpResponse.json(
          {
            code: 'invalid_job',
            message: 'Invalid job',
            reason: !input?.name ? 'The name is required.' : `Unknown job type: ${String(type)}.`,
          },
          { status: 400, headers: MEDIA('error') },
        );
      }
      if (type === 'apachesqoop') {
        const refused = invalidSqoop(input.options as Record<string, unknown>);
        if (refused) return refused;
      }
      const unbound = invalidBindings(input.options as Record<string, unknown>, projectId);
      if (unbound) return unbound;
      if (!PROVEN_JOB_TYPES.includes(type)) {
        return featureDisabled(`The job type "${type}" is not yet available on this installation.`);
      }
      if (db.jobs(projectId).some((job) => job.name === input.name)) {
        return HttpResponse.json(
          {
            code: 'job_already_exists',
            message: 'Job already exists',
            reason: 'A job with this name already exists in this project.',
          },
          { status: 409, headers: MEDIA('error') },
        );
      }
      return HttpResponse.json(db.createJob(projectId, input), { status: 201, headers: MEDIA('job') });
    }),

    http.get(route('/projects/:projectId/stats'), ({ params }) => {
      const runs = db.latestRuns(String(params['projectId']));
      const count = (status: string) => runs.filter((run) => run.status === status).length;
      return HttpResponse.json(
        {
          total: runs.length,
          completed: count('succeeded'),
          failed: count('failed'),
          running: count('running') + count('retrying'),
          unknown: count('queued') + count('pending') + count('skipped') + count('cancelled'),
        },
        { headers: MEDIA('stats') },
      );
    }),

    /**
     * `findLatestRunsByProjectId` returns COMPOSITE rows `RunWithJob` (`{run, job}`, `jobrun-with-job`
     * media type), in the contract as in the backend (`ProjectHandler`). The mock returned flat runs:
     * the console read `run.job_id` on a row that has none.
     */
    http.get(route('/projects/:projectId/runs'), ({ params, request }) => {
      const url = new URL(request.url);
      const number = Number(url.searchParams.get('number') ?? 5);
      const status = url.searchParams.get('status');
      const runs = db
        .latestRuns(String(params['projectId']))
        .filter((run) => !status || run.status === status)
        .slice(0, Number.isFinite(number) ? number : 5);
      return HttpResponse.json(
        runs.map((run) => ({ run, job: db.job(run.job_id) })),
        { headers: MEDIA('jobrun-with-job') },
      );
    }),

    http.get(route('/jobs/:jobId/runs'), ({ params }) => {
      const jobId = String(params['jobId']);
      if (!db.job(jobId)) return notFound('job_not_found', 'Job unknown.');
      return HttpResponse.json(db.runs(jobId), { headers: MEDIA('jobrun') });
    }),

    // The backend answers 201 (`ServerResponse.created`), the contract declares 200: we follow the backend.
    http.post(route('/jobs/:jobId/runs'), async ({ params, request }) => {
      const input = await runInput(request);
      if (!input.infrastructure_id) return missingInfrastructure();
      const run = db.createRun(String(params['jobId']), 'Camille Martin', {
        infrastructure_id: input.infrastructure_id,
        ...(input.parameters ? { parameters: input.parameters } : {}),
      });
      if (!run) return notFound('job_not_found', 'Job unknown.');
      return HttpResponse.json(run, { status: 201, headers: MEDIA('jobrun') });
    }),

    http.get(route('/jobs/:jobId/runs/:runId/logs'), ({ params, request }) => {
      const runId = String(params['runId']);
      if (!db.run(runId)) return notFound('run_not_found', 'Run unknown.');
      const url = new URL(request.url);
      const from = Number(url.searchParams.get('cursor') ?? 0);
      const { entries, cursor } = logsFor(runId, Number.isFinite(from) ? from : 0);
      return HttpResponse.json(entries, {
        // The contract exposes the cursor in the X-Cursor header (LogViewer, incremental following).
        headers: { ...MEDIA('log'), 'X-Cursor': String(cursor) },
      });
    }),

    // Live log (SSE, `JobHandler#streamLogs`): `status`, `log` batches (id = cursor), `end` if the
    // run is finished. The mock closes after the available lines: a running run reconnects with
    // Last-Event-ID and receives only the rest, as after a cut.
    http.get(route('/jobs/:jobId/runs/:runId/logs/stream'), ({ params, request }) => {
      const runId = String(params['runId']);
      const run = db.run(runId);
      if (!run) return notFound('run_not_found', 'Run unknown.');
      const raw =
        request.headers.get('Last-Event-ID') ?? new URL(request.url).searchParams.get('cursor') ?? '0';
      const from = Number(raw);
      const { entries, cursor } = logsFor(runId, Number.isFinite(from) ? from : 0);
      const terminal = ['succeeded', 'failed', 'cancelled', 'skipped'].includes(run.status);
      const frames = [
        ': connected\n\n',
        `event: status\ndata: ${JSON.stringify({ status: run.status, terminal })}\n\n`,
      ];
      for (let index = 0; index < entries.length; index += 500) {
        const end = Math.min(entries.length, index + 500);
        const id = cursor - entries.length + end;
        frames.push(`id: ${id}\nevent: log\ndata: ${JSON.stringify(entries.slice(index, end))}\n\n`);
      }
      if (terminal) frames.push(`event: end\ndata: ${JSON.stringify({ status: run.status })}\n\n`);
      return new HttpResponse(frames.join(''), {
        status: 200,
        headers: { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache' },
      });
    }),

    // Full log as text (`JobHandler#downloadLogs`): `<at> [source] message`, the source being
    // written only if the run has several.
    http.get(route('/jobs/:jobId/runs/:runId/logs/download'), ({ params }) => {
      const runId = String(params['runId']);
      if (!db.run(runId)) return notFound('run_not_found', 'Run unknown.');
      const { entries } = logsFor(runId, 0);
      const multi = new Set(entries.map((entry) => entry.source)).size > 1;
      const text = entries
        .map((entry) => `${entry.at} ${multi ? `[${entry.source}] ` : ''}${entry.message ?? ''}\n`)
        .join('');
      return new HttpResponse(text, {
        status: 200,
        headers: {
          'Content-Type': 'text/plain;charset=utf-8',
          'Content-Disposition': `attachment; filename="${runId}.log"`,
        },
      });
    }),

    http.get(route('/jobs/:jobId/runs/:runId/events'), ({ params }) => {
      const runId = String(params['runId']);
      if (!db.run(runId)) return notFound('run_not_found', 'Run unknown.');
      return HttpResponse.json(db.runEvents(runId), { headers: MEDIA('event') });
    }),

    // Lot L4: served as `application/json` (`JobHandler#getRunReport`); without a report, 200 with empty lists.
    http.get(route('/jobs/:jobId/runs/:runId/report'), ({ params }) => {
      const runId = String(params['runId']);
      if (!db.run(runId)) return notFound('run_not_found', 'Run unknown.');
      return HttpResponse.json(db.runReport(runId));
    }),

    // ADR 0111: measures of a run, names and series of a job (`measures`, the word `metrics` is taken by
    // resources).
    http.get(route('/jobs/:jobId/runs/:runId/measures'), ({ params }) => {
      const runId = String(params['runId']);
      if (!db.run(runId)) return notFound('run_not_found', 'Run unknown.');
      return HttpResponse.json(db.runMeasures(runId));
    }),

    http.get(route('/jobs/:jobId/measures'), ({ params }) => {
      const jobId = String(params['jobId']);
      if (!db.job(jobId)) return notFound('job_not_found', 'Job unknown.');
      return HttpResponse.json(db.jobMeasureNames(jobId));
    }),

    http.get(route('/jobs/:jobId/measures/:name'), ({ params, request }) => {
      const jobId = String(params['jobId']);
      if (!db.job(jobId)) return notFound('job_not_found', 'Job unknown.');
      const from = new URL(request.url).searchParams.get('from');
      return HttpResponse.json(db.jobMeasureSeries(jobId, decodeURIComponent(String(params['name'])), from));
    }),

    // `metric` is required (`JobHandler#findMetricsByJobIdAndRunId`: MISSING_PARAMETER otherwise).
    http.get(route('/jobs/:jobId/runs/:runId/metrics'), ({ params, request }) => {
      const runId = String(params['runId']);
      if (!db.run(runId)) return notFound('run_not_found', 'Run unknown.');
      const metric = new URL(request.url).searchParams.get('metric');
      if (!metric) {
        return HttpResponse.json(
          { code: 'MISSING_PARAMETER', message: 'Parameter metric is mandatory' },
          { status: 400, headers: MEDIA('error') },
        );
      }
      return HttpResponse.json(db.runMetrics(runId, metric));
    }),

    http.get(route('/jobs/:jobId/runs/:runId/files/:filename'), ({ params }) => {
      const runId = String(params['runId']);
      const filename = decodeURIComponent(String(params['filename']));
      if (!db.runFiles(runId).includes(filename)) return notFound('run_not_found', 'Unknown file.');
      return new HttpResponse(new Uint8Array([0x50, 0x41, 0x52, 0x31]), {
        headers: { 'Content-Type': 'application/octet-stream' },
      });
    }),

    // `application/json` media type (not a vnd), in the contract as in the backend (`JobHandler#getFiles`).
    http.get(route('/jobs/:jobId/runs/:runId/files'), ({ params }) => {
      const runId = String(params['runId']);
      if (!db.run(runId)) return notFound('run_not_found', 'Run unknown.');
      return HttpResponse.json(db.runFiles(runId));
    }),

    http.patch(route('/jobs/:jobId/runs/:runId'), async ({ params, request }) => {
      const operations = (await request.json()) as { op: string; path: string; value?: unknown }[];
      const run = db.patchRun(String(params['runId']), operations);
      if (!run) return notFound('run_not_found', 'Run unknown.');
      return HttpResponse.json(run, { headers: MEDIA('jobrun') });
    }),

    // A run on an edge site carries its delivery (ADR 0085, `JobRun.delivery`).
    http.get(route('/jobs/:jobId/runs/:runId'), ({ params }) => {
      const runId = String(params['runId']);
      const run = db.run(runId);
      if (!run) return notFound('run_not_found', 'Run unknown.');
      const delivery = db.runDelivery(runId);
      return HttpResponse.json(delivery ? { ...run, delivery } : run, { headers: MEDIA('jobrun') });
    }),

    // Data area (lot L2): buckets and explorer, catalog, SQL warehouses.
    ...dataHandlers(),
    // ML area (lot L3): experiments, runs, metrics and parameters; model registry.
    ...mlHandlers(),
    // Access area (lot L4): users, groups, tokens, secrets, libraries, identity providers.
    ...accessHandlers(),
    ...adminHandlers(),
    // Lot L01 — billing: payment methods, invoices, transactions (`billing-handlers.ts`).
    ...billingHandlers(),
    // ADR 0089: the price list and the estimates ("Pricing" page).
    ...pricingHandlers(),
    ...workloadsHandlers(),
    // R2.4: the audit log of ACTIONS (`GET /audit/actions`).
    ...auditHandlers(),
    // Social panel (#52): timeline, comments, reactions, subscriptions.
    ...socialHandlers(),
    // Gallery of templates and actions on a DAG (#54).
    ...lowcodeHandlers(),
    // Global search (ADR 0043).
    ...searchHandlers(),
    // CPU and memory usage of a workspace and an endpoint (ADR 0053).
    ...usageHandlers(),
    // Sessions interactives (ADR 0042 §5).
    ...sessionsHandlers(),
    // F9.11: the tenant's white label (`GET /style`, `PATCH /style`).
    ...styleHandlers(),
    // ADR 0130: the add-on modules of the mocked platform (none unless asked).
    ...moduleHandlers(),
    // ADR 0095: the tenant's secret vault (`/secret-store`).
    ...secretStoreHandlers(),
    // ADR 0114 (KG2e): the tenant's managed Kerberos KDC (`/kerberos/kdc…`).
    ...kerberosHandlers(),
    // ADR 0114 (lot K2): tenant realms and Kerberos identities of a project.
    ...kerberosK2Handlers(),
    // ADR 0121: the administration of the tenant's SCIM provisioning (`/scim/configuration…`).
    ...scimHandlers(),
    // ADR 0138: personal tokens (`/me/tokens`, `/users/{id}/tokens`), off unless asked for.
    ...personalTokenHandlers(),
    ...mfaHandlers(),
    // Orchestration (2026-10-10): step attempts, backfills, triggers.
    ...orchestrationHandlers(),
    // Job alerts (2026-10-19): last deliveries.
    ...alertsHandlers(),
    // Lot L08 — LLM gateway, RAG, assistants, governed agents (ADR 0080).
    ...aiHandlers(),
    // Lot L07: data connections, lineage, quality, catalog search, per-step preview.
    ...l07Handlers(),
    // Firewall (2026-11-06): the outbound flows opened by the connections, read-only.
    ...egressHandlers(),
    // The console errors (`POST /client-errors`): served here, nothing leaves the browser.
    ...clientErrorsHandlers(),
    ...catalogueHandlers(),
    // ADR 0120: managed non-SQL stores and engine policy (`datastore-handlers.ts`).
    ...datastoreHandlers(),
  ];
}

/**
 * Generated code returned by `applyTask`: realistic enough for the act 3 export to be seen,
 * dumb enough to promise nothing. The real generator lives in `lowcode/`.
 */
function generatedCode(language: string, dag: unknown): string {
  const lowcode = (dag ?? {}) as { tasks?: { id: string; type: string }[] };
  const steps = (lowcode.tasks ?? []).map((task) => `#  - ${task.id} (${task.type})`).join('\n');
  return [
    `# graal.systems — generated code (${language})`,
    '# This file is yours: it runs outside graal.',
    steps,
    '',
    (
      { pandas: 'import pandas as pd', polars: 'import polars as pl', duckdb: 'import duckdb' } as Record<
        string,
        string
      >
    )[language] ?? 'from pyspark.sql import SparkSession',
    '',
  ].join('\n');
}

export { AGENT_ASSIGNMENT_ID, AGENT_IDENTITY_ID, MOCK_PROJECT_ID };
