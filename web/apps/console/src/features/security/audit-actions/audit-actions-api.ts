// SPDX-License-Identifier: Apache-2.0
import { ApiError, apiRequest } from '@graal/api';

/**
 * `GET /audit/actions` (`findAuditActions`, R2.4 of 2026-09-30) — the audit log of ACTIONS,
 * human and agent, written by `graal-api` itself: one row per API write and per
 * RBAC refusal. Local typed call, strictly on `packages/api/contract/merged.yaml` (same
 * decision as `src/api/contract.ts`: the console does not import the orval client, gitignored).
 *
 * Cursor pagination, like the logs of a run: the cursor of the next page travels in the
 * `X-Cursor` header, absent on the last page.
 */
/** ADR 0121: `SCIM` = the tenant directory, through its SCIM server (SCIM token, no JWT). */
export const AUDIT_PRINCIPAL_TYPES = ['USER', 'CLIENT', 'DEVICE', 'SCIM'] as const;
export type AuditPrincipalType = (typeof AUDIT_PRINCIPAL_TYPES)[number];
export const AUDIT_RESULTS = ['ALLOWED', 'DENIED'] as const;
export type AuditResult = (typeof AUDIT_RESULTS)[number];
/**
 * F8.10 (2026-10-10): who acted, derived from the VERIFIED token — human, agent (client token),
 * device; since ADR 0121, `SCIM` = the tenant directory (Entra) writing through its SCIM server.
 */
export const AUDIT_ACTORS = ['HUMAN', 'AGENT', 'DEVICE', 'SCIM'] as const;
export type AuditActor = (typeof AUDIT_ACTORS)[number];
/** F8.10: authenticated reads (GET, HEAD) are logged too; everything else is a write. */
export const AUDIT_KINDS = ['READ', 'WRITE'] as const;
export type AuditKind = (typeof AUDIT_KINDS)[number];

/** `AuditAction` schema of the contract. No request body, no secret, no token. */
export type ContractAuditAction = {
  id?: string;
  tenant_id?: string;
  created?: string;
  principal_type?: AuditPrincipalType;
  principal_id?: string;
  principal_name?: string;
  azp?: string;
  project_id?: string;
  resource_type?: string;
  resource_id?: string;
  action?: string;
  operation_id?: string;
  method?: string;
  path?: string;
  result?: AuditResult;
  http_status?: number;
  request_id?: string;
  ip?: string;
  actor?: AuditActor;
  kind?: AuditKind;
  /** The caller's own reference; on `/query/create`, the engine's id of the query. */
  external_ref?: string;
};

/** The SERVER-side filters of the operation (all optional). */
export type AuditActionFilters = {
  from?: string;
  to?: string;
  principal_type?: AuditPrincipalType;
  principal_id?: string;
  project_id?: string;
  action?: string;
  result?: AuditResult;
  actor?: AuditActor;
  kind?: AuditKind;
};

export const AUDIT_PAGE_SIZE = 50;

export type AuditActionPage = { items: ContractAuditAction[]; cursor: string | undefined };

/** Drops empty filters: the URL carries only what really filters. */
export function auditParams(
  filters: AuditActionFilters,
  cursor: string | undefined,
  limit = AUDIT_PAGE_SIZE,
): Record<string, string | number> {
  const params: Record<string, string | number> = { limit };
  for (const [key, value] of Object.entries(filters)) {
    if (typeof value === 'string' && value.trim() !== '') params[key] = value.trim();
  }
  if (cursor) params['cursor'] = cursor;
  return params;
}

export async function findAuditActions(
  filters: AuditActionFilters,
  cursor: string | undefined,
  signal?: AbortSignal,
): Promise<AuditActionPage> {
  const { data, response } = await apiRequest<ContractAuditAction[]>({
    url: '/audit/actions',
    method: 'GET',
    params: auditParams(filters, cursor),
    resource: 'auditaction',
    signal,
  });
  return { items: data ?? [], cursor: response.headers.get('X-Cursor') ?? undefined };
}

/**
 * The actor of a row: the backend's `actor` (F8.10, derived from the verified token); failing that (row
 * written before 2026-10-10), the principal type — `CLIENT` = any machine token (MCP agent,
 * Application, identity), `DEVICE` = a signed device, `SCIM` = the tenant directory, `USER` = a human.
 */
export function actorOf(action: ContractAuditAction): AuditActor {
  if (action.actor) return action.actor;
  if (action.principal_type === 'CLIENT') return 'AGENT';
  if (action.principal_type === 'DEVICE') return 'DEVICE';
  if (action.principal_type === 'SCIM') return 'SCIM';
  return 'HUMAN';
}

/** A read (GET, HEAD) or a write: the backend's `kind`, failing that the method. */
export function kindOf(action: ContractAuditAction): AuditKind {
  if (action.kind) return action.kind;
  const method = (action.method ?? '').toUpperCase();
  return method === 'GET' || method === 'HEAD' ? 'READ' : 'WRITE';
}

/** A human acts through the console; any other token (MCP agent, Application, identity) is a machine. */
export const isAgentAction = (action: ContractAuditAction): boolean => actorOf(action) === 'AGENT';

