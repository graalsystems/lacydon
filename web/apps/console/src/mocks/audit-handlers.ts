// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import { runtimeEnv } from '@/lib/env';
import type { ContractAuditAction } from '@/features/security/audit-actions/audit-actions-api';
import { NOW } from '@/features/design-lab/fixtures';
import { auditDb } from './audit-db';
import { forbiddenFor, sansAdmin } from './sans-admin';

/**
 * `GET /audit/actions` (`findAuditActions`, R2.4) : filtres serveur, pagination par curseur en
 * en-tête `X-Cursor` (absent sur la dernière page), 400 `WRONG_TYPE_PARAMETER` sur un curseur ou
 * une taille illisible — comme `AuditActionHandler`. Le curseur du mock est l'identifiant de la
 * dernière ligne rendue ; celui du backend est opaque (base64), la console ne le lit jamais.
 */
const MEDIA = (resource: string) => ({ 'Content-Type': `application/vnd.graal.systems.v1.${resource}+json` });
const route = (path: string) => `${runtimeEnv().apiUrl.replace(/\/+$/u, '')}${path}`;
const tenantOf = (request: Request) => request.headers.get('X-Tenant');
const wrongType = (name: string, value: string) =>
  HttpResponse.json(
    {
      code: 'WRONG_TYPE_PARAMETER',
      message: `Parameter ${name} is expected to be valid, got value: ${value}`,
    },
    { status: 400, headers: MEDIA('error') },
  );

const FILTERS = [
  'principal_type',
  'principal_id',
  'project_id',
  'action',
  'result',
  'actor',
  'kind',
] as const;
const ENUMS: Partial<Record<(typeof FILTERS)[number], readonly string[]>> = {
  actor: ['HUMAN', 'AGENT', 'DEVICE', 'SCIM'],
  kind: ['READ', 'WRITE'],
};

/** Les filtres communs à la liste et à l'export ; une valeur d'énumération inconnue est un 400. */
function filtered(url: URL): ContractAuditAction[] | Response {
  const from = url.searchParams.get('from');
  const to = url.searchParams.get('to');
  let rows = auditDb.actions();
  for (const name of FILTERS) {
    const value = url.searchParams.get(name);
    if (!value) continue;
    if (ENUMS[name] && !ENUMS[name].includes(value.toUpperCase())) return wrongType(name, value);
    rows = rows.filter((row) => String(row[name] ?? '').toUpperCase() === value.toUpperCase());
  }
  if (from) rows = rows.filter((row) => (row.created ?? '') >= new Date(from).toISOString());
  if (to) rows = rows.filter((row) => (row.created ?? '') < new Date(to).toISOString());
  return rows;
}

const CSV_COLUMNS = [
  'id',
  'created',
  'actor',
  'kind',
  'principal_type',
  'principal_id',
  'principal_name',
  'azp',
  'project_id',
  'resource_type',
  'resource_id',
  'action',
  'operation_id',
  'method',
  'path',
  'result',
  'http_status',
  'request_id',
  'ip',
] as const;

/** RFC 4180, et une cellule qui commence par =, +, -, @ préfixée d'une apostrophe (comme le backend). */
function csvCell(value: unknown): string {
  let text = value === undefined || value === null ? '' : String(value);
  if (/^[=+\-@]/u.test(text)) text = `'${text}`;
  return /[",\r\n]/u.test(text) ? `"${text.replaceAll('"', '""')}"` : text;
}

export function auditHandlers() {
  return [
    http.get(route('/audit/actions'), ({ request }) => {
      const url = new URL(request.url);
      const limitParam = url.searchParams.get('limit');
      const limit = limitParam === null ? 50 : Number(limitParam);
      if (!Number.isInteger(limit) || limit < 1 || limit > 200) return wrongType('limit', limitParam ?? '');
      const result = filtered(url);
      if (result instanceof Response) return result;
      let rows = result;

      // Le curseur est une POSITION dans le journal, indépendante des filtres (comme au backend) :
      // la page suivante commence strictement après la ligne qu'il désigne.
      const cursor = url.searchParams.get('cursor');
      if (cursor) {
        const all = auditDb.actions();
        const position = all.findIndex((row) => row.id === cursor);
        if (position < 0) return wrongType('cursor', cursor);
        const after = new Set(all.slice(position + 1).map((row) => row.id));
        rows = rows.filter((row) => after.has(row.id));
      }
      const page = rows.slice(0, limit);
      const next = limit < rows.length ? page[page.length - 1]?.id : undefined;
      return HttpResponse.json(page, {
        headers: { ...MEDIA('auditaction'), ...(next ? { 'X-Cursor': next } : {}) },
      });
    }),

    /**
     * `GET /audit/actions/export` (`exportAuditActions`, F8.10) : mêmes filtres, sans curseur ni
     * taille, en pièce jointe — `format=csv` (ou `Accept: text/csv`) ou un tableau JSON.
     * `/tenant/admin` ou `/audit/read` exigé : le membre ordinaire des e2e reçoit 403.
     */
    http.get(route('/audit/actions/export'), ({ request }) => {
      if (sansAdmin()) return forbiddenFor('/audit/read');
      const url = new URL(request.url);
      const format =
        url.searchParams.get('format') ??
        ((request.headers.get('Accept') ?? '').includes('text/csv') ? 'csv' : 'json');
      if (format !== 'csv' && format !== 'json') return wrongType('format', format);
      const rows = filtered(url);
      if (rows instanceof Response) return rows;
      const filename = `audit-${tenantOf(request) ?? 'tenant'}-${NOW.toISOString().slice(0, 10)}.${format}`;
      const disposition = { 'Content-Disposition': `attachment; filename="${filename}"` };
      if (format === 'json')
        return HttpResponse.json(rows, { headers: { 'Content-Type': 'application/json', ...disposition } });
      const lines = [
        CSV_COLUMNS.join(','),
        ...rows.map((row) => CSV_COLUMNS.map((column) => csvCell(row[column])).join(',')),
      ];
      return new HttpResponse(`${lines.join('\r\n')}\r\n`, {
        headers: { 'Content-Type': 'text/csv;charset=UTF-8', ...disposition },
      });
    }),
  ];
}
