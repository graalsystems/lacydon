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
 * References between resources (feedback from Vincent of 2026-11-04): wherever the console shows
 * the id of another object — the run-as identity of a job, the project of a session, the
 * secret of a connection —, it shows its NAME and a link to its page. This file says, for
 * each kind of reference, WHERE to read that name and WHERE the link leads; `use-reference.ts` does the
 * reading, `entity-ref.tsx` the rendering.
 *
 * Two ways of resolving, in this order:
 *   1. a LIST already served by the resource screen (`GET /identities`, `GET /buckets`…): a
 *      single request, cached, whatever the number of rows of a table — never an N+1;
 *   2. the DETAIL (`GET /…/{id}`) when there is no list, when the list is paginated and the
 *      object is not on the first page, or for a breadcrumb (`prefer: 'one'`), whose
 *      page already loads this same detail under the same cache key.
 * A COMPLETE list that does not contain the id says it is absent (deleted, another tenant):
 * no detail request, which would end in 404, and no link to an empty page.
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

/** The context of a reference whose address or read goes through a parent. */
export type ReferenceScope = {
  projectId?: string | undefined;
  jobId?: string | undefined;
  workflowId?: string | undefined;
  runtimeId?: string | undefined;
  experimentId?: string | undefined;
};

/** What a source knows about a reference. */
export type Resolution =
  | { state: 'found'; name: string | undefined; href: string | undefined }
  /** Absent from a complete list: deleted, or out of reach. Nothing else to ask. */
  | { state: 'missing' }
  /** Absent from a partial page: the next source (the detail) may find it. */
  | { state: 'unknown' };

export type ReferenceSource = {
  /** `list`: one request for all rows; `one`: the object's detail request. */
  via: 'list' | 'one';
  options: UseQueryOptions<unknown, Error, Resolution, QueryKey>;
};

type Spec = {
  /** Lists, in query order (a "principal" searches among users, then identities). */
  lists?: (tenant: string, id: string, scope: ReferenceScope) => ReferenceSource[];
  one?: (tenant: string, id: string, scope: ReferenceScope) => ReferenceSource | undefined;
};

const enc = encodeURIComponent;

/** What a source reads from an object: its id, what to name it with, what to build its address with. */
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

/** The items of a list response, whatever its shape (bare array, contract page, Spring page). */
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

/** A "list" source: the object is looked up by `id` in the response. */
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

/** A "detail" source: the response IS the object. */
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

/** Read and address of a named resource that has a list and a detail at tenant level. */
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
    // Same key as page 0 of the workflow list: if a screen read it with 20 rows, the page
    // is partial and the detail takes over (`itemsOf`).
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

  // A job run: the list of the job's runs (one request for all attempts of a same job).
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
  // `owner`, `principal_id`, `decided_by`: a user OR an agent token, the contract does not say which.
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
  // ADR 0120: a managed store (graph, vectors, search).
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
  // ADR 0114, lot K2: the Kerberos identity of a project (pointed to by a connection's `kerberos_identity_id`).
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
  // ADR 0114, lot K2: a realm of the tenant (`realm_id` of an identity); the list is complete, with no detail.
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
  // A firewall rule has no name: its description stands in for it.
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
  // An approval has no name: its summary, otherwise the requested operation.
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
  // `/$tenant/jobs/$jobId/runs/$runId` exists for a run of which only the job is known.
  return projectId
    ? `${projectPath(tenant, projectId)}/jobs/${enc(jobId)}/runs/${enc(runId)}`
    : `/${tenant}/jobs/${enc(jobId)}/runs/${enc(runId)}`;
}

/** The sources of a reference, in the order in which to query them. */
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

/** RBAC resource types (`resource_type` of assignments, audit, tickets) that have a page. */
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
 * An opaque id (UUID, hexadecimal digest, token of 20 characters or more) cannot be
 * read: only its beginning is shown. A readable id (`energie-demo`, `idn_agent_mcp`, a name
 * inherited from the legacy) stays whole.
 */
export const isOpaqueId = (id: string): boolean => OPAQUE_ID.test(id);

/** Fallback for an unresolved reference: 8 characters of an opaque id, the full id otherwise. */
export const shortId = (id: string): string => (isOpaqueId(id) ? id.slice(0, 8) : id);
