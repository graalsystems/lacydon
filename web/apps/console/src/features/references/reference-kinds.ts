// SPDX-License-Identifier: Apache-2.0
import type { QueryKey, UseQueryOptions } from '@tanstack/react-query';
import {
  identitiesQuery,
  infrastructuresQuery,
  instanceTypesQuery,
  graphQuery,
  jobQuery,
  jobRunsQuery,
  jobsQuery,
  projectQuery,
  projectsQuery,
  roleQuery,
  rolesQuery,
  runQuery,
  workflowQuery,
  workflowRunQuery,
  workflowRunsQuery,
  workflowsQuery,
} from '@/api/queries';
import {
  accessHref,
  applicationQuery,
  applicationsQuery,
  groupQuery,
  groupsQuery,
  identityProviderQuery,
  identityProvidersQuery,
  identityQuery,
  memberName,
  type ContractMember,
  memberQuery,
  membersQuery,
  secretQuery,
  secretsQuery,
} from '@/features/access/access-api';
import { adminHref } from '@/features/admin/admin-href';
import { bridgeQuery } from '@/features/admin/bridges/bridge-api';
import { deviceQuery } from '@/features/admin/devices/device-api';
import { endpointQuery, endpointsQuery } from '@/features/admin/endpoints/endpoint-api';
import { firewallRuleQuery } from '@/features/admin/firewall/firewall-api';
import { infrastructureQuery, instanceTypeQuery } from '@/features/admin/infrastructures/infrastructure-api';
import {
  buildQuery,
  runtimeQuery,
  runtimesQuery,
  runtimeVersionQuery,
} from '@/features/admin/runtimes/runtime-api';
import { streamQuery, streamsQuery } from '@/features/admin/streams/stream-api';
import { ticketQuery } from '@/features/admin/tickets/tickets-api';
import { workspaceQuery, workspacesQuery } from '@/features/admin/workspaces/workspace-api';
import { agentPoliciesQuery, agentPolicyQuery, approvalQuery } from '@/features/ai/agents/agents-api';
import { aiHref } from '@/features/ai/ai-href';
import {
  llmModelQuery,
  llmModelsQuery,
  llmProviderQuery,
  llmProvidersQuery,
} from '@/features/ai/llm/llm-api';
import { ragIndexesQuery, ragIndexQuery } from '@/features/ai/rag/rag-api';
import { bucketQuery, bucketsQuery } from '@/features/data/buckets/bucket-api';
import { glossaryHref, glossaryTermQuery } from '@/features/data/catalog/glossary-api';
import { connectionQuery, connectionsQuery } from '@/features/data/connections/connection-api';
import { connectionHref } from '@/features/data/connections/connection-href';
import {
  identitiesQuery as kerberosIdentitiesQuery,
  identityQuery as kerberosIdentityQuery,
} from '@/features/data/kerberos-identities/identity-api';
import { identityHref } from '@/features/data/kerberos-identities/identity-href';
import { realmsQuery } from '@/features/admin/kerberos/realm-api';
import { warehouseQuery, warehousesQuery } from '@/features/data/warehouses/warehouse-api';
import { datastoreQuery, datastoresQuery } from '@/features/data/datastores/datastore-api';
import {
  experimentHref,
  experimentQuery,
  experimentRunQuery,
  experimentRunsQuery,
  experimentsQuery,
} from '@/features/ml/experiments/experiment-api';
import { modelHref, modelQuery, modelsQuery } from '@/features/ml/models/model-api';
import { sessionHref, sessionQuery, sessionsQuery } from '@/features/sessions/session-api';

