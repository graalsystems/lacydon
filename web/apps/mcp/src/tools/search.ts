// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';
import { MEDIA } from '../api/media.ts';
import { defineTool } from './types.ts';
import { items, pick } from './shared.ts';

/**
 * `search` (ADR 0043, which amends ADR 0026): the tenant's global search, through `GET /search`.
 *
 * The tool comes back because the conditions of ADR 0026 are met **on the graal-api side**: each
 * result is reread under the read permission of its type and removed if refused; the types are
 * eight (project, job, workflow, infrastructure, endpoint, catalog, database, table) and never a
 * secret, an identity or a user; the search reads the source tables, without a separate index.
 *
 * An agent limited to a project (`GRAAL_MCP_PROJECT_ID`) does not receive what belongs to ANOTHER
 * project: it is a reading comfort, the boundary remaining the backend's RBAC.
 */

export const SEARCH_TYPES = [
  'project',
  'job',
  'workflow',
  'infrastructure',
  'endpoint',
  'catalog',
  'database',
  'table',
] as const;

type SearchResult = { type?: unknown; result?: Record<string, unknown> };

export const search = defineTool({
  name: 'search',
  title: 'Search the tenant',
  description:
    'Full-text search over the names and descriptions of the projects, jobs, workflows, infrastructures, ' +
    'serving endpoints and catalog objects (catalogs, databases, tables) of the tenant. Prefix matching, all ' +
    'words required, case-insensitive; a substring of a name also matches. Returns at most 50 results, most ' +
    'relevant first, and ONLY those the caller can read (filtered by graal-api). Never returns secrets, ' +
    'identities or users. Each result gives its `type`, `id`, `name` and the ids needed to open it ' +
    '(`project_id` for a job, a workflow or an endpoint; `layer_id` and `database_id` for the catalog).',
  readOnly: true,
  inputShape: {
    query: z.string().trim().min(1).max(200).describe('The words to look for, e.g. "ventes 2026".'),
    types: z
      .array(z.enum(SEARCH_TYPES))
      .min(1)
      .optional()
      .describe('Keep only these result types (filtered after the search).'),
  },
  operations: [{ method: 'GET', path: '/search', operationId: 'search' }],
  async run(context, args) {
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: '/search',
      query: { q: args.query },
      accept: MEDIA.result,
    });
    const wanted = args.types ? new Set<string>(args.types) : undefined;
    const projectId = context.tenant.projectId;
    const results = items<SearchResult>(data)
      .items.filter((entry) => typeof entry?.type === 'string')
      .filter((entry) => !wanted || wanted.has(entry.type as string))
      .filter((entry) => {
        if (!projectId) return true;
        const result = entry.result ?? {};
        if (entry.type === 'project') return result['id'] === projectId;
        const owner = result['project_id'];
        return owner === undefined || owner === projectId;
      })
      .map((entry) => ({
        type: entry.type,
        ...pick(entry.result ?? {}, [
          'id',
          'name',
          'description',
          'project_id',
          'layer_id',
          'database_id',
          'updated',
        ]),
      }));
    return { query: args.query, count: results.length, results };
  },
});

export const searchReadTools = [search];
