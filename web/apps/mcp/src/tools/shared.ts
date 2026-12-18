// SPDX-License-Identifier: Apache-2.0
import { ApiError, toPage, type SpringPage } from '@graal/api';
import { z } from 'zod';
import { MEDIA } from '../api/media.ts';
import { PreconditionError } from '../api/errors.ts';
import type { ContractOperation, NotifyResult, ToolContext } from './types.ts';

/**
 * Briques communes aux outils : normalisation des listes, schémas d'entrée validés, projections
 * compactes, résolution des défauts (type d'instance, identité, infrastructure) et forme du
 * résultat d'une écriture.
 */

/** Certaines opérations rendent un tableau, d'autres une page Spring : on normalise les deux. */
export function items<T>(payload: unknown): {
  items: T[];
  total: number;
  page: number;
  size: number;
  pages: number;
} {
  if (Array.isArray(payload)) {
    return { items: payload as T[], total: payload.length, page: 0, size: payload.length, pages: 1 };
  }
  if (payload && typeof payload === 'object' && 'content' in payload) {
    return toPage(payload as SpringPage<T>);
  }
  return { items: [], total: 0, page: 0, size: 0, pages: 1 };
}

/**
 * Identifiant d'une ressource du contrat (UUID, `job_8f2c`, `prj_conso`…). Il part dans un chemin
 * d'URL : on refuse tout ce qui pourrait en changer la forme (`/`, `?`, `#`, `..`, espaces).
 */
export const id = (what: string) =>
  z
    .string()
    .min(1)
    .max(128)
    .regex(/^[A-Za-z0-9][A-Za-z0-9._:-]*$/, `${what}: letters, digits, '.', '_', ':' or '-' only`)
    .describe(what);

/** Nom d'une couche, d'une base ou d'une table du catalogue (segment de chemin). */
export const catalogName = (what: string) =>
  z
    .string()
    .min(1)
    .max(128)
    .regex(/^[A-Za-z0-9_][A-Za-z0-9_.-]*$/, `${what}: letters, digits, '_', '.' or '-' only`)
    .describe(what);

/** Chemin dans un bucket : absolu, sans segment `..`, sans caractère de contrôle. */
export const bucketPath = (what: string) =>
  z
    .string()
    .min(1)
    .max(1024)
    .refine((value) => value.startsWith('/'), `${what} must start with '/'`)
    .refine((value) => !value.split('/').includes('..'), `${what} must not contain '..'`)
    // eslint-disable-next-line no-control-regex -- c'est précisément ce qu'on refuse
    .refine((value) => !/[\u0000-\u001f]/.test(value), `${what} must not contain control characters`)
    .describe(what);

/** Date ISO 8601 (date seule ou date-heure). */
export const isoDate = (what: string) =>
  z
    .string()
    .regex(/^\d{4}-\d{2}-\d{2}([T ][0-9:.]+(Z|[+-]\d{2}:?\d{2})?)?$/, `${what}: ISO 8601 expected`)
    .describe(what);

/** Fenêtre `from` / `to` d'une requête d'usage, de coût ou d'audit (paramètres omis s'ils sont absents). */
export function period(args: { from?: string | undefined; to?: string | undefined }) {
  return { ...(args.from ? { from: args.from } : {}), ...(args.to ? { to: args.to } : {}) };
}

/**
 * Portée d'un `GET /costs` ou `GET /usages` : `for` nomme la DIMENSION (`tenant`, `project`, `job`…)
 * et l'identifiant part dans le paramètre du même nom — `for=project&project=<id>`
 * (`CostHandler.findCosts`, `UsageHandler.findUsages`). Envoyer `for=<id>` rendait un 400
 * `WRONG_TYPE_PARAMETER` (corrigé le 2026-10-10). Sans projet : la dimension par défaut, le locataire.
 */
export function projectScope(projectId: string | undefined): Record<string, string> {
  return projectId ? { for: 'project', project: projectId } : {};
}

/** Pagination du contrat (`page` à partir de 0, `size` bornée). */
export const pageShape = {
  page: z.number().int().min(0).optional().describe('Page number, starting at 0.'),
  size: z.number().int().min(1).max(200).optional().describe('Page size (1-200).'),
};

export function pageQuery(args: { page?: number | undefined; size?: number | undefined }) {
  return {
    ...(args.page === undefined ? {} : { page: args.page }),
    ...(args.size === undefined ? {} : { size: args.size }),
  };
}

