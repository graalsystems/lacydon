// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import { runtimeEnv } from '@/lib/env';
import {
  adminDb,
  bridgeClientFiles,
  costStats,
  INFRASTRUCTURE_SERVICES,
  missingYarnMetadata,
  projectCosts,
  subscriptionUsage,
  type MockBridge,
  type MockTicketDetails,
} from './admin-db';
import { CURRENT_USER, EMPTY_TENANTS, page, servedInstanceType } from './db';
import { notPlatformAdmin } from './billing-db';
import { forbiddenFor, withoutAdmin } from './no-admin';
import { mockResourceUsage } from './workloads-handlers';
import {
  infrastructureCheck,
  infrastructureTargetRefusal,
  kubeconfigRequired,
  storedTarget,
  trustedAfterTargetWrite,
  trustedAtCreation,
} from './infrastructure-targets';

/**
 * MSW handlers of lot **L5 — Administration and execution** (platform part): quotas and
 * capacity, usage and costs, tickets, firewall, runtimes, infrastructures, instance types,
 * devices and enrollments, bridges. Paths, statuses and media types of the contract, validated against
 * `merged.yaml` by `handlers.contract.test.ts`.
 *
 * Statuses: creations in 201 (`ServerResponse.created`), deletions in 202 without body
 * (`ServerResponse.accepted`), like the routers read (`InfrastructureHandler`, `RuntimeHandler`,
 * `TicketHandler`, `FirewallRuleHandler`, `BridgeHandler`, `DeviceHandler`).
 */
const MEDIA = (resource: string) => ({ 'Content-Type': `application/vnd.graal.systems.v1.${resource}+json` });
const route = (path: string) => `${runtimeEnv().apiUrl.replace(/\/+$/u, '')}${path}`;
const notFound = (code: string, message: string) =>
  HttpResponse.json({ code, message }, { status: 404, headers: MEDIA('error') });
const badRequest = (code: string, reason: string) =>
  HttpResponse.json({ code, message: 'Bad request', reason }, { status: 400, headers: MEDIA('error') });
const accepted = () => new HttpResponse(null, { status: 202 });
/** Since ccfeabee, the backend reserves to `/tenant/admin` even the READS of the firewall and tickets. */
const forbiddenAdmin = () => forbiddenFor('/tenant/admin');
/** A simulation flag of the e2e tests (`sessionStorage`), null outside the browser. */
const sessionStorageItem = (key: string): string | null =>
  typeof sessionStorage === 'undefined' ? null : sessionStorage.getItem(key);

type Operations = { op: string; path: string; value?: unknown }[];
const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');
/** `labels` of the creation body (`key → value` object), kept as is; nothing otherwise. */
const labelsIn = (value: unknown): { labels?: Record<string, string> } =>
  value && typeof value === 'object' && !Array.isArray(value)
    ? { labels: value as Record<string, string> }
    : {};
const tenantOf = (request: Request) => request.headers.get('X-Tenant');
const isEmptyTenant = (request: Request) => EMPTY_TENANTS.includes(tenantOf(request) ?? '');
const pageParams = (request: Request) => {
  const url = new URL(request.url);
  return {
    number: Number(url.searchParams.get('page') ?? 0),
    size: Number(url.searchParams.get('size') ?? 20),
  };
};
const ownerName = CURRENT_USER.id;

/** A string map (`metadata` of a bridge); any other shape becomes empty. */
const stringMap = (value: unknown): Record<string, string> =>
  typeof value === 'object' && value !== null && !Array.isArray(value)
    ? Object.fromEntries(Object.entries(value).map(([key, entry]) => [key, String(entry)]))
    : {};
const invalidYarnBridge = (key: string) =>
  HttpResponse.json(
    { code: 'INVALID_DEFINITION', message: `a yarn bridge names ${key} in its metadata (ADR 0054)` },
    { status: 400, headers: MEDIA('error') },
  );
/** A bridge as `GET /bridges/{id}` returns it: client files rendered, token according to permissions. */
const renderBridge = (bridge: MockBridge) => ({
  ...bridge,
  configuration: bridgeClientFiles(bridge, !withoutAdmin()),
});
/** The list (`findBridges`) does not call the YARN bridge rendering: no files, never a token. */
const listedBridge = (bridge: MockBridge) => ({ ...bridge, configuration: {} });

