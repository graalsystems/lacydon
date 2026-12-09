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
import { forbiddenFor, sansAdmin } from './sans-admin';

/** Les droits de créer une ressource de données (ADR 0096), qu'un membre ordinaire n'a pas. */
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
import { secretStoreHandlers } from './secret-store-handlers';
import { kerberosHandlers } from './kerberos-handlers';
import { kerberosK2Handlers } from './kerberos-k2-handlers';
import { scimHandlers } from './scim-handlers';
import { mfaHandlers } from './mfa-handlers';
import { catalogueHandlers } from './catalogue-handlers';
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
 * Handlers MSW — chemins et formes strictement ceux de `packages/api/contract/merged.yaml`.
 * Le média type est celui du contrat (`application/vnd.graal.systems.v1.<ressource>+json`) :
 * le mutator de @graal/api accepte tout `Content-Type` contenant « json », donc une régression
 * sur ce point se verrait.
 */
const MEDIA = (resource: string) => ({
  'Content-Type': `application/vnd.graal.systems.v1.${resource}+json`,
});

const base = () => runtimeEnv().apiUrl.replace(/\/+$/, '');
const route = (path: string) => `${base()}${path}`;

/** ADR 0111 : p50, p95 et taux d'échec des runs terminés (la durée vient de `run.duration_seconds`, plateforme). */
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
 * `JobManager#createRunForJob` et `WorkflowManager#createRun` : un run sans `infrastructure_id`
 * (ni `device_id`) répond 400 `MISSING_PARAMETER`, avec le champ fautif (ADR 0014 §1). C'est la
 * réponse que recevait le bouton « Exécuter » quand il envoyait `{}`.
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

/** Corps d'un `POST …/runs` : l'infrastructure (obligatoire) et les paramètres éventuels. */
async function runInput(request: Request): Promise<{ infrastructure_id?: string; parameters?: string[] }> {
  const text = await request.text();
  return text ? (JSON.parse(text) as { infrastructure_id?: string; parameters?: string[] }) : {};
}

/**
 * Réponse d'une fonction coupée : 501 `feature_disabled`, JAMAIS 404 (règle 2 du CLAUDE.md).
 * La console doit l'afficher comme « fonction indisponible » — c'est ce que vérifie l'onglet
 * Coûts du détail d'un job.
 */
const featureDisabled = (reason: string) =>
  HttpResponse.json(
    { code: 'feature_disabled', message: 'Feature disabled', reason },
    { status: 501, headers: MEDIA('error') },
  );

/** Les refus de `JobManager#checkOptions` pour un job `apachesqoop` (ADR 0071), `undefined` s'il tient. */
function invalidSqoop(options: Record<string, unknown>) {
  const problems = sqoopConnectionProblems(options);
  if (problems.includes('missingConnect')) {
    return HttpResponse.json(
      {
        code: 'MISSING_PARAMETER',
        message: 'Parameter connection_id (ou --connect dans command) is mandatory',
      },
      { status: 400, headers: MEDIA('error') },
    );
  }
  if (problems.length > 0) {
    return HttpResponse.json(
      {
        code: 'INVALID_DEFINITION',
        message:
          'connection_id : la connexion fournit --connect, --username et le mot de passe ; ' +
          'les retirer de command et de password_env',
      },
      { status: 400, headers: MEDIA('error') },
    );
  }
  return undefined;
}