/** Enveloppe paginée rendue par les outils de liste. */
export function paged<T>(page: ReturnType<typeof items<unknown>>, key: string, map: (item: T) => unknown) {
  return {
    total: page.total,
    page: page.page,
    size: page.size,
    pages: page.pages,
    [key]: (page.items as T[]).map(map),
  };
}

type Loose = Record<string, unknown>;

/** Garde les champs nommés d'un objet (sortie compacte), en omettant ceux qui sont absents. */
export function pick(value: unknown, keys: readonly string[]): Loose {
  if (!value || typeof value !== 'object') return {};
  const source = value as Loose;
  const out: Loose = {};
  for (const key of keys) {
    if (source[key] !== undefined && source[key] !== null) out[key] = source[key];
  }
  return out;
}

/** Garde les `limit` derniers éléments (journaux, événements) et dit si c'est tronqué. */
export function tail<T>(list: T[], limit: number): { entries: T[]; truncated: boolean } {
  return list.length > limit
    ? { entries: list.slice(-limit), truncated: true }
    : { entries: list, truncated: false };
}

/** Le plus récent d'abord, par `created` (ISO 8601 UTC : la comparaison de chaînes est juste). */
export function newestFirst<T extends { created?: unknown }>(list: T[]): T[] {
  return [...list].sort((a, b) => String(b.created ?? '').localeCompare(String(a.created ?? '')));
}

/** Les deux opérations que toute écriture appelle pour notifier (déclarées pour `contract.test.ts`). */
export const NOTIFY_OPERATIONS: ContractOperation[] = [
  {
    method: 'GET',
    path: '/projects/{projectId}',
    operationId: 'findProjectById',
    when: 'destinataire de la notification : le propriétaire du projet',
  },
  { method: 'POST', path: '/notifications', operationId: 'sendNotification', when: 'notification « Agent »' },
];

/** Les trois champs que porte le résultat de toute écriture (règle 3 : l'action ne dépend pas d'eux). */
export function notification(notified: NotifyResult) {
  return {
    notified: notified.delivered,
    notified_users: notified.recipients,
    ...(notified.reason ? { notification_error: notified.reason } : {}),
  };
}

/**
 * Type d'instance : celui demandé, sinon celui de la configuration, sinon le plus petit que la
 * plateforme connaît (`GET /instance-types`, référentiel seedé par Liquibase).
 */
export async function resolveInstanceType(
  context: ToolContext,
  requested: string | undefined,
  what = 'un job',
): Promise<string> {
  const chosen = requested ?? context.tenant.instanceType;
  if (chosen) return chosen;
  const { data } = await context.api.call<unknown>({
    method: 'GET',
    path: '/instance-types',
    accept: MEDIA.instanceType,
  });
  const types = (Array.isArray(data) ? data : []) as Array<{ id?: string; cpus?: number; memory?: string }>;
  const smallest = [...types]
    .filter((type) => typeof type.id === 'string')
    .sort((a, b) => (a.cpus ?? 0) - (b.cpus ?? 0) || String(a.memory).localeCompare(String(b.memory)))[0];
  if (!smallest?.id) {
    throw new PreconditionError(
      `Aucun type d'instance n'est connu de cette installation : impossible de créer ${what}.`,
      'Le référentiel des types d’instance vient du seed Liquibase (contexte graal). Sinon, renseigner GRAAL_MCP_INSTANCE_TYPE.',
    );
  }
  return smallest.id;
}

/**
 * Identité d'un job : celle demandée, sinon celle de la configuration, sinon la première du tenant
 * que l'appelant peut voir (`GET /identities`), sinon — appelant CLIENT — la sienne propre.
 *
 * Ce dernier recours (2026-12-18) : un jeton d'agent est une identité du tenant, et `graal-api`
 * laisse une identité se poser elle-même sur un job sans `/identity/use` (`IdentityUse`). Mais
 * `GET /identities` filtre sur `/identity/read|use|edit` : l'agent ne s'y voit pas, la liste revient
 * vide, et `create_job` refusait « aucune identité » alors que l'appelant en était une (premier
 * branchement du connecteur `compute` de Tranibor sur la prod). Une Application n'est pas une
 * identité : le backend refuse alors en `IDENTITY_NOT_USABLE`, un refus nommé. Un jeton
 * d'utilisateur n'a pas de principal client : sans identité visible, le refus reste celui d'ici.
 */
