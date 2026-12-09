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
import { forbiddenFor, sansAdmin } from './sans-admin';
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
 * Handlers MSW du lot **L5 — Administration et exécution** (partie plateforme) : quotas et
 * capacité, usage et coûts, tickets, pare-feu, runtimes, infrastructures, types d'instance,
 * appareils et enrôlements, bridges. Chemins, statuts et médias types du contrat, validés contre
 * `merged.yaml` par `handlers.contract.test.ts`.
 *
 * Statuts : créations en 201 (`ServerResponse.created`), suppressions en 202 sans corps
 * (`ServerResponse.accepted`), comme les routeurs lus (`InfrastructureHandler`, `RuntimeHandler`,
 * `TicketHandler`, `FirewallRuleHandler`, `BridgeHandler`, `DeviceHandler`).
 */
const MEDIA = (resource: string) => ({ 'Content-Type': `application/vnd.graal.systems.v1.${resource}+json` });
const route = (path: string) => `${runtimeEnv().apiUrl.replace(/\/+$/u, '')}${path}`;
const notFound = (code: string, message: string) =>
  HttpResponse.json({ code, message }, { status: 404, headers: MEDIA('error') });
const badRequest = (code: string, reason: string) =>
  HttpResponse.json({ code, message: 'Bad request', reason }, { status: 400, headers: MEDIA('error') });
const accepted = () => new HttpResponse(null, { status: 202 });
/** Depuis ccfeabee, le backend réserve à `/tenant/admin` jusqu'aux LECTURES du pare-feu et des tickets. */
const forbiddenAdmin = () => forbiddenFor('/tenant/admin');
/** Un drapeau de simulation des e2e (`sessionStorage`), nul hors navigateur. */
const sessionStorageItem = (key: string): string | null =>
  typeof sessionStorage === 'undefined' ? null : sessionStorage.getItem(key);

type Operations = { op: string; path: string; value?: unknown }[];
const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');
/** `labels` du corps de création (objet `clé → valeur`), gardés tels quels ; rien sinon. */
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

/** Une map de chaînes (`metadata` d'un pont) ; toute autre forme devient vide. */
const stringMap = (value: unknown): Record<string, string> =>
  typeof value === 'object' && value !== null && !Array.isArray(value)
    ? Object.fromEntries(Object.entries(value).map(([key, entry]) => [key, String(entry)]))
    : {};
const invalidYarnBridge = (key: string) =>
  HttpResponse.json(
    { code: 'INVALID_DEFINITION', message: `un pont yarn nomme dans ses métadonnées ${key} (ADR 0054)` },
    { status: 400, headers: MEDIA('error') },
  );
/** Un pont tel que `GET /bridges/{id}` le rend : fichiers du client rendus, jeton selon les droits. */
const renderBridge = (bridge: MockBridge) => ({
  ...bridge,
  configuration: bridgeClientFiles(bridge, !sansAdmin()),
});
/** La liste (`findBridges`) n'appelle pas le rendu du pont YARN : pas de fichiers, jamais de jeton. */
const listedBridge = (bridge: MockBridge) => ({ ...bridge, configuration: {} });

/**
 * Dimension de `GET /usages` et `GET /costs` (`UsageHandler`, `CostHandler`) : `for` absent =
 * `tenant`, `for=project` exige `project=<id>`. Toute autre valeur fait lever
 * `IllegalStateException` au backend (500) ; le mock répond 400 nommé, ce que la revue demande
 * (FI-14 : « renvoyer un 400 nommé pour une dimension inconnue »).
 */
function dimensionOf(
  request: Request,
  allowed: readonly string[] = ['project'],
): { project?: string; job?: string; workflow?: string } | Response {
  const url = new URL(request.url);
  const dimension = url.searchParams.get('for') ?? 'tenant';
  if (dimension === 'tenant')
    // 2026-10-05 : le locataire entier exige /tenant/admin (membre ordinaire des e2e : 403).
    return sansAdmin() ? forbiddenFor('/tenant/admin') : {};
  if (allowed.includes(dimension)) {
    const id = url.searchParams.get(dimension);
    return id
      ? { [dimension]: id }
      : badRequest('MISSING_PARAMETER', `Le paramètre ${dimension} est obligatoire.`);
  }
  return badRequest('WRONG_TYPE_PARAMETER', `Dimension inconnue : ${dimension}.`);
}

