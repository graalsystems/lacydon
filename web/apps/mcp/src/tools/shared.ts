// SPDX-License-Identifier: Apache-2.0
import { ApiError, toPage, type SpringPage } from '@graal/api';
import { z } from 'zod';
import { MEDIA } from '../api/media.ts';
import { PreconditionError } from '../api/errors.ts';
import type { ContractOperation, NotifyResult, ToolContext } from './types.ts';

/**
 * Building blocks common to the tools: list normalization, validated input schemas, compact
 * projections, resolution of defaults (instance type, identity, infrastructure) and shape of the
 * result of a write.
 */

/** Some operations return an array, others a Spring page: we normalize both. */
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
 * Identifier of a contract resource (UUID, `job_8f2c`, `prj_conso`…). It goes into a URL
 * path: we refuse anything that could change its shape (`/`, `?`, `#`, `..`, spaces).
 */
export const id = (what: string) =>
  z
    .string()
    .min(1)
    .max(128)
    .regex(/^[A-Za-z0-9][A-Za-z0-9._:-]*$/, `${what}: letters, digits, '.', '_', ':' or '-' only`)
    .describe(what);

/** Name of a catalog layer, database or table (path segment). */
export const catalogName = (what: string) =>
  z
    .string()
    .min(1)
    .max(128)
    .regex(/^[A-Za-z0-9_][A-Za-z0-9_.-]*$/, `${what}: letters, digits, '_', '.' or '-' only`)
    .describe(what);

/** Path in a bucket: absolute, without a `..` segment, without control characters. */
export const bucketPath = (what: string) =>
  z
    .string()
    .min(1)
    .max(1024)
    .refine((value) => value.startsWith('/'), `${what} must start with '/'`)
    .refine((value) => !value.split('/').includes('..'), `${what} must not contain '..'`)
    // eslint-disable-next-line no-control-regex -- this is precisely what we reject
    .refine((value) => !/[\u0000-\u001f]/.test(value), `${what} must not contain control characters`)
    .describe(what);

/** ISO 8601 date (date only or date-time). */
export const isoDate = (what: string) =>
  z
    .string()
    .regex(/^\d{4}-\d{2}-\d{2}([T ][0-9:.]+(Z|[+-]\d{2}:?\d{2})?)?$/, `${what}: ISO 8601 expected`)
    .describe(what);

/** `from` / `to` window of a usage, cost or audit query (parameters omitted if absent). */
export function period(args: { from?: string | undefined; to?: string | undefined }) {
  return { ...(args.from ? { from: args.from } : {}), ...(args.to ? { to: args.to } : {}) };
}

/**
 * Scope of a `GET /costs` or `GET /usages`: `for` names the DIMENSION (`tenant`, `project`, `job`…)
 * and the identifier goes in the parameter of the same name — `for=project&project=<id>`
 * (`CostHandler.findCosts`, `UsageHandler.findUsages`). Sending `for=<id>` returned a 400
 * `WRONG_TYPE_PARAMETER` (fixed on 2026-10-10). Without a project: the default dimension, the tenant.
 */
export function projectScope(projectId: string | undefined): Record<string, string> {
  return projectId ? { for: 'project', project: projectId } : {};
}

/** Contract pagination (`page` starting at 0, bounded `size`). */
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

/** Paginated envelope returned by the list tools. */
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

/** Keeps the named fields of an object (compact output), omitting the absent ones. */
export function pick(value: unknown, keys: readonly string[]): Loose {
  if (!value || typeof value !== 'object') return {};
  const source = value as Loose;
  const out: Loose = {};
  for (const key of keys) {
    if (source[key] !== undefined && source[key] !== null) out[key] = source[key];
  }
  return out;
}

/** Keeps the last `limit` elements (logs, events) and says whether it is truncated. */
export function tail<T>(list: T[], limit: number): { entries: T[]; truncated: boolean } {
  return list.length > limit
    ? { entries: list.slice(-limit), truncated: true }
    : { entries: list, truncated: false };
}