/**
 * Références entre ressources (retour de Vincent du 2026-11-04) : partout où la console montre
 * l'identifiant d'un autre objet — l'identité d'exécution d'un job, le projet d'une session, le
 * secret d'une connexion —, elle montre son NOM et un lien vers sa page. Ce fichier dit, pour
 * chaque sorte de référence, OÙ lire ce nom et OÙ mène le lien ; `use-reference.ts` fait la
 * lecture, `entity-ref.tsx` le rendu.
 *
 * Deux façons de résoudre, dans cet ordre :
 *   1. une LISTE déjà servie par l'écran de la ressource (`GET /identities`, `GET /buckets`…) : une
 *      seule requête, en cache, quel que soit le nombre de lignes d'un tableau — jamais de N+1 ;
 *   2. le DÉTAIL (`GET /…/{id}`) quand il n'y a pas de liste, quand la liste est paginée et que
 *      l'objet n'est pas sur la première page, ou pour un fil d'Ariane (`prefer: 'one'`), dont la
 *      page charge déjà ce même détail sous la même clé de cache.
 * Une liste COMPLÈTE qui ne contient pas l'identifiant le dit absent (supprimé, autre locataire) :
 * pas de requête de détail, qui finirait en 404, et pas de lien vers une page vide.
 */
export type ReferenceKind =
  | 'project'
  | 'job'
  | 'workflow'
  | 'jobRun'
  | 'workflowRun'
  | 'identity'
  | 'user'
  | 'principal'
  | 'group'
  | 'role'
  | 'secret'
  | 'application'
  | 'identityProvider'
  | 'infrastructure'
  | 'instanceType'
  | 'bucket'
  | 'warehouse'
  | 'datastore'
  | 'connection'
  | 'kerberosIdentity'
  | 'kerberosRealm'
  | 'endpoint'
  | 'workspace'
  | 'session'
  | 'stream'
  | 'bridge'
  | 'device'
  | 'runtime'
  | 'runtimeVersion'
  | 'runtimeBuild'
  | 'firewallRule'
  | 'ticket'
  | 'graph'
  | 'glossaryTerm'
  | 'llmModel'
  | 'llmProvider'
  | 'ragIndex'
  | 'agentPolicy'
  | 'approval'
  | 'model'
  | 'experiment'
  | 'experimentRun';

/** Le contexte d'une référence dont l'adresse ou la lecture passe par un parent. */
export type ReferenceScope = {
  projectId?: string | undefined;
  jobId?: string | undefined;
  workflowId?: string | undefined;
  runtimeId?: string | undefined;
  experimentId?: string | undefined;
};

/** Ce qu'une source sait d'une référence. */
export type Resolution =
  | { state: 'found'; name: string | undefined; href: string | undefined }
  /** Absent d'une liste complète : supprimé, ou hors de portée. Rien d'autre à demander. */
  | { state: 'missing' }
  /** Absent d'une page partielle : la source suivante (le détail) peut le trouver. */
  | { state: 'unknown' };

export type ReferenceSource = {
  /** `list` : une requête pour toutes les lignes ; `one` : la requête de détail de l'objet. */
  via: 'list' | 'one';
  options: UseQueryOptions<unknown, Error, Resolution, QueryKey>;
};

type Spec = {
  /** Listes, dans l'ordre d'interrogation (un « principal » cherche parmi les utilisateurs, puis les identités). */
  lists?: (tenant: string, id: string, scope: ReferenceScope) => ReferenceSource[];
  one?: (tenant: string, id: string, scope: ReferenceScope) => ReferenceSource | undefined;
};

const enc = encodeURIComponent;

/** Ce qu'une source lit d'un objet : son identifiant, de quoi le nommer, de quoi construire son adresse. */
type Item = {
  id?: string | null;
  name?: string | null;
  project_id?: string | null;
  title?: string;
  description?: string;
  summary?: string;
  operation_id?: string | null;
};

type AnyOptions = { queryKey: QueryKey };

/** Les éléments d'une réponse de liste, quelle que soit sa forme (tableau nu, page du contrat, page Spring). */
export function itemsOf(data: unknown): { items: unknown[]; complete: boolean } {
  if (Array.isArray(data)) return { items: data, complete: true };
  if (data && typeof data === 'object') {
    const page = data as {
      items?: unknown[];
      content?: unknown[];
      pages?: number;
      totalPages?: number;
      total?: number;
      totalElements?: number;
      last?: boolean;
    };
    const items = page.items ?? page.content ?? [];
    const pages = page.pages ?? page.totalPages;
    const total = page.total ?? page.totalElements;
    const complete =
      page.last === true ||
      (pages !== undefined ? pages <= 1 : total !== undefined ? total <= items.length : true);
    return { items, complete };
  }
  return { items: [], complete: true };
}