export function adminHandlers() {
  return [
    // --- quotas et capacité -----------------------------------------------------------
    // `run.max.parallel`, `runs.cpu.max`, `runs.memory.max` : l'USAGE courant, pas un compteur (`QuotaManager`).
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
      if (!quota) return notFound('QUOTA_NOT_FOUND', 'Quota inconnu.');
      return HttpResponse.json(quota, { headers: MEDIA('quota') });
    }),

    http.get(route('/capacity'), () => HttpResponse.json(adminDb.capacity(), { headers: MEDIA('capacity') })),

    // --- usage et coûts ------------------------------------------------------------------
    http.get(route('/usages'), ({ request }) => {
      // `UsageHandler` : tenant, project, job (et jobrun, que la console n'appelle pas).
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
     * `GET /costs` : tenant, project, job, workflow — comme `CostHandler` (`for=job&job=<id>`). Les
     * onglets Coûts d'un job et d'un workflow l'appellent ainsi depuis le 2026-10-05.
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

    /** `GET /costs/projects` (F8.12) : `/tenant/admin` exigé, `from`/`to` illisibles → 400. */
    http.get(route('/costs/projects'), ({ request }) => {
      if (sansAdmin()) return forbiddenFor('/tenant/admin');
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
     * `GET /subscription-usage` (ADR 0089, chantier 5) : administrateur de la plateforme seul (403), 501
     * `feature_disabled` en `saas` (`graal.mock.billing-mode = 'saas'`), `from`/`to` illisibles → 400.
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
      sansAdmin() ? forbiddenAdmin() : HttpResponse.json(adminDb.tickets(), { headers: MEDIA('ticket') }),
    ),

    http.post(route('/tickets'), async ({ request }) => {
      const input = (await request.json()) as {
        title?: unknown;
        description?: unknown;
        details?: MockTicketDetails & { type?: string };
      };
      if (!text(input.title)) return badRequest('MISSING_PARAMETER', 'title est obligatoire.');
      const type = input.details?.type;
      if (type !== 'issue' && type !== 'quota')
        // Un abonnement (`SubscriptionDetails`) exige le défi et un moyen de paiement : hors console.
        return badRequest('MISSING_PARAMETER', 'details.type doit valoir issue ou quota.');
      const ticket = adminDb.createTicket(tenantOf(request) ?? '', {
        title: text(input.title),
        description: text(input.description),
        details: input.details as MockTicketDetails,
      });
      return HttpResponse.json(ticket, { status: 201, headers: MEDIA('ticket') });
    }),

    http.get(route('/tickets/:ticketId'), ({ params }) => {
      if (sansAdmin()) return forbiddenAdmin();
      const ticket = adminDb.ticket(String(params['ticketId']));
      if (!ticket) return notFound('TICKET_NOT_FOUND', 'Ticket inconnu.');
      return HttpResponse.json(ticket, { headers: MEDIA('ticket') });
    }),

    http.patch(route('/tickets/:ticketId'), async ({ params, request }) => {
      const ticket = adminDb.patchTicket(String(params['ticketId']), (await request.json()) as Operations);
      if (!ticket) return notFound('TICKET_NOT_FOUND', 'Ticket inconnu.');
      return HttpResponse.json(ticket, { headers: MEDIA('ticket') });
    }),

    http.delete(route('/tickets/:ticketId'), ({ params }) => {
      if (!adminDb.deleteTicket(String(params['ticketId'])))
        return notFound('TICKET_NOT_FOUND', 'Ticket inconnu.');
      return accepted();
    }),

    // --- pare-feu -------------------------------------------------------------------------
    http.get(route('/firewall/rules'), ({ request }) =>
      sansAdmin()
        ? forbiddenAdmin()
        : HttpResponse.json(isEmptyTenant(request) ? [] : adminDb.firewallRules(), {
            headers: MEDIA('firewall.rule'),
          }),
    ),

    http.post(route('/firewall/rules'), async ({ request }) => {
      const input = (await request.json()) as Record<string, unknown>;
      const type = input['type'];
      if (type !== 'ingress' && type !== 'egress')
        return badRequest('MISSING_PARAMETER', 'type doit valoir ingress ou egress.');
      for (const field of ['protocol', 'ports', 'source', 'target'])
        if (!text(input[field])) return badRequest('MISSING_PARAMETER', `${field} est obligatoire.`);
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
      if (sansAdmin()) return forbiddenAdmin();
      const rule = adminDb.firewallRule(String(params['ruleId']));
      if (!rule) return notFound('FIREWALL_RULE_NOT_FOUND', 'Règle inconnue.');
      return HttpResponse.json(rule, { headers: MEDIA('firewall.rule') });
    }),

    http.patch(route('/firewall/rules/:ruleId'), async ({ params, request }) => {
      const rule = adminDb.patchFirewallRule(String(params['ruleId']), (await request.json()) as Operations);
      if (!rule) return notFound('FIREWALL_RULE_NOT_FOUND', 'Règle inconnue.');
      return HttpResponse.json(rule, { headers: MEDIA('firewall.rule') });
    }),

    http.delete(route('/firewall/rules/:ruleId'), ({ params }) => {
      if (!adminDb.deleteFirewallRule(String(params['ruleId'])))
        return notFound('FIREWALL_RULE_NOT_FOUND', 'Règle inconnue.');
      return accepted();
    }),

    // --- runtimes -------------------------------------------------------------------------
    http.get(route('/runtimes'), () => HttpResponse.json(adminDb.runtimes(), { headers: MEDIA('runtime') })),

    http.post(route('/runtimes'), async ({ request }) => {
      const input = (await request.json()) as Record<string, unknown>;
      for (const field of ['name', 'technical_name', 'project_id', 'base'])
        if (!text(input[field])) return badRequest('MISSING_PARAMETER', `${field} est obligatoire.`);
      // ADR 0097 : comme RuntimeManager — pas de Dockerfile, une base de la table (`python`).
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
      if (!runtime) return notFound('RUNTIME_NOT_FOUND', 'Runtime inconnu.');
      return HttpResponse.json(runtime, { headers: MEDIA('runtime') });
    }),

    http.delete(route('/runtimes/:runtimeId'), ({ params }) => {
      if (!adminDb.deleteRuntime(String(params['runtimeId'])))
        return notFound('RUNTIME_NOT_FOUND', 'Runtime inconnu.');
      return accepted();
    }),

    http.get(route('/runtimes/:runtimeId/versions'), ({ params }) => {
      const runtimeId = String(params['runtimeId']);
      if (!adminDb.runtime(runtimeId)) return notFound('RUNTIME_NOT_FOUND', 'Runtime inconnu.');
      return HttpResponse.json(
        adminDb
          .versions(runtimeId)
          .map(({ runtime_id: _runtime, dependencies: _deps, ...version }) => version),
        { headers: MEDIA('runtimeversion') },
      );
    }),

    http.post(route('/runtimes/:runtimeId/versions'), async ({ params, request }) => {
      const runtime = adminDb.runtime(String(params['runtimeId']));
      if (!runtime) return notFound('RUNTIME_NOT_FOUND', 'Runtime inconnu.');
      // Le catalogue : administrateur de la plateforme seulement (RuntimeManager).
      if (runtime.scope !== 'tenant') return forbiddenAdmin();
      const input = (await request.json()) as Record<string, unknown>;
      for (const field of ['name', 'technical_name'])
        if (!text(input[field])) return badRequest('MISSING_PARAMETER', `${field} est obligatoire.`);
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
      if (!version) return notFound('RUNTIME_VERSION_NOT_FOUND', 'Version inconnue.');
      const { runtime_id: _runtime, ...body } = version;
      return HttpResponse.json(body, { headers: MEDIA('runtimeversion') });
    }),

    http.get(route('/runtimes/:runtimeId/versions/:versionId/dependencies'), ({ params }) => {
      const version = adminDb.version(String(params['runtimeId']), String(params['versionId']));
      if (!version) return notFound('RUNTIME_VERSION_NOT_FOUND', 'Version inconnue.');
      return HttpResponse.json(version.dependencies, { headers: MEDIA('dependency') });
    }),

    http.get(route('/runtimes/:runtimeId/builds'), ({ params }) => {
      const runtimeId = String(params['runtimeId']);
      if (!adminDb.runtime(runtimeId)) return notFound('RUNTIME_NOT_FOUND', 'Runtime inconnu.');
      return HttpResponse.json(
        adminDb.builds(runtimeId).map(({ runtime_id: _runtime, ...build }) => build),
        { headers: MEDIA('build') },
      );
    }),

    http.patch(route('/runtimes/:runtimeId/builds'), ({ params, request }) => {
      const runtimeId = String(params['runtimeId']);
      const runtime = adminDb.runtime(runtimeId);
      if (!runtime) return notFound('RUNTIME_NOT_FOUND', 'Runtime inconnu.');
      // ADR 0097 : le catalogue se construit par la CI ; une construction exige son infrastructure.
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
      if (!build) return notFound('BUILD_NOT_FOUND', 'Construction inconnue.');
      const { runtime_id: _runtime, ...body } = build;
      return HttpResponse.json(body, { headers: MEDIA('build') });
    }),

    http.get(route('/runtimes/:runtimeId/builds/:buildId/logs'), ({ params }) => {
      const build = adminDb.build(String(params['runtimeId']), String(params['buildId']));
      if (!build) return notFound('BUILD_NOT_FOUND', 'Construction inconnue.');
      return HttpResponse.json(adminDb.buildLogs(build), { headers: MEDIA('log') });
    }),

    // --- infrastructures ------------------------------------------------------------------
    // Tableau nu (`findInfrastructures`), filtré par le tenant de l'en-tête.
    http.get(route('/infrastructures'), ({ request }) =>
      HttpResponse.json(adminDb.infrastructures(tenantOf(request)), { headers: MEDIA('infrastructure') }),
    ),

    http.post(route('/infrastructures'), async ({ request }) => {
      const input = (await request.json()) as Record<string, unknown>;
      if (!text(input['name'])) return badRequest('MISSING_PARAMETER', 'name est obligatoire.');
      const target = input['target'] as Record<string, unknown> | undefined;
      // Comme `InfrastructureManager#checkTargetWrite` : namespace, kubeconfig, puis droits rejoués.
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
        // `trusted` : posé par le serveur, jamais lu du corps (contrat 078272fc).
        trusted: trustedAtCreation(target),
      });
      return HttpResponse.json(infrastructure, { status: 201, headers: MEDIA('infrastructure') });
    }),

    http.get(route('/infrastructures/:infrastructureId'), ({ params, request }) => {
      const infrastructure = adminDb.infrastructure(tenantOf(request), String(params['infrastructureId']));
      if (!infrastructure) return notFound('INFRASTRUCTURE_NOT_FOUND', 'Infrastructure inconnue.');
      return HttpResponse.json(infrastructure, { headers: MEDIA('infrastructure') });
    }),

    http.patch(route('/infrastructures/:infrastructureId'), async ({ params, request }) => {
      const id = String(params['infrastructureId']);
      const operations = (await request.json()) as Operations;
      const before = adminDb.infrastructure(tenantOf(request), id);
      if (!before) return notFound('INFRASTRUCTURE_NOT_FOUND', 'Infrastructure inconnue.');
      // La cible après le patch, kubeconfig compris (il n'est jamais stocké ni rendu ensuite).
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
        // Le kubeconfig enregistré reste valable s'il n'est pas remplacé.
        const refused = infrastructureTargetRefusal(candidate, {
          storedKubeconfig: before.target?.mode === 'kubeconfig' && !kubeconfig,
        });
        if (refused) return refused;
      }
      const infrastructure = adminDb.patchInfrastructure(tenantOf(request), id, operations);
      if (!infrastructure) return notFound('INFRASTRUCTURE_NOT_FOUND', 'Infrastructure inconnue.');
      if (infrastructure.target) infrastructure.target = storedTarget(infrastructure.target);
      if (touched) infrastructure.trusted = trustedAfterTargetWrite();
      return HttpResponse.json(infrastructure, { headers: MEDIA('infrastructure') });
    }),

    // `checkInfrastructure` : `application/json` au contrat. Verdict incomplet pour `graal-run-gpu`
    // (le ServiceAccount des runs absent de son namespace), prêt ailleurs.
    http.post(route('/infrastructures/:infrastructureId/check'), ({ params, request }) => {
      const infrastructure = adminDb.infrastructure(tenantOf(request), String(params['infrastructureId']));
      if (!infrastructure) return notFound('INFRASTRUCTURE_NOT_FOUND', 'Infrastructure inconnue.');
      if (infrastructure.type !== 'kubernetes' && infrastructure.target?.type !== 'kubernetes')
        return badRequest(
          'INFRASTRUCTURE_CONFIGURATION_ERROR',
          'The infrastructure has no Kubernetes target',
        );
      return HttpResponse.json(infrastructureCheck(infrastructure));
    }),

    http.delete(route('/infrastructures/:infrastructureId'), ({ params, request }) => {
      if (!adminDb.deleteInfrastructure(tenantOf(request), String(params['infrastructureId'])))
        return notFound('INFRASTRUCTURE_NOT_FOUND', 'Infrastructure inconnue.');
      return accepted();
    }),

    http.get(route('/infrastructures/:infrastructureId/capacity'), ({ params, request }) => {
      const id = String(params['infrastructureId']);
      if (!adminDb.infrastructure(tenantOf(request), id))
        return notFound('INFRASTRUCTURE_NOT_FOUND', 'Infrastructure inconnue.');
      return HttpResponse.json(adminDb.infrastructureCapacity(id), { headers: MEDIA('capacity') });
    }),

    http.get(route('/infrastructures/:infrastructureId/services'), ({ params, request }) => {
      const id = String(params['infrastructureId']);
      if (!adminDb.infrastructure(tenantOf(request), id))
        return notFound('INFRASTRUCTURE_NOT_FOUND', 'Infrastructure inconnue.');
      return HttpResponse.json(
        id === 'inf_graal_run_gpu' ? { ...INFRASTRUCTURE_SERVICES, nvidia: true } : INFRASTRUCTURE_SERVICES,
        { headers: MEDIA('services') },
      );
    }),

    // `findPublicIpsByInfrastructureId` : `application/json` au contrat (tableau de chaînes).
    http.get(route('/infrastructures/:infrastructureId/public-ips'), ({ params, request }) => {
      const id = String(params['infrastructureId']);
      if (!adminDb.infrastructure(tenantOf(request), id))
        return notFound('INFRASTRUCTURE_NOT_FOUND', 'Infrastructure inconnue.');
      return HttpResponse.json(adminDb.publicIps(id));
    }),

    // --- types d'instance (la liste est dans `handlers.ts`, lot de fondation) ----------------
    http.get(route('/instance-types/:instanceTypeId'), ({ params }) => {
      const type = adminDb.instanceType(String(params['instanceTypeId']));
      if (!type) return notFound('INSTANCE_TYPE_NOT_FOUND', 'Type d’instance inconnu.');
      return HttpResponse.json(servedInstanceType(type), { headers: MEDIA('instance-type') });
    }),

    // --- appareils et enrôlements ---------------------------------------------------------
    // `online=true|false` : filtre de présence (ADR 0085) ; toute autre valeur est un 400, comme au contrat.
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
      if (!device) return notFound('DEVICE_NOT_FOUND', 'Appareil inconnu.');
      return HttpResponse.json(device, { headers: MEDIA('device') });
    }),

    // Comme `DeviceManager#updateDevice` : la présence ne se patche pas (ignorée), et `trusted`
    // n'est posé que par l'administrateur de la PLATEFORME (403 sinon, `graal.mock.tenants = forbidden`).
    http.patch(route('/devices/:deviceId'), async ({ params, request }) => {
      const operations = ((await request.json()) as Operations).filter(
        (operation) => !['/online', '/last_seen', '/agent_version'].includes(operation.path),
      );
      if (operations.some((operation) => operation.path === '/trusted') && notPlatformAdmin())
        return forbiddenFor('platform administrator');
      const device = adminDb.patchDevice(String(params['deviceId']), operations);
      if (!device) return notFound('DEVICE_NOT_FOUND', 'Appareil inconnu.');
      return HttpResponse.json(device, { headers: MEDIA('device') });
    }),

    http.delete(route('/devices/:deviceId'), ({ params }) => {
      if (!adminDb.deleteDevice(String(params['deviceId'])))
        return notFound('DEVICE_NOT_FOUND', 'Appareil inconnu.');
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
      if (!enrollment) return notFound('ENROLLMENT_NOT_FOUND', 'Enrôlement inconnu.');
      return HttpResponse.json(enrollment, { headers: MEDIA('enrollment') });
    }),

    http.delete(route('/enrollments/:enrollmentId'), ({ params }) => {
      if (!adminDb.deleteEnrollment(String(params['enrollmentId'])))
        return notFound('ENROLLMENT_NOT_FOUND', 'Enrôlement inconnu.');
      return accepted();
    }),

    // --- bridges ------------------------------------------------------------------------------
    http.get(route('/bridges'), ({ request }) => {
      const { number, size } = pageParams(request);
      const bridges = isEmptyTenant(request) ? [] : adminDb.bridges().map(listedBridge);
      return HttpResponse.json(page(bridges, number, size), { headers: MEDIA('bridge') });
    }),

    // ADR 0054 : un pont `yarn` sans ses quatre métadonnées est refusé (400 `INVALID_DEFINITION`,
    // `BridgeManager#checkYarnBridge`). Le contrat déclare le 400 sans corps : écart nommé dans
    // `L5_CONTRACT_DEFECTS`.
    http.post(route('/bridges'), async ({ request }) => {
      const input = (await request.json()) as Record<string, unknown>;
      if (!text(input['type'])) return badRequest('MISSING_PARAMETER', 'type est obligatoire.');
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

    // Le fichier de jetons n'est rendu qu'à qui peut modifier le pont et utiliser son identité : le
    // membre ordinaire des e2e (`sansAdmin`) ne le reçoit pas.
    http.get(route('/bridges/:bridgeId'), ({ params }) => {
      const bridge = adminDb.bridge(String(params['bridgeId']));
      if (!bridge) return notFound('BRIDGE_NOT_FOUND', 'Bridge inconnu.');
      return HttpResponse.json(renderBridge(bridge), { headers: MEDIA('bridge') });
    }),

    http.patch(route('/bridges/:bridgeId'), async ({ params, request }) => {
      const next = adminDb.patchBridge(String(params['bridgeId']), (await request.json()) as Operations);
      if (!next) return notFound('BRIDGE_NOT_FOUND', 'Bridge inconnu.');
      const missing = missingYarnMetadata(next);
      if (missing) return invalidYarnBridge(missing);
      adminDb.saveBridge(next);
      return HttpResponse.json(renderBridge(next), { headers: MEDIA('bridge') });
    }),

    http.delete(route('/bridges/:bridgeId'), ({ params }) => {
      if (!adminDb.deleteBridge(String(params['bridgeId'])))
        return notFound('BRIDGE_NOT_FOUND', 'Bridge inconnu.');
      return accepted();
    }),
  ];
}