/** Most recent first, by `created` (ISO 8601 UTC: string comparison is correct). */
export function newestFirst<T extends { created?: unknown }>(list: T[]): T[] {
  return [...list].sort((a, b) => String(b.created ?? '').localeCompare(String(a.created ?? '')));
}

/** The two operations every write calls to notify (declared for `contract.test.ts`). */
export const NOTIFY_OPERATIONS: ContractOperation[] = [
  {
    method: 'GET',
    path: '/projects/{projectId}',
    operationId: 'findProjectById',
    when: 'notification recipient: the project owner',
  },
  { method: 'POST', path: '/notifications', operationId: 'sendNotification', when: '"Agent" notification' },
];

/** The three fields carried by the result of every write (rule 3: the action does not depend on them). */
export function notification(notified: NotifyResult) {
  return {
    notified: notified.delivered,
    notified_users: notified.recipients,
    ...(notified.reason ? { notification_error: notified.reason } : {}),
  };
}

/**
 * Instance type: the one requested, otherwise that of the configuration, otherwise the smallest the
 * platform knows (`GET /instance-types`, reference data seeded by Liquibase).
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
      `No instance type is known to this installation: cannot create ${what}.`,
      'The instance type reference data comes from the Liquibase seed (graal context). Otherwise, set GRAAL_MCP_INSTANCE_TYPE.',
    );
  }
  return smallest.id;
}

/**
 * Identity of a job: the one requested, otherwise that of the configuration, otherwise the first of the tenant
 * that the caller can see (`GET /identities`), otherwise — CLIENT caller — its own.
 *
 * This last resort (2026-12-18): an agent token is an identity of the tenant, and `graal-api`
 * lets an identity set itself on a job without `/identity/use` (`IdentityUse`). But
 * `GET /identities` filters on `/identity/read|use|edit`: the agent does not see itself there, the list comes
 * back empty, and `create_job` refused with "no identity" while the caller was one (first
 * hook-up of Tranibor's `compute` connector to production). An Application is not an
 * identity: the backend then refuses with `IDENTITY_NOT_USABLE`, an explicit refusal. A user
 * token has no client principal: without a visible identity, the refusal remains the one from here.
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
    `Tenant "${context.tenant.tenant}" has no identity: a job requires one (identity_id).`,
    'Create an identity in the console (or POST /identities), or set GRAAL_MCP_IDENTITY_ID.',
  );
}

/**
 * Infrastructure of a run or a workspace: the one requested, otherwise that of the
 * configuration, otherwise the first the platform exposes (`GET /infrastructures` — workstream
 * 12 delivered a **global** one, empty `tenant_id`, hence visible to all tenants).
 *
 * Without it, `graal-api` answers 500 "Need at least an infrastructure or a device": it is the
 * failure that the act 7 rehearsals hit three times out of three on 2026-09-25.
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
      `No infrastructure is exposed to "${context.tenant.tenant}": a run requires one.`,
      'Declare an infrastructure (console, or POST /infrastructures), or set GRAAL_MCP_INFRASTRUCTURE_ID.',
    );
  }
  return first.id;
}

/** Decoding of a downloaded file: UTF-8 text if it is one, base64 otherwise; bounded. */
export function fileContent(bytes: Uint8Array, maxBytes: number) {
  const truncated = bytes.length > maxBytes;
  const slice = truncated ? bytes.subarray(0, maxBytes) : bytes;
  const text = new TextDecoder('utf-8', { fatal: false }).decode(slice);
  // A NUL byte or a high rate of replacement characters: it is binary.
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
 * A contract 403 keeps its body, but the generic hint ("RBAC per project") leads the agent astray
 * when the missing permission is at the TENANT level: the tool names here the required role.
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
 * A contract 404 keeps its body (and its `code`), but the agent does not always know where to get
 * the right identifier from: the tool names the tool that gives it. A backend `hint` takes precedence.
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