const text = (value: unknown): string | undefined =>
  typeof value === 'string' && value.trim() ? value.trim() : undefined;

/** Une source « liste » : l'objet est cherché par `id` dans la réponse. */
function fromList(
  options: AnyOptions,
  id: string,
  name: (item: Item) => string | undefined,
  href: (item: Item) => string | undefined,
): ReferenceSource {
  return {
    via: 'list',
    options: {
      ...(options as UseQueryOptions<unknown, Error, unknown, QueryKey>),
      select: (data: unknown): Resolution => {
        const { items, complete } = itemsOf(data);
        const item = items.find((candidate) => (candidate as Item | null)?.id === id) as Item | undefined;
        if (item) return { state: 'found', name: name(item), href: href(item) };
        return complete ? { state: 'missing' } : { state: 'unknown' };
      },
    },
  };
}

/** Une source « détail » : la réponse EST l'objet. */
function fromOne(
  options: AnyOptions,
  name: (item: Item) => string | undefined,
  href: (item: Item) => string | undefined,
): ReferenceSource {
  return {
    via: 'one',
    options: {
      ...(options as UseQueryOptions<unknown, Error, unknown, QueryKey>),
      select: (data: unknown): Resolution => {
        const item = data as Item | undefined;
        return item ? { state: 'found', name: name(item), href: href(item) } : { state: 'missing' };
      },
    },
  };
}

const byName = (item: Item) => text(item.name);

/** Lecture et adresse d'une ressource nommée qui a une liste et un détail au niveau du tenant. */
function tenantResource(
  list: (tenant: string) => AnyOptions,
  one: (tenant: string, id: string) => AnyOptions,
  href: (tenant: string, id: string) => string,
  name?: (item: Item) => string | undefined,
): Spec {
  const pick = name ?? byName;
  return {
    lists: (tenant, id) => [fromList(list(tenant), id, pick, () => href(tenant, id))],
    one: (tenant, id) => fromOne(one(tenant, id), pick, () => href(tenant, id)),
  };
}

const projectPath = (tenant: string, projectId: string) => `/${tenant}/projects/${enc(projectId)}`;