/**
 * Dimension of `GET /usages` and `GET /costs` (`UsageHandler`, `CostHandler`): absent `for` =
 * `tenant`, `for=project` requires `project=<id>`. Any other value makes the backend throw
 * `IllegalStateException` (500); the mock answers an explicit 400, which is what the review asks
 * (FI-14: "return an explicit 400 for an unknown dimension").
 */
function dimensionOf(
  request: Request,
  allowed: readonly string[] = ['project'],
): { project?: string; job?: string; workflow?: string } | Response {
  const url = new URL(request.url);
  const dimension = url.searchParams.get('for') ?? 'tenant';
  if (dimension === 'tenant')
    // 2026-10-05: the whole tenant requires /tenant/admin (ordinary member of the e2e: 403).
    return withoutAdmin() ? forbiddenFor('/tenant/admin') : {};
  if (allowed.includes(dimension)) {
    const id = url.searchParams.get(dimension);
    return id ? { [dimension]: id } : badRequest('MISSING_PARAMETER', `Parameter ${dimension} is required.`);
  }
  return badRequest('WRONG_TYPE_PARAMETER', `Dimension unknown : ${dimension}.`);
}

export function adminHandlers() {
  return [
    // --- quotas and capacity ----------------------------------------------------------
    // `run.max.parallel`, `runs.cpu.max`, `runs.memory.max`: the current USAGE, not a counter (`QuotaManager`).
    http.get(route('/quotas'), () => {
      const usage = mockResourceUsage();
      const live: Record<string, number> = {
        'run.max.parallel': usage.runs,
        'runs.cpu.max': usage.cpus,
        'runs.memory.max': usage.memory,
      };
      return HttpResponse.json(
        adminDb.quotas().map((quota) => (quota.key in live ? { ...quota, current: live[quota.key] } : quota)),
        { headers: MEDIA('quota') },
      );
    }),

    http.get(route('/quotas/:key'), ({ params }) => {
      const quota = adminDb.quota(String(params['key']));
      if (!quota) return notFound('QUOTA_NOT_FOUND', 'Quota unknown.');
      return HttpResponse.json(quota, { headers: MEDIA('quota') });
    }),

    http.get(route('/capacity'), () => HttpResponse.json(adminDb.capacity(), { headers: MEDIA('capacity') })),

    // --- usage and costs -----------------------------------------------------------------
    http.get(route('/usages'), ({ request }) => {
      // `UsageHandler`: tenant, project, job (and jobrun, which the console does not call).
      const dimension = dimensionOf(request, ['project', 'job']);
      if (dimension instanceof Response) return dimension;
      const url = new URL(request.url);
      const usages = adminDb.usagesFor(
        dimension,
        url.searchParams.get('from') ?? undefined,
        url.searchParams.get('to') ?? undefined,
      );
      return HttpResponse.json(usages, { headers: MEDIA('usage') });
    }),

    /**
     * `GET /costs`: tenant, project, job, workflow — like `CostHandler` (`for=job&job=<id>`). The
     * Costs tabs of a job and a workflow have called it this way since 2026-10-05.
     */
    http.get(route('/costs'), ({ request }) => {
      const url = new URL(request.url);
      const dimension = url.searchParams.get('for') ?? 'tenant';
      const parsed = dimensionOf(request, ['project', 'job', 'workflow']);
      if (parsed instanceof Response) return parsed;
      const usages = adminDb.usagesFor(
        parsed,
        url.searchParams.get('from') ?? undefined,
        url.searchParams.get('to') ?? undefined,
      );
      return HttpResponse.json(costStats(usages, dimension), { headers: MEDIA('costs') });
    }),

    /** `GET /costs/projects` (F8.12): `/tenant/admin` required, unreadable `from`/`to` → 400. */
    http.get(route('/costs/projects'), ({ request }) => {
      if (withoutAdmin()) return forbiddenFor('/tenant/admin');
      const url = new URL(request.url);
      const from = url.searchParams.get('from') ?? undefined;
      const to = url.searchParams.get('to') ?? undefined;
      for (const [name, value] of [
        ['from', from],
        ['to', to],
      ] as const)
        if (value !== undefined && Number.isNaN(Date.parse(value)))
          return badRequest(
            'WRONG_TYPE_PARAMETER',
            `Parameter ${name} is expected to be valid, got value: ${value}`,
          );
      return HttpResponse.json(projectCosts(adminDb.usagesFor({}, from, to)), { headers: MEDIA('costs') });
    }),

    /**
     * `GET /subscription-usage` (ADR 0089, workstream 5): platform administrator only (403), 501
     * `feature_disabled` in `saas` (`graal.mock.billing-mode = 'saas'`), unreadable `from`/`to` → 400.
     */
    http.get(route('/subscription-usage'), ({ request }) => {
      if (sessionStorageItem('graal.mock.billing-mode') === 'saas')
        return HttpResponse.json(
          {
            code: 'feature_disabled',
            message: 'Feature disabled',
            reason: 'billing.vcpu-subscription',
          },
          { status: 501, headers: MEDIA('error') },
        );
      if (notPlatformAdmin()) return forbiddenFor('platform administrator');
      const url = new URL(request.url);
      const from = url.searchParams.get('from') ?? undefined;
      const to = url.searchParams.get('to') ?? undefined;
      for (const [name, value] of [
        ['from', from],
        ['to', to],
      ] as const)
        if (value !== undefined && Number.isNaN(Date.parse(value)))
          return badRequest(
            'WRONG_TYPE_PARAMETER',
            `Parameter ${name} is expected to be valid, got value: ${value}`,
          );
      return HttpResponse.json(
        subscriptionUsage(
          from ?? new Date(Date.now() - 365 * 86_400_000).toISOString(),
          to ?? new Date().toISOString(),
          sessionStorageItem('graal.mock.subscription'),
        ),
        { headers: MEDIA('subscription-usage') },
      );
    }),

    // --- tickets --------------------------------------------------------------------------
    http.get(route('/tickets'), () =>
      withoutAdmin() ? forbiddenAdmin() : HttpResponse.json(adminDb.tickets(), { headers: MEDIA('ticket') }),
    ),

    http.post(route('/tickets'), async ({ request }) => {
      const input = (await request.json()) as {
        title?: unknown;
        description?: unknown;
        details?: MockTicketDetails & { type?: string };
      };
      if (!text(input.title)) return badRequest('MISSING_PARAMETER', 'title is required.');
      const type = input.details?.type;
      if (type !== 'issue' && type !== 'quota')
        // A subscription (`SubscriptionDetails`) requires the challenge and a payment method: outside the console.
        return badRequest('MISSING_PARAMETER', 'details.type must be issue or quota.');
      const ticket = adminDb.createTicket(tenantOf(request) ?? '', {
        title: text(input.title),
        description: text(input.description),
        details: input.details as MockTicketDetails,
      });
      return HttpResponse.json(ticket, { status: 201, headers: MEDIA('ticket') });
    }),

    http.get(route('/tickets/:ticketId'), ({ params }) => {
      if (withoutAdmin()) return forbiddenAdmin();
      const ticket = adminDb.ticket(String(params['ticketId']));
      if (!ticket) return notFound('TICKET_NOT_FOUND', 'Ticket unknown.');
      return HttpResponse.json(ticket, { headers: MEDIA('ticket') });
    }),

    http.patch(route('/tickets/:ticketId'), async ({ params, request }) => {
      const ticket = adminDb.patchTicket(String(params['ticketId']), (await request.json()) as Operations);
      if (!ticket) return notFound('TICKET_NOT_FOUND', 'Ticket unknown.');
      return HttpResponse.json(ticket, { headers: MEDIA('ticket') });
    }),

    http.delete(route('/tickets/:ticketId'), ({ params }) => {
      if (!adminDb.deleteTicket(String(params['ticketId'])))
        return notFound('TICKET_NOT_FOUND', 'Ticket unknown.');
      return accepted();
    }),

    // --- pare-feu -------------------------------------------------------------------------
    http.get(route('/firewall/rules'), ({ request }) =>
      withoutAdmin()
        ? forbiddenAdmin()
        : HttpResponse.json(isEmptyTenant(request) ? [] : adminDb.firewallRules(), {
            headers: MEDIA('firewall.rule'),
          }),
    ),

    http.post(route('/firewall/rules'), async ({ request }) => {
      const input = (await request.json()) as Record<string, unknown>;
      const type = input['type'];
      if (type !== 'ingress' && type !== 'egress')
        return badRequest('MISSING_PARAMETER', 'type must be ingress or egress.');
      for (const field of ['protocol', 'ports', 'source', 'target'])
        if (!text(input[field])) return badRequest('MISSING_PARAMETER', `${field} is required.`);
      const rule = adminDb.createFirewallRule({
        type,
        protocol: text(input['protocol']),
        ports: text(input['ports']),
        source: text(input['source']),
        target: text(input['target']),
        description: text(input['description']),
      });
      return HttpResponse.json(rule, { status: 201, headers: MEDIA('firewall.rule') });
    }),

    http.get(route('/firewall/rules/check/:ip'), ({ params }) =>
      HttpResponse.json(
        { granted: adminDb.checkIp(String(params['ip'])) },
        { headers: MEDIA('firewall.rule') },
      ),
    ),

    http.get(route('/firewall/rules/:ruleId'), ({ params }) => {
      if (withoutAdmin()) return forbiddenAdmin();
      const rule = adminDb.firewallRule(String(params['ruleId']));
      if (!rule) return notFound('FIREWALL_RULE_NOT_FOUND', 'Unknown rule.');
      return HttpResponse.json(rule, { headers: MEDIA('firewall.rule') });
    }),

    http.patch(route('/firewall/rules/:ruleId'), async ({ params, request }) => {
      const rule = adminDb.patchFirewallRule(String(params['ruleId']), (await request.json()) as Operations);
      if (!rule) return notFound('FIREWALL_RULE_NOT_FOUND', 'Unknown rule.');
      return HttpResponse.json(rule, { headers: MEDIA('firewall.rule') });
    }),

    http.delete(route('/firewall/rules/:ruleId'), ({ params }) => {
      if (!adminDb.deleteFirewallRule(String(params['ruleId'])))
        return notFound('FIREWALL_RULE_NOT_FOUND', 'Unknown rule.');
      return accepted();
    }),

    // --- runtimes -------------------------------------------------------------------------
    http.get(route('/runtimes'), () => HttpResponse.json(adminDb.runtimes(), { headers: MEDIA('runtime') })),

    http.post(route('/runtimes'), async ({ request }) => {
      const input = (await request.json()) as Record<string, unknown>;
      for (const field of ['name', 'technical_name', 'project_id', 'base'])
        if (!text(input[field])) return badRequest('MISSING_PARAMETER', `${field} is required.`);
      // ADR 0097: like RuntimeManager — no Dockerfile, a base of the table (`python`).
      if (text(input['dockerfile']))
        return badRequest('RUNTIME_BUILD_INVALID', 'a tenant runtime has no Dockerfile nor script');
      if (text(input['base']) !== 'python')
        return badRequest('RUNTIME_BUILD_INVALID', `base ${text(input['base'])} is not a platform base`);
      const runtime = adminDb.createRuntime({
        name: text(input['name']),
        technical_name: text(input['technical_name']),
        description: text(input['description']),
        base: text(input['base']),
        project_id: text(input['project_id']),
        ...labelsIn(input['labels']),
      });
      return HttpResponse.json(runtime, { status: 201, headers: MEDIA('runtime') });
    }),

    http.get(route('/runtimes/:runtimeId'), ({ params }) => {
      const runtime = adminDb.runtime(String(params['runtimeId']));
      if (!runtime) return notFound('RUNTIME_NOT_FOUND', 'Runtime unknown.');
      return HttpResponse.json(runtime, { headers: MEDIA('runtime') });
    }),

    http.delete(route('/runtimes/:runtimeId'), ({ params }) => {
      if (!adminDb.deleteRuntime(String(params['runtimeId'])))
        return notFound('RUNTIME_NOT_FOUND', 'Runtime unknown.');
      return accepted();
    }),

    http.get(route('/runtimes/:runtimeId/versions'), ({ params }) => {
      const runtimeId = String(params['runtimeId']);
      if (!adminDb.runtime(runtimeId)) return notFound('RUNTIME_NOT_FOUND', 'Runtime unknown.');
      return HttpResponse.json(
        adminDb
          .versions(runtimeId)
          .map(({ runtime_id: _runtime, dependencies: _deps, ...version }) => version),
        { headers: MEDIA('runtimeversion') },
      );
    }),

    http.post(route('/runtimes/:runtimeId/versions'), async ({ params, request }) => {
      const runtime = adminDb.runtime(String(params['runtimeId']));
      if (!runtime) return notFound('RUNTIME_NOT_FOUND', 'Runtime unknown.');
      // The catalog: platform administrator only (RuntimeManager).
      if (runtime.scope !== 'tenant') return forbiddenAdmin();
      const input = (await request.json()) as Record<string, unknown>;
      for (const field of ['name', 'technical_name'])
        if (!text(input[field])) return badRequest('MISSING_PARAMETER', `${field} is required.`);
      const dependencies = Array.isArray(input['dependencies'])
        ? (input['dependencies'] as Record<string, unknown>[]).map((item) => ({
            reference: text(item['reference']),
            version: text(item['version']),
          }))
        : [];
      if (
        dependencies.length === 0 ||
        dependencies.some((item) => !/^[0-9][0-9A-Za-z.+!_-]*$/u.test(item.version))
      )
        return badRequest('RUNTIME_BUILD_INVALID', 'pinned pip dependencies (name==version) are required');
      const { runtime_id: _runtime, ...version } = adminDb.createVersion(runtime.id, {
        name: text(input['name']),
        technical_name: text(input['technical_name']),
        description: text(input['description']),
        dependencies,
      });
      return HttpResponse.json(version, { status: 201, headers: MEDIA('runtimeversion') });
    }),

    http.get(route('/runtimes/:runtimeId/versions/:versionId'), ({ params }) => {
      const version = adminDb.version(String(params['runtimeId']), String(params['versionId']));
      if (!version) return notFound('RUNTIME_VERSION_NOT_FOUND', 'Version unknown.');
      const { runtime_id: _runtime, ...body } = version;
      return HttpResponse.json(body, { headers: MEDIA('runtimeversion') });
    }),

    http.get(route('/runtimes/:runtimeId/versions/:versionId/dependencies'), ({ params }) => {
      const version = adminDb.version(String(params['runtimeId']), String(params['versionId']));
      if (!version) return notFound('RUNTIME_VERSION_NOT_FOUND', 'Version unknown.');
      return HttpResponse.json(version.dependencies, { headers: MEDIA('dependency') });
    }),

    http.get(route('/runtimes/:runtimeId/builds'), ({ params }) => {
      const runtimeId = String(params['runtimeId']);
      if (!adminDb.runtime(runtimeId)) return notFound('RUNTIME_NOT_FOUND', 'Runtime unknown.');
      return HttpResponse.json(
        adminDb.builds(runtimeId).map(({ runtime_id: _runtime, ...build }) => build),
        { headers: MEDIA('build') },
      );
    }),

    http.patch(route('/runtimes/:runtimeId/builds'), ({ params, request }) => {
      const runtimeId = String(params['runtimeId']);
      const runtime = adminDb.runtime(runtimeId);
      if (!runtime) return notFound('RUNTIME_NOT_FOUND', 'Runtime unknown.');
      // ADR 0097: the catalog is built by CI; a build requires its infrastructure.
      if (runtime.scope !== 'tenant')
        return badRequest('RUNTIME_BUILD_INVALID', 'the platform catalog is built by the platform CI');
      const url = new URL(request.url);
      if (!url.searchParams.get('infrastructure_id'))
        return badRequest('MISSING_PARAMETER', 'Parameter infrastructure_id is mandatory');
      const versions = adminDb.versions(runtimeId);
      const versionId =
        url.searchParams.get('version_id') ||
        [...versions].sort((a, b) => b.created.localeCompare(a.created))[0]?.id;
      if (!versionId || !versions.some((version) => version.id === versionId))
        return badRequest('MISSING_PARAMETER', 'Parameter version_id is mandatory');
      const { runtime_id: _runtime, ...build } = adminDb.startBuild(runtimeId, ownerName, versionId);
      return HttpResponse.json(build, { headers: MEDIA('build') });
    }),

    http.get(route('/runtimes/:runtimeId/builds/:buildId'), ({ params }) => {
      const build = adminDb.build(String(params['runtimeId']), String(params['buildId']));
      if (!build) return notFound('BUILD_NOT_FOUND', 'Construction unknown.');
      const { runtime_id: _runtime, ...body } = build;
      return HttpResponse.json(body, { headers: MEDIA('build') });
    }),

    http.get(route('/runtimes/:runtimeId/builds/:buildId/logs'), ({ params }) => {
      const build = adminDb.build(String(params['runtimeId']), String(params['buildId']));
      if (!build) return notFound('BUILD_NOT_FOUND', 'Construction unknown.');
      return HttpResponse.json(adminDb.buildLogs(build), { headers: MEDIA('log') });
    }),

    // --- infrastructures ------------------------------------------------------------------
    // Bare array (`findInfrastructures`), filtered by the header tenant.
    http.get(route('/infrastructures'), ({ request }) =>
      HttpResponse.json(adminDb.infrastructures(tenantOf(request)), { headers: MEDIA('infrastructure') }),
    ),

    http.post(route('/infrastructures'), async ({ request }) => {
      const input = (await request.json()) as Record<string, unknown>;
      if (!text(input['name'])) return badRequest('MISSING_PARAMETER', 'name is required.');
      const target = input['target'] as Record<string, unknown> | undefined;
      // Like `InfrastructureManager#checkTargetWrite`: namespace, kubeconfig, then permissions replayed.
      const refused = target ? infrastructureTargetRefusal(target) : undefined;
      if (refused) return refused;
      const infrastructure = adminDb.createInfrastructure(tenantOf(request), {
        name: text(input['name']),
        type: text(input['type']) || 'kubernetes',
        ...(text(input['description']) ? { description: text(input['description']) } : {}),
        ...(text(input['location']) ? { location: text(input['location']) } : {}),
        ...(text(input['country']) ? { country: text(input['country']) } : {}),
        allowed_instance_types: Array.isArray(input['allowed_instance_types'])
          ? (input['allowed_instance_types'] as unknown[]).map(String)
          : [],
        ...(target ? { target: storedTarget(target) } : {}),
        // `trusted`: set by the server, never read from the body (contract 078272fc).
        trusted: trustedAtCreation(target),
      });
      return HttpResponse.json(infrastructure, { status: 201, headers: MEDIA('infrastructure') });
    }),

    http.get(route('/infrastructures/:infrastructureId'), ({ params, request }) => {
      const infrastructure = adminDb.infrastructure(tenantOf(request), String(params['infrastructureId']));
      if (!infrastructure) return notFound('INFRASTRUCTURE_NOT_FOUND', 'Infrastructure unknown.');
      return HttpResponse.json(infrastructure, { headers: MEDIA('infrastructure') });
    }),

    http.patch(route('/infrastructures/:infrastructureId'), async ({ params, request }) => {
      const id = String(params['infrastructureId']);
      const operations = (await request.json()) as Operations;
      const before = adminDb.infrastructure(tenantOf(request), id);
      if (!before) return notFound('INFRASTRUCTURE_NOT_FOUND', 'Infrastructure unknown.');
      // The target after the patch, kubeconfig included (it is never stored nor returned afterwards).
      const touched = operations.some((operation) => operation.path.startsWith('/target'));
      if (touched) {
        const kubeconfig = operations.find((operation) => operation.path === '/target/kubeconfig');
        const whole = operations.find((operation) => operation.path === '/target');
        const candidate = {
          ...(before.target ?? {}),
          ...((whole?.value as Record<string, unknown> | undefined) ?? {}),
          ...Object.fromEntries(
            operations
              .filter((operation) => operation.path.startsWith('/target/') && operation.op !== 'remove')
              .map((operation) => [operation.path.slice('/target/'.length), operation.value]),
          ),
        } as Record<string, unknown>;
        for (const operation of operations)
          if (operation.op === 'remove' && operation.path.startsWith('/target/'))
            delete candidate[operation.path.slice('/target/'.length)];
        const required = kubeconfigRequired(before, operations);
        if (required) return required;
        // The saved kubeconfig stays valid if it is not replaced.
        const refused = infrastructureTargetRefusal(candidate, {
          storedKubeconfig: before.target?.mode === 'kubeconfig' && !kubeconfig,
        });
        if (refused) return refused;
      }
      const infrastructure = adminDb.patchInfrastructure(tenantOf(request), id, operations);
      if (!infrastructure) return notFound('INFRASTRUCTURE_NOT_FOUND', 'Infrastructure unknown.');
      if (infrastructure.target) infrastructure.target = storedTarget(infrastructure.target);
      if (touched) infrastructure.trusted = trustedAfterTargetWrite();
      return HttpResponse.json(infrastructure, { headers: MEDIA('infrastructure') });
    }),

    // `checkInfrastructure`: `application/json` in the contract. Incomplete verdict for `graal-run-gpu`
    // (the runs' ServiceAccount absent from its namespace), ready elsewhere.
    http.post(route('/infrastructures/:infrastructureId/check'), ({ params, request }) => {
      const infrastructure = adminDb.infrastructure(tenantOf(request), String(params['infrastructureId']));
      if (!infrastructure) return notFound('INFRASTRUCTURE_NOT_FOUND', 'Infrastructure unknown.');
      if (infrastructure.type !== 'kubernetes' && infrastructure.target?.type !== 'kubernetes')
        return badRequest(
          'INFRASTRUCTURE_CONFIGURATION_ERROR',
          'The infrastructure has no Kubernetes target',
        );
      return HttpResponse.json(infrastructureCheck(infrastructure));
    }),

    http.delete(route('/infrastructures/:infrastructureId'), ({ params, request }) => {
      if (!adminDb.deleteInfrastructure(tenantOf(request), String(params['infrastructureId'])))
        return notFound('INFRASTRUCTURE_NOT_FOUND', 'Infrastructure unknown.');
      return accepted();
    }),

    http.get(route('/infrastructures/:infrastructureId/capacity'), ({ params, request }) => {
      const id = String(params['infrastructureId']);
      if (!adminDb.infrastructure(tenantOf(request), id))
        return notFound('INFRASTRUCTURE_NOT_FOUND', 'Infrastructure unknown.');
      return HttpResponse.json(adminDb.infrastructureCapacity(id), { headers: MEDIA('capacity') });
    }),

    http.get(route('/infrastructures/:infrastructureId/services'), ({ params, request }) => {
      const id = String(params['infrastructureId']);
      if (!adminDb.infrastructure(tenantOf(request), id))
        return notFound('INFRASTRUCTURE_NOT_FOUND', 'Infrastructure unknown.');
      return HttpResponse.json(
        id === 'inf_graal_run_gpu' ? { ...INFRASTRUCTURE_SERVICES, nvidia: true } : INFRASTRUCTURE_SERVICES,
        { headers: MEDIA('services') },
      );
    }),

    // `findPublicIpsByInfrastructureId`: `application/json` in the contract (array of strings).
    http.get(route('/infrastructures/:infrastructureId/public-ips'), ({ params, request }) => {
      const id = String(params['infrastructureId']);
      if (!adminDb.infrastructure(tenantOf(request), id))
        return notFound('INFRASTRUCTURE_NOT_FOUND', 'Infrastructure unknown.');
      return HttpResponse.json(adminDb.publicIps(id));
    }),

    // --- instance types (the list is in `handlers.ts`, foundation lot) ----------------------
    http.get(route('/instance-types/:instanceTypeId'), ({ params }) => {
      const type = adminDb.instanceType(String(params['instanceTypeId']));
      if (!type) return notFound('INSTANCE_TYPE_NOT_FOUND', 'Unknown instance type.');
      return HttpResponse.json(servedInstanceType(type), { headers: MEDIA('instance-type') });
    }),

    // --- devices and enrollments ----------------------------------------------------------
    // `online=true|false`: presence filter (ADR 0085); any other value is a 400, as in the contract.
    http.get(route('/devices'), ({ request }) => {
      const { number, size } = pageParams(request);
      const raw = new URL(request.url).searchParams.get('online');
      if (raw !== null && raw !== 'true' && raw !== 'false')
        return badRequest('WRONG_TYPE_PARAMETER', 'online must be true or false');
      const online = raw === 'true' ? true : raw === 'false' ? false : undefined;
      return HttpResponse.json(page(isEmptyTenant(request) ? [] : adminDb.devices(online), number, size), {
        headers: MEDIA('device'),
      });
    }),

    http.get(route('/devices/:deviceId'), ({ params }) => {
      const device = adminDb.device(String(params['deviceId']));
      if (!device) return notFound('DEVICE_NOT_FOUND', 'Unknown device.');
      return HttpResponse.json(device, { headers: MEDIA('device') });
    }),

    // Like `DeviceManager#updateDevice`: presence is not patched (ignored), and `trusted`
    // is set only by the PLATFORM administrator (403 otherwise, `graal.mock.tenants = forbidden`).
    http.patch(route('/devices/:deviceId'), async ({ params, request }) => {
      const operations = ((await request.json()) as Operations).filter(
        (operation) => !['/online', '/last_seen', '/agent_version'].includes(operation.path),
      );
      if (operations.some((operation) => operation.path === '/trusted') && notPlatformAdmin())
        return forbiddenFor('platform administrator');
      const device = adminDb.patchDevice(String(params['deviceId']), operations);
      if (!device) return notFound('DEVICE_NOT_FOUND', 'Unknown device.');
      return HttpResponse.json(device, { headers: MEDIA('device') });
    }),

    http.delete(route('/devices/:deviceId'), ({ params }) => {
      if (!adminDb.deleteDevice(String(params['deviceId'])))
        return notFound('DEVICE_NOT_FOUND', 'Unknown device.');
      return accepted();
    }),

    http.get(route('/enrollments'), ({ request }) => {
      const { number, size } = pageParams(request);
      return HttpResponse.json(page(isEmptyTenant(request) ? [] : adminDb.enrollments(), number, size), {
        headers: MEDIA('enrollment'),
      });
    }),

    http.post(route('/enrollments'), async ({ request }) => {
      const input = (await request.json()) as Record<string, unknown>;
      const metadata = input['metadata'];
      const enrollment = adminDb.createEnrollment(
        {
          description: text(input['description']),
          ...(metadata && typeof metadata === 'object'
            ? { metadata: metadata as Record<string, unknown> }
            : {}),
        },
        new URL(request.url).origin,
      );
      return HttpResponse.json(enrollment, { status: 201, headers: MEDIA('enrollment') });
    }),

    http.get(route('/enrollments/:enrollmentId'), ({ params }) => {
      const enrollment = adminDb.enrollment(String(params['enrollmentId']));
      if (!enrollment) return notFound('ENROLLMENT_NOT_FOUND', 'Unknown enrollment.');
      return HttpResponse.json(enrollment, { headers: MEDIA('enrollment') });
    }),

    http.delete(route('/enrollments/:enrollmentId'), ({ params }) => {
      if (!adminDb.deleteEnrollment(String(params['enrollmentId'])))
        return notFound('ENROLLMENT_NOT_FOUND', 'Unknown enrollment.');
      return accepted();
    }),

    // --- bridges ------------------------------------------------------------------------------
    http.get(route('/bridges'), ({ request }) => {
      const { number, size } = pageParams(request);
      const bridges = isEmptyTenant(request) ? [] : adminDb.bridges().map(listedBridge);
      return HttpResponse.json(page(bridges, number, size), { headers: MEDIA('bridge') });
    }),

    // ADR 0054: a `yarn` bridge without its four metadata entries is refused (400 `INVALID_DEFINITION`,
    // `BridgeManager#checkYarnBridge`). The contract declares the 400 without body: gap named in
    // `L5_CONTRACT_DEFECTS`.
    http.post(route('/bridges'), async ({ request }) => {
      const input = (await request.json()) as Record<string, unknown>;
      if (!text(input['type'])) return badRequest('MISSING_PARAMETER', 'type is required.');
      const candidate = {
        type: text(input['type']),
        description: text(input['description']),
        metadata: stringMap(input['metadata']),
      };
      const missing = missingYarnMetadata(candidate);
      if (missing) return invalidYarnBridge(missing);
      const bridge = adminDb.createBridge(candidate, ownerName);
      return HttpResponse.json(renderBridge(bridge), { status: 201, headers: MEDIA('bridge') });
    }),

    // The token file is returned only to whoever can modify the bridge and use its identity: the
    // ordinary member of the e2e (`withoutAdmin`) does not receive it.
    http.get(route('/bridges/:bridgeId'), ({ params }) => {
      const bridge = adminDb.bridge(String(params['bridgeId']));
      if (!bridge) return notFound('BRIDGE_NOT_FOUND', 'Bridge unknown.');
      return HttpResponse.json(renderBridge(bridge), { headers: MEDIA('bridge') });
    }),

    http.patch(route('/bridges/:bridgeId'), async ({ params, request }) => {
      const next = adminDb.patchBridge(String(params['bridgeId']), (await request.json()) as Operations);
      if (!next) return notFound('BRIDGE_NOT_FOUND', 'Bridge unknown.');
      const missing = missingYarnMetadata(next);
      if (missing) return invalidYarnBridge(missing);
      adminDb.saveBridge(next);
      return HttpResponse.json(renderBridge(next), { headers: MEDIA('bridge') });
    }),

    http.delete(route('/bridges/:bridgeId'), ({ params }) => {
      if (!adminDb.deleteBridge(String(params['bridgeId'])))
        return notFound('BRIDGE_NOT_FOUND', 'Bridge unknown.');
      return accepted();
    }),
  ];
}