/** Le texte de `ConnectionBindingRules` pour un refus (anglais, comme le serveur), qui nomme la liaison. */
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
 * Les refus de `JobManager.checkConnectionBindings` (ADR 0109, création et PATCH) : 400 `JOB_INVALID` qui
 * nomme la liaison. Les connexions sont celles du PROJET du job (une autre n'y existe pas).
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
    // Lookup public tenant → realm : la seule opération sans X-Tenant.
    http.get(route('/tenants/:tenantId'), ({ params }) => {
      const tenant = db.tenant(String(params['tenantId']));
      if (!tenant) return notFound('tenant_not_found', 'Tenant inconnu.');
      return HttpResponse.json(tenant, { headers: MEDIA('tenant') });
    }),

    // Liste des locataires : réservée à l'administrateur de la plateforme depuis f65384f9 — un
    // utilisateur ordinaire reçoit 403. Les e2e le simulent par `sessionStorage['graal.mock.tenants']
    // = 'forbidden'` (mocks seulement), pour prouver que le sélecteur se replie sur le locataire courant.
    http.get(route('/tenants'), () =>
      typeof sessionStorage !== 'undefined' && sessionStorage.getItem('graal.mock.tenants') === 'forbidden'
        ? HttpResponse.json(
            { code: 'UNAUTHORIZED', message: 'Platform administrator only.' },
            { status: 403, headers: MEDIA('error') },
          )
        : HttpResponse.json(db.tenants(), { headers: MEDIA('tenant') }),
    ),

    // Principal courant et droits effectifs : socle du pattern `Can`.
    http.get(route('/me'), () => HttpResponse.json(CURRENT_USER, { headers: MEDIA('user') })),

    http.get(route('/permissions'), ({ request }) => {
      const url = new URL(request.url);
      const resourceType = url.searchParams.get('resource_type') ?? '';
      // `sessionStorage['graal.mock.sans-admin'] = '1'` (e2e, mocks seulement) : un membre ORDINAIRE,
      // sans `/tenant/admin` — pour prouver que les gestes réservés à l'administrateur sont grisés.
      const permissions = permissionsFor(resourceType);
      // Ni `/tenant/admin` ni le droit de partager (`/<type>/grant`, 6d75ab2f) : un membre ordinaire.
      return HttpResponse.json(
        sansAdmin()
          ? permissions.filter(
              // `/lowcode/execute` : le Tenant Member ne porte que `/lowcode/read` (`iam-updates-1.4-lowcode`).
              (permission) =>
                permission !== '/tenant/admin' &&
                // Lot L08 : ni l'administration de la passerelle ni celle des agents.
                permission !== '/llm/admin' &&
                permission !== '/agent/admin' &&
                permission !== '/lowcode/execute' &&
                // ADR 0096 : le Tenant Member ne crée aucune ressource de données (ni flux, ni entrepôt,
                // ni bucket, ni couche) — Data Engineer, Tenant Privileged ou un rôle de projet le peuvent.
                !DATA_RESOURCE_CREATE.includes(permission) &&
                !permission.endsWith('/grant'),
            )
          : permissions,
      );
    }),

    // `GET /infrastructures` : dans `admin-handlers.ts` (lot L5), qui sert aussi celles qu'on crée.

    http.get(route('/instance-types'), () =>
      // `graal.mock.instance-catalog = 'graal'` : le catalogue réel, que la grille de prix tarife (`pricing-db.ts`).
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
      // Le défaut du serveur (PageUtils), celui que déclare le contrat depuis le 2026-10-31.
      const size = Number(url.searchParams.get('size') ?? 20);
      const graphs = db.graphs().filter((graph) => !type || graph.type === type);
      return HttpResponse.json(page(graphs, number, size), { headers: MEDIA('graph') });
    }),

    http.post(route('/graphs'), async ({ request }) => {
      const input = (await request.json()) as { name?: string };
      if (!input?.name) {
        return HttpResponse.json(
          { code: 'invalid_graph', message: 'Invalid graph', reason: 'Le nom est obligatoire.' },
          { status: 400, headers: MEDIA('error') },
        );
      }
      return HttpResponse.json(db.createGraph(input), { status: 201, headers: MEDIA('graph') });
    }),

    http.get(route('/graphs/:graphId'), ({ params }) => {
      const graph = db.graph(String(params['graphId']));
      if (!graph) return notFound('graph_not_found', 'Graphe inconnu.');
      return HttpResponse.json(graph, { headers: MEDIA('graph') });
    }),

    http.patch(route('/graphs/:graphId'), async ({ params, request }) => {
      const operations = (await request.json()) as { op: string; path: string; value?: unknown }[];
      const graph = db.patchGraph(String(params['graphId']), operations);
      if (!graph) return notFound('graph_not_found', 'Graphe inconnu.');
      return HttpResponse.json(graph, { headers: MEDIA('graph') });
    }),

    http.delete(route('/graphs/:graphId'), ({ params }) => {
      if (!db.deleteGraph(String(params['graphId']))) return notFound('graph_not_found', 'Graphe inconnu.');
      return new HttpResponse(null, { status: 204 });
    }),

    /**
     * `POST /code?download&source=etl&destination=<langage>` — génération de code depuis un DAG
     * (bouton « Exporter »). C'est le module `code` qui relaie le DAG au service low-code et rend une
     * archive ; `POST /tasks/actions` (servi depuis #54, `lowcode-handlers.ts`) ne sert ici qu'à
     * « Vérifier » (`type: verify`). Ici : un fichier
     * texte assez réaliste pour que l'acte 3 se voie, assez bête pour ne rien promettre.
     */
    http.post(route('/code'), async ({ request }) => {
      const url = new URL(request.url);
      if (!url.searchParams.has('download')) return notFound('not_found', 'Route inconnue.');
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

    // --- gouvernance (acte 7b) : rôles, affectations, audit, identités, notifications --------

    http.get(route('/roles/:roleId/permissions'), ({ params }) => {
      const roleId = String(params['roleId']);
      if (!db.role(roleId)) return notFound('role_not_found', 'Rôle inconnu.');
      // Média type `application/json` au contrat comme au backend (pas un vnd).
      return HttpResponse.json(db.rolePermissions(roleId));
    }),

    http.get(route('/roles/:roleId'), ({ params }) => {
      const role = db.role(String(params['roleId']));
      if (!role) return notFound('role_not_found', 'Rôle inconnu.');
      return HttpResponse.json(role, { headers: MEDIA('role') });
    }),

    http.delete(route('/roles/:roleId'), ({ params }) => {
      if (!db.deleteRole(String(params['roleId']))) return notFound('role_not_found', 'Rôle inconnu.');
      // Le backend répond 202 Accepted sans corps sur les suppressions IAM.
      return new HttpResponse(null, { status: 202 });
    }),

    // Tableau nu, comme `GET /projects` : le contrat n'a pas de page ici.
    http.get(route('/roles'), () => HttpResponse.json(db.roles(), { headers: MEDIA('role') })),

    http.post(route('/roles'), async ({ request }) => {
      if (!(request.headers.get('Content-Type') ?? '').includes('vnd.graal.systems.v1.role+json')) {
        // Le backend ne trouve pas la route sans le média type exact : on reproduit le 404.
        return notFound('not_found', 'Route inconnue (Content-Type attendu : role+json).');
      }
      const input = (await request.json()) as { name?: string; description?: string };
      if (!input?.name) {
        return HttpResponse.json(
          { code: 'invalid_role', message: 'Invalid role', reason: 'Le nom est obligatoire.' },
          { status: 400, headers: MEDIA('error') },
        );
      }
      if (db.roles().some((role) => role.name === input.name)) {
        return HttpResponse.json(
          {
            code: 'role_already_exists',
            message: 'Role already exists',
            reason: 'Un rôle porte déjà ce nom.',
            errors: { name: 'Un rôle porte déjà ce nom.' },
          },
          { status: 409, headers: MEDIA('error') },
        );
      }
      return HttpResponse.json(
        db.createRole({ name: input.name, ...(input.description ? { description: input.description } : {}) }),
        { status: 201, headers: MEDIA('role') },
      );
    }),

    http.get(route('/assignments/:assignmentId'), ({ params }) => {
      const assignment = db.assignment(String(params['assignmentId']));
      // 6d75ab2f : par id, un membre ordinaire ne lit que les siennes — les autres sont 404, pas 403.
      if (sansAdmin() && assignment?.principal_id !== CURRENT_USER.id)
        return notFound('assignment_not_found', 'Affectation inconnue.');
      if (!assignment) return notFound('assignment_not_found', 'Affectation inconnue.');
      return HttpResponse.json(assignment, { headers: MEDIA('assignment') });
    }),

    http.delete(route('/assignments/:assignmentId'), ({ params }) => {
      if (!db.deleteAssignment(String(params['assignmentId'])))
        return notFound('assignment_not_found', 'Affectation inconnue.');
      return new HttpResponse(null, { status: 202 });
    }),

    http.get(route('/assignments'), ({ request }) => {
      const url = new URL(request.url);
      const resourceType = url.searchParams.get('resource_type');
      const resourceId = url.searchParams.get('resource_id');
      // 6d75ab2f : la liste GLOBALE est réservée à /tenant/admin ; par ressource, complète pour qui
      // peut la partager (/<type>/grant), sinon les SIENNES seulement — un membre ordinaire ici.
      if (sansAdmin() && !(resourceType && resourceId)) return forbiddenFor('/tenant/admin');
      const rows = db
        .assignments(resourceType && resourceId ? { resourceType, resourceId } : undefined)
        .filter((row) => !sansAdmin() || row.assignment?.principal_id === CURRENT_USER.id);
      return HttpResponse.json(rows, { headers: MEDIA('roleprincipalassignment') });
    }),

    http.post(route('/assignments'), async ({ request }) => {
      const input = (await request.json()) as {
        resource_type?: string;
        resource_id?: string;
        principal_type?: string;
        principal_id?: string;
        role_id?: string;
      };
      if (!input.role_id || !input.principal_id || !input.resource_id) {
        return HttpResponse.json(
          {
            code: 'invalid_assignment',
            message: 'Invalid assignment',
            reason: 'Rôle, principal et ressource sont obligatoires.',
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
      });
      return HttpResponse.json(created, { status: 201, headers: MEDIA('assignment') });
    }),

    // 9a9b9a95 : l'audit du locataire est réservé à /tenant/admin ou /audit/read.
    http.get(route('/auditlogs'), () =>
      sansAdmin()
        ? forbiddenFor('/tenant/admin, /audit/read')
        : HttpResponse.json(db.auditLogs(), { headers: MEDIA('auditlog') }),
    ),

    http.get(route('/identities'), () => HttpResponse.json(db.identities(), { headers: MEDIA('identity') })),

    // `UserManager#anon` : le mot de passe est rendu masqué (`***************`), jamais absent.
    http.get(route('/users'), () =>
      HttpResponse.json(
        db.users().map((user) => ({ ...user, password: MASKED_PASSWORD })),
        { headers: MEDIA('user') },
      ),
    ),

    // Forme interne du backend (`{icon, to, subject, body, vars}`), pas le schéma du contrat.
    http.get(route('/notifications'), () =>
      HttpResponse.json(db.notifications(), { headers: MEDIA('notification') }),
    ),

    http.post(route('/notifications'), async ({ request }) => {
      const input = (await request.json()) as {
        icon?: string;
        to?: string;
        subject?: string;
        body?: string;
        vars?: Record<string, unknown>;
      };
      db.addNotification({
        icon: input.icon ?? 'info',
        to: input.to ?? CURRENT_USER.id,
        subject: input.subject ?? '',
        body: input.body ?? '',
        vars: input.vars ?? {},
      });
      return new HttpResponse(null, { status: 201 });
    }),

    // --- workflows : détail, runs, événements ---------------------------------

    http.get(route('/workflows/:workflowId/stats'), ({ params }) => {
      const workflowId = String(params['workflowId']);
      if (!db.workflow(workflowId)) return notFound('workflow_not_found', 'Workflow inconnu.');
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
      if (!db.workflowRun(runId)) return notFound('run_not_found', 'Run inconnu.');
      return HttpResponse.json(db.workflowRunEvents(workflowId, runId), { headers: MEDIA('event') });
    }),

    http.get(route('/workflows/:workflowId/runs/:runId'), ({ params }) => {
      const run = db.workflowRun(String(params['runId']));
      if (!run) return notFound('run_not_found', 'Run inconnu.');
      return HttpResponse.json(run, { headers: MEDIA('workflowrun') });
    }),

    http.patch(route('/workflows/:workflowId/runs/:runId'), async ({ params, request }) => {
      const operations = (await request.json()) as { op: string; path: string; value?: unknown }[];
      const run = db.patchWorkflowRun(String(params['runId']), operations);
      if (!run) return notFound('run_not_found', 'Run inconnu.');
      // Média `jobrun`, comme le backend (`WorkflowHandler#updateRun`) — écart du contrat, voir
      // `handlers.contract.test.ts`.
      return HttpResponse.json(run, { headers: MEDIA('jobrun') });
    }),

    http.delete(route('/workflows/:workflowId/runs/:runId'), ({ params }) => {
      if (!db.deleteWorkflowRun(String(params['runId']))) return notFound('run_not_found', 'Run inconnu.');
      return new HttpResponse(null, { status: 204 });
    }),

    http.get(route('/workflows/:workflowId/runs'), ({ params }) => {
      const workflowId = String(params['workflowId']);
      if (!db.workflow(workflowId)) return notFound('workflow_not_found', 'Workflow inconnu.');
      return HttpResponse.json(db.workflowRuns(workflowId), { headers: MEDIA('workflowrun') });
    }),

    http.post(route('/workflows/:workflowId/runs'), async ({ params, request }) => {
      const input = await runInput(request);
      if (!input.infrastructure_id) return missingInfrastructure();
      // ADR 0102 : un paramètre déclaré obligatoire, sans valeur ni défaut, refuse le lancement.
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
      if (!run) return notFound('workflow_not_found', 'Workflow inconnu.');
      // 201 et média `jobrun`, comme le backend (`WorkflowHandler#createRunForWorkflow`).
      return HttpResponse.json(run, { status: 201, headers: MEDIA('jobrun') });
    }),

    http.get(route('/workflows/:workflowId'), ({ params }) => {
      const workflow = db.workflow(String(params['workflowId']));
      if (!workflow) return notFound('workflow_not_found', 'Workflow inconnu.');
      return HttpResponse.json(workflow, { headers: MEDIA('workflow') });
    }),

    http.patch(route('/workflows/:workflowId'), async ({ params, request }) => {
      const operations = (await request.json()) as { op: string; path: string; value?: unknown }[];
      // Les webhooks d'un workflow sont signés comme ceux d'un job (`WorkflowManager`, 2026-10-19).
      if (declaresAi(operations)) return aiDisabled();
      const legacy = legacyWebhooks(structuredClone(db.workflow(String(params['workflowId']))));
      const workflow = db.patchWorkflow(String(params['workflowId']), operations);
      if (!workflow) return notFound('workflow_not_found', 'Workflow inconnu.');
      return HttpResponse.json(revealOnce(workflow, legacy), { headers: MEDIA('workflow') });
    }),

    http.delete(route('/workflows/:workflowId'), ({ params }) => {
      if (!db.deleteWorkflow(String(params['workflowId'])))
        return notFound('workflow_not_found', 'Workflow inconnu.');
      return new HttpResponse(null, { status: 204 });
    }),

    // Facturation hors périmètre v1 : le contrat répond 501, pas 404.
    // `GET /costs` : dans `admin-handlers.ts` (lot L5) — tenant et projet servis, job et workflow en 501.

    http.post(route('/projects'), async ({ request }) => {
      const input = (await request.json()) as { name?: string };
      if (!input?.name) {
        return HttpResponse.json(
          { code: 'invalid_project', message: 'Invalid project', reason: 'Le nom est obligatoire.' },
          { status: 400, headers: MEDIA('error') },
        );
      }
      if (db.projects().some((project) => project.name === input.name)) {
        return HttpResponse.json(
          {
            code: 'project_already_exists',
            message: 'Project already exists',
            reason: 'Un projet porte déjà ce nom dans cette organisation.',
            errors: { name: 'Un projet porte déjà ce nom.' },
          },
          { status: 409, headers: MEDIA('error') },
        );
      }
      return HttpResponse.json(db.createProject(input), { status: 201, headers: MEDIA('project') });
    }),

    http.get(route('/projects/:projectId/workflows'), ({ params, request }) => {
      const projectId = String(params['projectId']);
      if (!db.project(projectId)) return notFound('project_not_found', 'Projet inconnu.');
      const url = new URL(request.url);
      const number = Number(url.searchParams.get('page') ?? 0);
      const size = Number(url.searchParams.get('size') ?? 20);
      return HttpResponse.json(page(db.workflows(projectId), number, size), { headers: MEDIA('workflow') });
    }),

    http.post(route('/projects/:projectId/workflows'), async ({ params, request }) => {
      const projectId = String(params['projectId']);
      if (!db.project(projectId)) return notFound('project_not_found', 'Projet inconnu.');
      const input = (await request.json()) as Record<string, never>;
      return HttpResponse.json(revealOnce(db.createWorkflow(projectId, input)), {
        status: 201,
        headers: MEDIA('workflow'),
      });
    }),

    // ADR 0105, lot H5 : l'import Oozie. Le traducteur est côté graal-api ; le faux rend un rapport plausible et
    // refuse un XML sans <workflow-app> comme lui (400 INVALID_DEFINITION).
    http.post(route('/projects/:projectId/imports/oozie'), async ({ params, request }) => {
      const projectId = String(params['projectId']);
      if (!db.project(projectId)) return notFound('project_not_found', 'Projet inconnu.');
      const input = (await request.json()) as {
        workflow_xml?: string;
        dry_run?: boolean;
        name_prefix?: string;
      };
      if (!input.workflow_xml?.includes('<workflow-app')) {
        return HttpResponse.json(
          { code: 'INVALID_DEFINITION', reason: 'workflow_xml : élément racine <workflow-app> attendu' },
          { status: 400, headers: MEDIA('error') },
        );
      }
      const prefix = input.name_prefix ?? 'ventes-quotidien';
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
              name: `${prefix}-chargement`,
              type: 'hive',
              node: 'chargement',
              ...(dryRun ? {} : { id: 'job_oz2', created: true }),
            },
          ],
          schedule: '30 3 * * *',
          timezone: 'Europe/Paris',
          untranslated: [
            {
              node: 'nettoyage',
              type: 'pig',
              reason: 'Pig : pas de Pig dans graal, réécriture en Spark ou en low-code',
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
      if (!db.job(jobId)) return notFound('job_not_found', 'Job inconnu.');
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
      if (!db.job(String(params['jobId']))) return notFound('job_not_found', 'Job inconnu.');
      // Alertes (2026-10-19) : `ai` en 501 ; ids et secrets des webhooks nouveaux, rendus une fois.
      if (declaresAi(operations)) return aiDisabled();
      const legacy = legacyWebhooks(structuredClone(db.job(String(params['jobId']))));
      // ADR 0109 : les liaisons du job PATCHÉ sont jugées avant toute écriture (rien n'est appliqué sur refus).
      const candidate = structuredClone(db.job(String(params['jobId']))!) as Record<string, unknown>;
      for (const operation of operations) applyPatch(candidate, operation);
      const refused = invalidBindings(
        candidate['options'] as Record<string, unknown> | undefined,
        String(candidate['project_id'] ?? ''),
      );
      if (refused) return refused;
      const job = db.patchJob(String(params['jobId']), operations);
      if (!job) return notFound('job_not_found', 'Job inconnu.');
      return HttpResponse.json(revealOnce(job, legacy), { headers: MEDIA('job') });
    }),

    http.get(route('/jobs/:jobId'), ({ params }) => {
      const job = db.job(String(params['jobId']));
      if (!job) return notFound('job_not_found', 'Job inconnu.');
      return HttpResponse.json(job, { headers: MEDIA('job') });
    }),

    // `findJobs` (2026-11-06) : tous les jobs du locataire, paginés, filtrables par `type` comme au backend
    // (`JobHandler#findJobs`). Lu par « Utilisé par » des secrets (`Job.secrets`).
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

    // Tableau nu, au contrat (`type: array`) comme au backend : pas de page ici.
    http.get(route('/projects'), ({ request }) =>
      HttpResponse.json(db.projects(request.headers.get('X-Tenant')), { headers: MEDIA('project') }),
    ),

    http.get(route('/projects/:projectId'), ({ params }) => {
      const project = db.project(String(params['projectId']));
      if (!project) return notFound('project_not_found', 'Projet inconnu.');
      return HttpResponse.json(project, { headers: MEDIA('project') });
    }),

    // 2026-10-23 — réglages du projet : `updateProject` (200, le projet) et `deleteProjectById` (202).
    http.patch(route('/projects/:projectId'), async ({ params, request }) => {
      const operations = (await request.json()) as { op: string; path: string; value?: unknown }[];
      if (operations.some((operation) => operation.path === '/name' && !operation.value)) {
        return HttpResponse.json(
          { code: 'MISSING_PARAMETER', message: 'Parameter name is mandatory' },
          { status: 400, headers: MEDIA('error') },
        );
      }
      const project = db.patchProject(String(params['projectId']), operations);
      if (!project) return notFound('PROJECT_NOT_FOUND', 'Projet inconnu.');
      return HttpResponse.json(project, { headers: MEDIA('project') });
    }),

    http.delete(route('/projects/:projectId'), ({ params }) =>
      db.deleteProject(String(params['projectId']))
        ? new HttpResponse(null, { status: 202 })
        : notFound('PROJECT_NOT_FOUND', 'Projet inconnu.'),
    ),

    http.get(route('/projects/:projectId/jobs'), ({ params, request }) => {
      const projectId = String(params['projectId']);
      if (!db.project(projectId)) return notFound('project_not_found', 'Projet inconnu.');
      const url = new URL(request.url);
      const type = url.searchParams.get('type');
      const number = Number(url.searchParams.get('page') ?? 0);
      const size = Number(url.searchParams.get('size') ?? 200);
      const jobs = db.jobs(projectId).filter((job) => !type || job.options?.type === type);
      return HttpResponse.json(page(jobs, number, size), { headers: MEDIA('job') });
    }),

    /**
     * `createJobForProject`. Comme le backend (C10, liste blanche de types) : un type **non prouvé**
     * (registre §0) répond `501 feature_disabled` en nommant le type — aucune ressource créée ; un
     * type inconnu du registre, 400 ; un nom déjà pris dans le projet, 409. Sinon 201 et le `Job`.
     *
     * Sqoop clé en main (ADR 0071) : les règles de `connection_id` (`JobManager#checkOptions`) passent
     * AVANT la liste blanche du mock, pour que l'assistant voie le refus du backend : connexion +
     * `--connect`/`--username`/`password_env` → 400 `INVALID_DEFINITION` ; ni connexion ni `--connect`
     * → 400 `MISSING_PARAMETER`. Une définition valide reçoit ensuite le 501 d'un type non prouvé.
     */
    http.post(route('/projects/:projectId/jobs'), async ({ params, request }) => {
      const projectId = String(params['projectId']);
      if (!db.project(projectId)) return notFound('project_not_found', 'Projet inconnu.');
      if (!(request.headers.get('Content-Type') ?? '').includes('vnd.graal.systems.v1.job+json')) {
        return notFound('not_found', 'Route inconnue (Content-Type attendu : job+json).');
      }
      const input = (await request.json()) as Omit<ContractJob, 'id' | 'project_id'>;
      const type = input?.options?.type;
      if (!input?.name || !isJobType(type)) {
        return HttpResponse.json(
          {
            code: 'invalid_job',
            message: 'Invalid job',
            reason: !input?.name ? 'Le nom est obligatoire.' : `Type de job inconnu : ${String(type)}.`,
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
        return featureDisabled(
          `Le type de job « ${type} » n'est pas encore disponible sur cette installation.`,
        );
      }
      if (db.jobs(projectId).some((job) => job.name === input.name)) {
        return HttpResponse.json(
          {
            code: 'job_already_exists',
            message: 'Job already exists',
            reason: 'Un job porte déjà ce nom dans ce projet.',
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
     * `findLatestRunsByProjectId` rend des lignes COMPOSITES `RunWithJob` (`{run, job}`, média
     * `jobrun-with-job`), au contrat comme au backend (`ProjectHandler`). Le mock rendait des runs
     * à plat : la console lisait `run.job_id` sur une ligne qui n'en a pas.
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
      if (!db.job(jobId)) return notFound('job_not_found', 'Job inconnu.');
      return HttpResponse.json(db.runs(jobId), { headers: MEDIA('jobrun') });
    }),

    // Le backend répond 201 (`ServerResponse.created`), le contrat déclare 200 : on suit le backend.
    http.post(route('/jobs/:jobId/runs'), async ({ params, request }) => {
      const input = await runInput(request);
      if (!input.infrastructure_id) return missingInfrastructure();
      const run = db.createRun(String(params['jobId']), 'Camille Martin', {
        infrastructure_id: input.infrastructure_id,
        ...(input.parameters ? { parameters: input.parameters } : {}),
      });
      if (!run) return notFound('job_not_found', 'Job inconnu.');
      return HttpResponse.json(run, { status: 201, headers: MEDIA('jobrun') });
    }),

    http.get(route('/jobs/:jobId/runs/:runId/logs'), ({ params, request }) => {
      const runId = String(params['runId']);
      if (!db.run(runId)) return notFound('run_not_found', 'Run inconnu.');
      const url = new URL(request.url);
      const from = Number(url.searchParams.get('cursor') ?? 0);
      const { entries, cursor } = logsFor(runId, Number.isFinite(from) ? from : 0);
      return HttpResponse.json(entries, {
        // Le contrat expose le curseur en en-tête X-Cursor (LogViewer, suivi incrémental).
        headers: { ...MEDIA('log'), 'X-Cursor': String(cursor) },
      });
    }),

    // Journal en direct (SSE, `JobHandler#streamLogs`) : `status`, lots `log` (id = curseur), `end` si le
    // run est terminé. Le mock ferme après les lignes disponibles : un run en cours se reconnecte avec
    // Last-Event-ID et ne reçoit que la suite, comme après une coupure.
    http.get(route('/jobs/:jobId/runs/:runId/logs/stream'), ({ params, request }) => {
      const runId = String(params['runId']);
      const run = db.run(runId);
      if (!run) return notFound('run_not_found', 'Run inconnu.');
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

    // Journal complet en texte (`JobHandler#downloadLogs`) : `<at> [source] message`, la source n'étant
    // écrite que si le run en a plusieurs.
    http.get(route('/jobs/:jobId/runs/:runId/logs/download'), ({ params }) => {
      const runId = String(params['runId']);
      if (!db.run(runId)) return notFound('run_not_found', 'Run inconnu.');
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
      if (!db.run(runId)) return notFound('run_not_found', 'Run inconnu.');
      return HttpResponse.json(db.runEvents(runId), { headers: MEDIA('event') });
    }),

    // Lot L4 : servi en `application/json` (`JobHandler#getRunReport`) ; sans rapport, 200 à listes vides.
    http.get(route('/jobs/:jobId/runs/:runId/report'), ({ params }) => {
      const runId = String(params['runId']);
      if (!db.run(runId)) return notFound('run_not_found', 'Run inconnu.');
      return HttpResponse.json(db.runReport(runId));
    }),

    // ADR 0111 : mesures d'un run, noms et séries d'un job (`measures`, le mot `metrics` est pris par les ressources).
    http.get(route('/jobs/:jobId/runs/:runId/measures'), ({ params }) => {
      const runId = String(params['runId']);
      if (!db.run(runId)) return notFound('run_not_found', 'Run inconnu.');
      return HttpResponse.json(db.runMeasures(runId));
    }),

    http.get(route('/jobs/:jobId/measures'), ({ params }) => {
      const jobId = String(params['jobId']);
      if (!db.job(jobId)) return notFound('job_not_found', 'Job inconnu.');
      return HttpResponse.json(db.jobMeasureNames(jobId));
    }),

    http.get(route('/jobs/:jobId/measures/:name'), ({ params, request }) => {
      const jobId = String(params['jobId']);
      if (!db.job(jobId)) return notFound('job_not_found', 'Job inconnu.');
      const from = new URL(request.url).searchParams.get('from');
      return HttpResponse.json(db.jobMeasureSeries(jobId, decodeURIComponent(String(params['name'])), from));
    }),

    // `metric` est requis (`JobHandler#findMetricsByJobIdAndRunId` : MISSING_PARAMETER sinon).
    http.get(route('/jobs/:jobId/runs/:runId/metrics'), ({ params, request }) => {
      const runId = String(params['runId']);
      if (!db.run(runId)) return notFound('run_not_found', 'Run inconnu.');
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
      if (!db.runFiles(runId).includes(filename)) return notFound('run_not_found', 'Fichier inconnu.');
      return new HttpResponse(new Uint8Array([0x50, 0x41, 0x52, 0x31]), {
        headers: { 'Content-Type': 'application/octet-stream' },
      });
    }),

    // Média `application/json` (pas un vnd), au contrat comme au backend (`JobHandler#getFiles`).
    http.get(route('/jobs/:jobId/runs/:runId/files'), ({ params }) => {
      const runId = String(params['runId']);
      if (!db.run(runId)) return notFound('run_not_found', 'Run inconnu.');
      return HttpResponse.json(db.runFiles(runId));
    }),

    http.patch(route('/jobs/:jobId/runs/:runId'), async ({ params, request }) => {
      const operations = (await request.json()) as { op: string; path: string; value?: unknown }[];
      const run = db.patchRun(String(params['runId']), operations);
      if (!run) return notFound('run_not_found', 'Run inconnu.');
      return HttpResponse.json(run, { headers: MEDIA('jobrun') });
    }),

    // Un run sur un site edge porte sa livraison (ADR 0085, `JobRun.delivery`).
    http.get(route('/jobs/:jobId/runs/:runId'), ({ params }) => {
      const runId = String(params['runId']);
      const run = db.run(runId);
      if (!run) return notFound('run_not_found', 'Run inconnu.');
      const delivery = db.runDelivery(runId);
      return HttpResponse.json(delivery ? { ...run, delivery } : run, { headers: MEDIA('jobrun') });
    }),

    // Aire Données (lot L2) : buckets et explorateur, catalogue, entrepôts SQL.
    ...dataHandlers(),
    // Aire ML (lot L3) : expériences, runs, métriques et paramètres ; registre de modèles.
    ...mlHandlers(),
    // Aire Accès (lot L4) : utilisateurs, groupes, jetons, secrets, librairies, fournisseurs d'identité.
    ...accessHandlers(),
    ...adminHandlers(),
    // Lot L01 — facturation : moyens de paiement, factures, transactions (`billing-handlers.ts`).
    ...billingHandlers(),
    // ADR 0089 : la grille de prix et les estimations (page « Tarifs »).
    ...pricingHandlers(),
    ...workloadsHandlers(),
    // R2.4 : le journal d'audit des ACTIONS (`GET /audit/actions`).
    ...auditHandlers(),
    // Volet social (#52) : timeline, commentaires, réactions, abonnements.
    ...socialHandlers(),
    // Galerie de gabarits et actions sur un DAG (#54).
    ...lowcodeHandlers(),
    // Recherche globale (ADR 0043).
    ...searchHandlers(),
    // Usage CPU et mémoire d'un espace et d'un endpoint (ADR 0053).
    ...usageHandlers(),
    // Sessions interactives (ADR 0042 §5).
    ...sessionsHandlers(),
    // F9.11 : la marque blanche du locataire (`GET /style`, `PATCH /style`).
    ...styleHandlers(),
    // ADR 0095 : le coffre des secrets du locataire (`/secret-store`).
    ...secretStoreHandlers(),
    // ADR 0114 (KG2e) : le KDC Kerberos géré du locataire (`/kerberos/kdc…`).
    ...kerberosHandlers(),
    // ADR 0114 (lot K2) : realms du locataire et identités Kerberos d'un projet.
    ...kerberosK2Handlers(),
    // ADR 0121 : l'administration du provisionnement SCIM du locataire (`/scim/configuration…`).
    ...scimHandlers(),
    ...mfaHandlers(),
    // Orchestration (2026-10-10) : tentatives d'étape, backfills, déclencheurs.
    ...orchestrationHandlers(),
    // Alertes d'un job (2026-10-19) : derniers envois.
    ...alertsHandlers(),
    // Lot L08 — passerelle LLM, RAG, assistants, agents gouvernés (ADR 0080).
    ...aiHandlers(),
    // Lot L07 : connexions de données, lignage, qualité, recherche du catalogue, aperçu par étape.
    ...l07Handlers(),
    // Pare-feu (2026-11-06) : les flux sortants qu'ouvrent les connexions, en lecture seule.
    ...egressHandlers(),
    // Les erreurs de la console (`POST /client-errors`) : servies ici, rien ne sort du navigateur.
    ...clientErrorsHandlers(),
    ...catalogueHandlers(),
    // ADR 0120 : magasins gérés non SQL et politique des moteurs (`datastore-handlers.ts`).
    ...datastoreHandlers(),
  ];
}

/**
 * Code généré rendu par `applyTask` : assez réaliste pour que l'export de l'acte 3 se voie,
 * assez bête pour ne rien promettre. Le vrai générateur vit dans `lowcode/`.
 */
function generatedCode(language: string, dag: unknown): string {
  const lowcode = (dag ?? {}) as { tasks?: { id: string; type: string }[] };
  const steps = (lowcode.tasks ?? []).map((task) => `#  - ${task.id} (${task.type})`).join('\n');
  return [
    `# graal.systems — code généré (${language})`,
    "# Ce fichier est votre propriété : il s'exécute hors de graal.",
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