export const REFERENCE_SPECS: Record<ReferenceKind, Spec> = {
  project: tenantResource(projectsQuery, projectQuery, projectPath),

  job: {
    lists: (tenant, id, { projectId }) =>
      projectId
        ? [
            fromList(
              jobsQuery(tenant, projectId),
              id,
              byName,
              () => `${projectPath(tenant, projectId)}/jobs/${enc(id)}`,
            ),
          ]
        : [],
    one: (tenant, id, { projectId }) =>
      fromOne(jobQuery(tenant, id), byName, (job: Item) => {
        const project = projectId ?? job.project_id;
        return project ? `${projectPath(tenant, project)}/jobs/${enc(id)}` : undefined;
      }),
  },

  workflow: {
    // Même clé que la page 0 de la liste des workflows : si un écran l'a lue à 20 lignes, la page
    // est partielle et le détail prend le relais (`itemsOf`).
    lists: (tenant, id, { projectId }) =>
      projectId
        ? [
            fromList(
              workflowsQuery(tenant, projectId, 0, 200),
              id,
              byName,
              () => `${projectPath(tenant, projectId)}/workflows/${enc(id)}`,
            ),
          ]
        : [],
    one: (tenant, id, { projectId }) =>
      fromOne(workflowQuery(tenant, id), byName, (workflow: Item) => {
        const project = projectId ?? workflow.project_id;
        return project ? `${projectPath(tenant, project)}/workflows/${enc(id)}` : undefined;
      }),
  },

  // Un run de job : la liste des runs du job (une requête pour toutes les tentatives d'un même job).
  jobRun: {
    lists: (tenant, id, { jobId, projectId }) =>
      jobId
        ? [
            fromList(jobRunsQuery(tenant, jobId), id, byName, (run: Item) =>
              runPath(tenant, id, jobId, projectId ?? run.project_id ?? undefined),
            ),
          ]
        : [],
    one: (tenant, id, { jobId, projectId }) =>
      jobId
        ? fromOne(runQuery(tenant, jobId, id), byName, (run: Item) =>
            runPath(tenant, id, jobId, projectId ?? run.project_id ?? undefined),
          )
        : undefined,
  },

  workflowRun: {
    lists: (tenant, id, { workflowId, projectId }) =>
      workflowId
        ? [
            fromList(workflowRunsQuery(tenant, workflowId), id, byName, () =>
              projectId
                ? `${projectPath(tenant, projectId)}/workflows/${enc(workflowId)}/runs/${enc(id)}`
                : undefined,
            ),
          ]
        : [],
    one: (tenant, id, { workflowId, projectId }) =>
      workflowId
        ? fromOne(workflowRunQuery(tenant, workflowId, id), byName, () =>
            projectId
              ? `${projectPath(tenant, projectId)}/workflows/${enc(workflowId)}/runs/${enc(id)}`
              : undefined,
          )
        : undefined,
  },

  identity: tenantResource(identitiesQuery, identityQuery, (tenant, id) =>
    accessHref.token(tenant, 'agent', id),
  ),
  user: tenantResource(membersQuery, memberQuery, accessHref.member, (item) =>
    memberName(item as ContractMember),
  ),
  // `owner`, `principal_id`, `decided_by` : un utilisateur OU un jeton d'agent, le contrat ne dit pas lequel.
  principal: {
    lists: (tenant, id) => [
      fromList(
        membersQuery(tenant),
        id,
        (item) => memberName(item as ContractMember),
        () => accessHref.member(tenant, id),
      ),
      fromList(identitiesQuery(tenant), id, byName, () => accessHref.token(tenant, 'agent', id)),
    ],
  },
  group: tenantResource(groupsQuery, groupQuery, accessHref.group),
  role: tenantResource(rolesQuery, roleQuery, (tenant, id) => `/${tenant}/roles/${enc(id)}`),
  secret: tenantResource(secretsQuery, secretQuery, accessHref.secret),
  application: tenantResource(applicationsQuery, applicationQuery, (tenant, id) =>
    accessHref.token(tenant, 'api', id),
  ),
  identityProvider: tenantResource(
    identityProvidersQuery,
    identityProviderQuery,
    accessHref.identityProvider,
  ),

  infrastructure: tenantResource(infrastructuresQuery, infrastructureQuery, adminHref.infrastructure),
  instanceType: tenantResource(instanceTypesQuery, instanceTypeQuery, adminHref.instanceType),
  bucket: tenantResource(bucketsQuery, bucketQuery, (tenant, id) => `/${tenant}/buckets/${enc(id)}`),
  // ADR 0120 : un magasin géré (graphe, vecteurs, recherche).
  datastore: tenantResource(
    (tenant) => datastoresQuery(tenant, 0),
    datastoreQuery,
    (tenant, id) => `/${tenant}/datastores/${enc(id)}`,
  ),
  warehouse: tenantResource(
    (tenant) => warehousesQuery(tenant, 0),
    warehouseQuery,
    (tenant, id) => `/${tenant}/sql/${enc(id)}`,
  ),
  connection: {
    lists: (tenant, id, { projectId }) =>
      projectId
        ? [
            fromList(connectionsQuery(tenant, projectId), id, byName, () =>
              connectionHref.connection(tenant, projectId, id),
            ),
          ]
        : [],
    one: (tenant, id, { projectId }) =>
      projectId
        ? fromOne(connectionQuery(tenant, projectId, id), byName, () =>
            connectionHref.connection(tenant, projectId, id),
          )
        : undefined,
  },
  // ADR 0114, lot K2 : l'identité Kerberos d'un projet (désignée par `kerberos_identity_id` d'une connexion).
  kerberosIdentity: {
    lists: (tenant, id, { projectId }) =>
      projectId
        ? [
            fromList(kerberosIdentitiesQuery(tenant, projectId), id, byName, () =>
              identityHref.identity(tenant, projectId, id),
            ),
          ]
        : [],
    one: (tenant, id, { projectId }) =>
      projectId
        ? fromOne(kerberosIdentityQuery(tenant, projectId, id), byName, () =>
            identityHref.identity(tenant, projectId, id),
          )
        : undefined,
  },
  // ADR 0114, lot K2 : un realm du locataire (`realm_id` d'une identité) ; la liste est complète, sans détail.
  kerberosRealm: {
    lists: (tenant, id) => [fromList(realmsQuery(tenant), id, byName, () => `/${tenant}/kerberos`)],
  },
  endpoint: {
    lists: (tenant, id, { projectId }) =>
      projectId
        ? [
            fromList(endpointsQuery(tenant, projectId, 0), id, byName, () =>
              adminHref.endpoint(tenant, projectId, id),
            ),
          ]
        : [],
    one: (tenant, id, { projectId }) =>
      projectId
        ? fromOne(endpointQuery(tenant, projectId, id), byName, () =>
            adminHref.endpoint(tenant, projectId, id),
          )
        : undefined,
  },
  workspace: tenantResource((tenant) => workspacesQuery(tenant), workspaceQuery, adminHref.workspace),
  session: tenantResource(sessionsQuery, sessionQuery, sessionHref),
  stream: tenantResource(streamsQuery, streamQuery, adminHref.stream),
  bridge: {
    one: (tenant, id) => fromOne(bridgeQuery(tenant, id), byName, () => adminHref.bridge(tenant, id)),
  },
  device: {
    one: (tenant, id) => fromOne(deviceQuery(tenant, id), byName, () => adminHref.device(tenant, id)),
  },
  runtime: tenantResource(runtimesQuery, runtimeQuery, adminHref.runtime),
  runtimeVersion: {
    one: (tenant, id, { runtimeId }) =>
      runtimeId
        ? fromOne(runtimeVersionQuery(tenant, runtimeId, id), byName, () =>
            adminHref.runtimeVersion(tenant, runtimeId, id),
          )
        : undefined,
  },
  runtimeBuild: {
    one: (tenant, id, { runtimeId }) =>
      runtimeId
        ? fromOne(buildQuery(tenant, runtimeId, id), byName, () =>
            adminHref.runtimeBuild(tenant, runtimeId, id),
          )
        : undefined,
  },
  // Une règle de pare-feu n'a pas de nom : sa description en tient lieu.
  firewallRule: {
    one: (tenant, id) =>
      fromOne(
        firewallRuleQuery(tenant, id),
        (rule: Item) => text(rule.description),
        () => adminHref.firewallRule(tenant, id),
      ),
  },
  ticket: {
    one: (tenant, id) =>
      fromOne(
        ticketQuery(tenant, id),
        (ticket: Item) => text(ticket.title),
        () => adminHref.ticket(tenant, id),
      ),
  },
  graph: {
    one: (tenant, id) => fromOne(graphQuery(tenant, id), byName, () => `/${tenant}/editor/${enc(id)}`),
  },
  glossaryTerm: {
    one: (tenant, id) => fromOne(glossaryTermQuery(tenant, id), byName, () => glossaryHref.term(tenant, id)),
  },
  llmModel: tenantResource(llmModelsQuery, llmModelQuery, aiHref.model),
  llmProvider: tenantResource(llmProvidersQuery, llmProviderQuery, aiHref.provider),
  ragIndex: {
    lists: (tenant, id, { projectId }) =>
      projectId
        ? [
            fromList(ragIndexesQuery(tenant, projectId), id, byName, () =>
              aiHref.index(tenant, projectId, id),
            ),
          ]
        : [],
    one: (tenant, id, { projectId }) =>
      fromOne(ragIndexQuery(tenant, id), byName, (index: Item) => {
        const project = projectId ?? index.project_id;
        return project ? aiHref.index(tenant, project, id) : undefined;
      }),
  },
  agentPolicy: tenantResource(agentPoliciesQuery, agentPolicyQuery, aiHref.policy),
  // Une approbation n'a pas de nom : son résumé, sinon l'opération demandée.
  approval: {
    one: (tenant, id, { projectId }) =>
      fromOne(
        approvalQuery(tenant, id),
        (approval: Item) => text(approval.summary) ?? text(approval.operation_id),
        (approval: Item) => {
          const project = projectId ?? approval.project_id ?? undefined;
          return project ? aiHref.approval(tenant, project, id) : undefined;
        },
      ),
  },
  model: tenantResource((tenant) => modelsQuery(tenant, 0), modelQuery, modelHref),
  experiment: {
    lists: (tenant, id, { projectId }) =>
      projectId
        ? [
            fromList(experimentsQuery(tenant, projectId, 0), id, byName, () =>
              experimentHref(tenant, projectId, id),
            ),
          ]
        : [],
    one: (tenant, id, { projectId }) =>
      projectId
        ? fromOne(experimentQuery(tenant, projectId, id), byName, () => experimentHref(tenant, projectId, id))
        : undefined,
  },
  experimentRun: {
    lists: (tenant, id, { projectId, experimentId }) =>
      projectId && experimentId
        ? [
            fromList(
              experimentRunsQuery(tenant, projectId, experimentId),
              id,
              byName,
              () => `${experimentHref(tenant, projectId, experimentId)}/runs/${enc(id)}`,
            ),
          ]
        : [],
    one: (tenant, id, { projectId, experimentId }) =>
      projectId && experimentId
        ? fromOne(
            experimentRunQuery(tenant, projectId, experimentId, id),
            byName,
            () => `${experimentHref(tenant, projectId, experimentId)}/runs/${enc(id)}`,
          )
        : undefined,
  },
};