export async function resolveIdentity(context: ToolContext, requested: string | undefined): Promise<string> {
  const chosen = requested ?? context.tenant.identityId;
  if (chosen) return chosen;
  const { data } = await context.api.call<unknown>({
    method: 'GET',
    path: '/identities',
    accept: MEDIA.identity,
  });
  const identities = (Array.isArray(data) ? data : []) as Array<{ id?: string }>;
  const first = identities.find((identity) => typeof identity.id === 'string');
  if (first?.id) return first.id;
  const self = await context.api.principal();
  if (self) return self;
  throw new PreconditionError(
    `Le tenant « ${context.tenant.tenant} » n'a aucune identité : un job en exige une (identity_id).`,
    'Créer une identité dans la console (ou POST /identities), ou renseigner GRAAL_MCP_IDENTITY_ID.',
  );
}

/**
 * Infrastructure d'un run ou d'un espace de travail : celle demandée, sinon celle de la
 * configuration, sinon la première que la plateforme expose (`GET /infrastructures` — le chantier
 * 12 en a livré une **globale**, `tenant_id` vide, donc visible par tous les locataires).
 *
 * Sans elle, `graal-api` répond 500 « Need at least an infrastructure or a device » : c'est la
 * panne que les répétitions de l'acte 7 ont rencontrée trois fois sur trois le 2026-09-25.
 */
export async function resolveInfrastructure(
  context: ToolContext,
  requested: string | undefined,
): Promise<string> {
  const chosen = requested ?? context.tenant.infrastructureId;
  if (chosen) return chosen;
  const { data } = await context.api.call<unknown>({
    method: 'GET',
    path: '/infrastructures',
    accept: MEDIA.infrastructure,
  });
  const infrastructures = (Array.isArray(data) ? data : []) as Array<{ id?: string; name?: string }>;
  const first = infrastructures.find((infrastructure) => typeof infrastructure.id === 'string');
  if (!first?.id) {
    throw new PreconditionError(
      `Aucune infrastructure n'est exposée à « ${context.tenant.tenant} » : un run en exige une.`,
      'Déclarer une infrastructure (console, ou POST /infrastructures), ou renseigner GRAAL_MCP_INFRASTRUCTURE_ID.',
    );
  }
  return first.id;
}

/** Décodage d'un fichier téléchargé : texte UTF-8 s'il en est un, base64 sinon ; borné. */
export function fileContent(bytes: Uint8Array, maxBytes: number) {
  const truncated = bytes.length > maxBytes;
  const slice = truncated ? bytes.subarray(0, maxBytes) : bytes;
  const text = new TextDecoder('utf-8', { fatal: false }).decode(slice);
  // Un octet NUL ou un taux de caractères de remplacement élevé : c'est du binaire.
  const binary = slice.includes(0) || (text.match(/�/g)?.length ?? 0) > slice.length / 100;
  return {
    size_bytes: bytes.length,
    returned_bytes: slice.length,
    truncated,
    encoding: binary ? ('base64' as const) : ('utf-8' as const),
    content: binary ? Buffer.from(slice).toString('base64') : text,
  };
}

/**
 * Un 403 du contrat garde son corps, mais le hint générique (« RBAC par projet ») égare l'agent
 * quand le droit manquant est au niveau du LOCATAIRE : l'outil nomme ici le rôle exigé.
 */
export async function withForbiddenHint<T>(call: Promise<T>, hint: string): Promise<T> {
  try {
    return await call;
  } catch (error) {
    if (error instanceof ApiError && error.status === 403) {
      const body = typeof error.body === 'object' && error.body !== null ? error.body : {};
      throw new ApiError(403, { ...body, hint }, error.message);
    }
    throw error;
  }
}

/**
 * Un 404 du contrat garde son corps (et son `code`), mais l'agent ne sait pas toujours d'où tirer
 * le bon identifiant : l'outil lui nomme l'outil qui le donne. Un `hint` du backend l'emporte.
 */
export async function withNotFoundHint<T>(call: Promise<T>, hint: string): Promise<T> {
  try {
    return await call;
  } catch (error) {
    if (error instanceof ApiError && error.status === 404) {
      const body = (typeof error.body === 'object' && error.body !== null ? error.body : {}) as {
        hint?: unknown;
      };
      throw new ApiError(404, { ...body, hint: body.hint ?? hint }, error.message);
    }
    throw error;
  }
}
