// SPDX-License-Identifier: Apache-2.0
import { ApiError, apiRequest } from '@graal/api';

/**
 * `GET /audit/actions` (`findAuditActions`, R2.4 du 2026-09-30) — le journal d'audit des ACTIONS,
 * humaines et d'agents, écrit par `graal-api` lui-même : une ligne par écriture de l'API et par
 * refus du RBAC. Appel typé local, strictement sur `packages/api/contract/merged.yaml` (même
 * décision que `src/api/contract.ts` : la console n'importe pas le client orval, gitignoré).
 *
 * Pagination par curseur, comme les journaux d'un run : le curseur de la page suivante voyage en
 * en-tête `X-Cursor`, absent sur la dernière page.
 */
/** ADR 0121 : `SCIM` = l'annuaire du locataire, par son serveur SCIM (jeton SCIM, aucun JWT). */
export const AUDIT_PRINCIPAL_TYPES = ['USER', 'CLIENT', 'DEVICE', 'SCIM'] as const;
export type AuditPrincipalType = (typeof AUDIT_PRINCIPAL_TYPES)[number];
export const AUDIT_RESULTS = ['ALLOWED', 'DENIED'] as const;
export type AuditResult = (typeof AUDIT_RESULTS)[number];
/**
 * F8.10 (2026-10-10) : qui a agi, déduit du jeton VÉRIFIÉ — humain, agent (jeton client), appareil ; depuis l'ADR
 * 0121, `SCIM` = l'annuaire du locataire (Entra) écrivant par son serveur SCIM.
 */
export const AUDIT_ACTORS = ['HUMAN', 'AGENT', 'DEVICE', 'SCIM'] as const;
export type AuditActor = (typeof AUDIT_ACTORS)[number];
/** F8.10 : les lectures authentifiées (GET, HEAD) sont journalisées aussi ; tout le reste est une écriture. */
export const AUDIT_KINDS = ['READ', 'WRITE'] as const;
export type AuditKind = (typeof AUDIT_KINDS)[number];

/** Schéma `AuditAction` du contrat. Aucun corps de requête, aucun secret, aucun jeton. */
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
};

/** Les filtres SERVEUR de l'opération (tous facultatifs). */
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

/** Retire les filtres vides : l'URL ne porte que ce qui filtre vraiment. */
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
 * L'acteur d'une ligne : `actor` du backend (F8.10, déduit du jeton vérifié) ; à défaut (ligne écrite
 * avant le 2026-10-10), le type de principal — `CLIENT` = tout jeton machine (agent MCP, Application,
 * identité), `DEVICE` = un appareil signé, `SCIM` = l’annuaire du locataire, `USER` = un humain.
 */
export function actorOf(action: ContractAuditAction): AuditActor {
  if (action.actor) return action.actor;
  if (action.principal_type === 'CLIENT') return 'AGENT';
  if (action.principal_type === 'DEVICE') return 'DEVICE';
  if (action.principal_type === 'SCIM') return 'SCIM';
  return 'HUMAN';
}

/** Une lecture (GET, HEAD) ou une écriture : `kind` du backend, à défaut la méthode. */
export function kindOf(action: ContractAuditAction): AuditKind {
  if (action.kind) return action.kind;
  const method = (action.method ?? '').toUpperCase();
  return method === 'GET' || method === 'HEAD' ? 'READ' : 'WRITE';
}

/** Un humain agit par la console ; tout autre jeton (agent MCP, Application, identité) est une machine. */
export const isAgentAction = (action: ContractAuditAction): boolean => actorOf(action) === 'AGENT';

// --- export (F8.10) ------------------------------------------------------------------

export const EXPORT_FORMATS = ['csv', 'json'] as const;
export type ExportFormat = (typeof EXPORT_FORMATS)[number];

/** Les filtres de l'export : ceux de la liste, sans curseur ni taille, et le format. */
export function exportParams(filters: AuditActionFilters, format: ExportFormat): Record<string, string> {
  const params: Record<string, string> = {};
  for (const [key, value] of Object.entries(filters)) {
    if (typeof value === 'string' && value.trim() !== '') params[key] = value.trim();
  }
  params['format'] = format;
  return params;
}

/**
 * Nom du fichier : `filename*=` (RFC 5987) puis `filename=` de `Content-Disposition` — c'est le
 * backend qui le choisit (`audit-<tenant>-<date>.csv|json`). Le chemin éventuel est retiré (un
 * nom de fichier n'est jamais un chemin), et à défaut on en compose un.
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
 * `GET /audit/actions/export` (`exportAuditActions`, F8.10) : toutes les lignes qui passent les
 * filtres, en pièce jointe CSV ou JSON. L'appel passe par le mutator (jeton, `X-Tenant`) et rend le
 * corps entier en `Blob` — jamais un `window.open` : l'URL porterait le jeton, ou ne l'enverrait pas.
 *
 * En `responseType: 'blob'`, le mutator rend AUSSI le corps d'une erreur en `Blob` : il est relu ici,
 * pour qu'un 403 ou un 501 garde son `code` (et soit classé comme tel, pas comme une panne).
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

/** Début de la période, en ISO-8601, pour un choix « dernières 24 h / 7 j / 30 j ». */
export const PERIODS = ['24h', '7d', '30d', 'all'] as const;
export type AuditPeriod = (typeof PERIODS)[number];
const PERIOD_HOURS: Record<Exclude<AuditPeriod, 'all'>, number> = { '24h': 24, '7d': 24 * 7, '30d': 24 * 30 };

export function periodStart(period: AuditPeriod, now: Date): string | undefined {
  if (period === 'all') return undefined;
  return new Date(now.getTime() - PERIOD_HOURS[period] * 3_600_000).toISOString();
}

/**
 * Ce que la barre de filtres tient (`audit-actions-filters.tsx`). La période est convertie en
 * instant au moment où on la CHOISIT (`from`), pas à chaque rendu : sinon la clé de requête
 * changerait à chaque seconde.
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