function runPath(tenant: string, runId: string, jobId: string, projectId: string | undefined): string {
  // `/$tenant/jobs/$jobId/runs/$runId` existe pour un run dont on ne connaît que le job.
  return projectId
    ? `${projectPath(tenant, projectId)}/jobs/${enc(jobId)}/runs/${enc(runId)}`
    : `/${tenant}/jobs/${enc(jobId)}/runs/${enc(runId)}`;
}

/** Les sources d'une référence, dans l'ordre où les interroger. */
export function referenceSources(
  kind: ReferenceKind,
  tenant: string,
  id: string,
  scope: ReferenceScope,
  prefer: 'list' | 'one',
): ReferenceSource[] {
  const spec = REFERENCE_SPECS[kind];
  const one = spec.one?.(tenant, id, scope);
  const lists = spec.lists?.(tenant, id, scope) ?? [];
  if (prefer === 'one' && one) return [one];
  return one ? [...lists, one] : lists;
}

/** Types de ressource du RBAC (`resource_type` des affectations, de l'audit, des tickets) qui ont une page. */
const RESOURCE_TYPES: Record<string, ReferenceKind> = {
  project: 'project',
  job: 'job',
  workflow: 'workflow',
  bucket: 'bucket',
  datawarehouse: 'warehouse',
  warehouse: 'warehouse',
  datastore: 'datastore',
  secret: 'secret',
  identity: 'identity',
  user: 'user',
  group: 'group',
  role: 'role',
  application: 'application',
  infrastructure: 'infrastructure',
  endpoint: 'endpoint',
  workspace: 'workspace',
  stream: 'stream',
  bridge: 'bridge',
  device: 'device',
  runtime: 'runtime',
  model: 'model',
  experiment: 'experiment',
  connection: 'connection',
  session: 'session',
  graph: 'graph',
};

export const referenceKindOf = (resourceType: string | null | undefined): ReferenceKind | undefined =>
  resourceType ? RESOURCE_TYPES[resourceType.toLowerCase()] : undefined;

const OPAQUE_ID =
  /^(?:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}|[0-9a-f]{16,}|[A-Za-z0-9]{20,})$/iu;

/**
 * Un identifiant opaque (UUID, empreinte hexadécimale, jeton de 20 caractères et plus) ne se lit
 * pas : on n'en montre que le début. Un identifiant lisible (`energie-demo`, `idn_agent_mcp`, un nom
 * hérité du legacy) reste entier.
 */
export const isOpaqueId = (id: string): boolean => OPAQUE_ID.test(id);

/** Repli d'une référence non résolue : 8 caractères d'un identifiant opaque, l'identifiant entier sinon. */
export const shortId = (id: string): string => (isOpaqueId(id) ? id.slice(0, 8) : id);
