// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';
import { MEDIA } from '../api/media.ts';
import { defineTool } from './types.ts';
import { items, pick } from './shared.ts';

/**
 * `search` (ADR 0043, qui amende l'ADR 0026) : la recherche globale du locataire, par `GET /search`.
 *
 * L'outil revient parce que les conditions de l'ADR 0026 sont remplies **côté graal-api** : chaque
 * résultat est relu sous le droit de lecture de son type et retiré s'il est refusé ; les types sont
 * huit (projet, job, workflow, infrastructure, endpoint, catalogue, base, table) et jamais un
 * secret, une identité ni un utilisateur ; la recherche lit les tables sources, sans index séparé.
 *
 * Un agent limité à un projet (`GRAAL_MCP_PROJECT_ID`) ne reçoit pas ce qui appartient à un AUTRE
 * projet : c'est un confort de lecture, la frontière restant le RBAC du backend.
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