// --- export (F8.10) ------------------------------------------------------------------

export const EXPORT_FORMATS = ['csv', 'json'] as const;
export type ExportFormat = (typeof EXPORT_FORMATS)[number];

/** The export filters: those of the list, without cursor or size, plus the format. */
export function exportParams(filters: AuditActionFilters, format: ExportFormat): Record<string, string> {
  const params: Record<string, string> = {};
  for (const [key, value] of Object.entries(filters)) {
    if (typeof value === 'string' && value.trim() !== '') params[key] = value.trim();
  }
  params['format'] = format;
  return params;
}

/**
 * File name: `filename*=` (RFC 5987) then `filename=` of `Content-Disposition` — the backend
 * chooses it (`audit-<tenant>-<date>.csv|json`). Any path is removed (a file name is never
 * a path), and failing that one is composed.
 */
export function filenameFromDisposition(header: string | null, fallback: string): string {
  if (!header) return fallback;
  const extended = /filename\*\s*=\s*(?:UTF-8|utf-8)?''([^;]+)/u.exec(header)?.[1];
  let name: string | undefined;
  if (extended) {
    try {
      name = decodeURIComponent(extended.trim());
    } catch {
      name = undefined;
    }
  }
  name ??= /filename\s*=\s*"([^"]*)"/u.exec(header)?.[1] ?? /filename\s*=\s*([^;]+)/u.exec(header)?.[1];
  const base = name?.trim().split(/[\\/]/u).pop()?.trim();
  return base ? base : fallback;
}

/**
 * `GET /audit/actions/export` (`exportAuditActions`, F8.10): all the rows that pass the
 * filters, as a CSV or JSON attachment. The call goes through the mutator (token, `X-Tenant`) and returns
 * the whole body as a `Blob` — never a `window.open`: the URL would carry the token, or not send it.
 *
 * With `responseType: 'blob'`, the mutator ALSO returns the body of an error as a `Blob`: it is re-read
 * here, so that a 403 or a 501 keeps its `code` (and is classified as such, not as an outage).
 */
export async function exportAuditActions(
  filters: AuditActionFilters,
  format: ExportFormat,
  now: Date = new Date(),
): Promise<{ blob: Blob; filename: string }> {
  try {
    const { data, response } = await apiRequest<Blob>({
      url: '/audit/actions/export',
      method: 'GET',
      params: exportParams(filters, format),
      headers: { Accept: format === 'csv' ? 'text/csv' : 'application/json' },
      responseType: 'blob',
    });
    const fallback = `audit-${now.toISOString().slice(0, 10)}.${format}`;
    return {
      blob: data,
      filename: filenameFromDisposition(response.headers.get('Content-Disposition'), fallback),
    };
  } catch (error) {
    throw await rereadBlobError(error);
  }
}

async function rereadBlobError(error: unknown): Promise<unknown> {
  if (!(error instanceof ApiError) || !(error.body instanceof Blob)) return error;
  const text = await error.body.text();
  let body: unknown = text;
  try {
    body = text ? (JSON.parse(text) as unknown) : undefined;
  } catch {
    body = text;
  }
  return new ApiError(error.status, body, error.message, error.retryAfterSeconds);
}

/** Start of the period, in ISO-8601, for a "last 24 h / 7 d / 30 d" choice. */
export const PERIODS = ['24h', '7d', '30d', 'all'] as const;
export type AuditPeriod = (typeof PERIODS)[number];
const PERIOD_HOURS: Record<Exclude<AuditPeriod, 'all'>, number> = { '24h': 24, '7d': 24 * 7, '30d': 24 * 30 };

export function periodStart(period: AuditPeriod, now: Date): string | undefined {
  if (period === 'all') return undefined;
  return new Date(now.getTime() - PERIOD_HOURS[period] * 3_600_000).toISOString();
}

/**
 * What the filter bar holds (`audit-actions-filters.tsx`). The period is converted to an
 * instant at the time it is CHOSEN (`from`), not at each render: otherwise the query key
 * would change every second.
 */
export type AuditFilterValues = {
  period: AuditPeriod;
  from: string | undefined;
  actor: AuditActor | 'all';
  kind: AuditKind | 'all';
  result: AuditResult | 'all';
  action: string;
  project: string;
  principal: string;
};

export const EMPTY_FILTERS: AuditFilterValues = {
  period: 'all',
  from: undefined,
  actor: 'all',
  kind: 'all',
  result: 'all',
  action: '',
  project: '',
  principal: '',
};

export function toServerFilters(values: AuditFilterValues): AuditActionFilters {
  return {
    ...(values.from ? { from: values.from } : {}),
    ...(values.actor === 'all' ? {} : { actor: values.actor }),
    ...(values.kind === 'all' ? {} : { kind: values.kind }),
    ...(values.result === 'all' ? {} : { result: values.result }),
    ...(values.action.trim() ? { action: values.action.trim() } : {}),
    ...(values.project.trim() ? { project_id: values.project.trim() } : {}),
    ...(values.principal.trim() ? { principal_id: values.principal.trim() } : {}),
  };
}
