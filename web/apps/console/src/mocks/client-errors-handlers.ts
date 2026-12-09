// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import { runtimeEnv } from '@/lib/env';

/**
 * `POST /client-errors` (`reportClientError`) : en mocks, les rapports de la console
 * (`lib/client-errors.ts`) s'arrêtent ici — rien ne sort du navigateur. Mêmes refus que graal-api
 * pour un corps hors contrat (400 `CLIENT_ERROR_INVALID`) ; sinon 202 sans corps. Les rapports
 * reçus restent lisibles dans `receivedClientErrors()` (tests).
 */
const FIELDS = new Set(['kind', 'message', 'stack', 'route', 'userAgent', 'traceId', 'release']);
const KINDS = new Set(['render', 'query', 'mutation', 'other']);
const received: Record<string, unknown>[] = [];

const route = (path: string) => `${runtimeEnv().apiUrl.replace(/\/+$/u, '')}${path}`;

export function receivedClientErrors(): readonly Record<string, unknown>[] {
  return received;
}

export function resetClientErrors(): void {
  received.length = 0;
}

function invalid(message: string) {
  return HttpResponse.json(
    { code: 'CLIENT_ERROR_INVALID', message },
    { status: 400, headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' } },
  );
}

export function clientErrorsHandlers() {
  return [
    http.post(route('/client-errors'), async ({ request }) => {
      const body: unknown = await request.json().catch(() => undefined);
      if (typeof body !== 'object' || body === null || Array.isArray(body)) {
        return invalid('body must be a JSON object');
      }
      const entries = Object.entries(body as Record<string, unknown>);
      const unknown = entries.find(([key]) => !FIELDS.has(key));
      if (unknown) return invalid(`unknown field ${unknown[0]}`);
      if (entries.some(([, value]) => value !== null && typeof value !== 'string')) {
        return invalid('fields must be strings');
      }
      const report = body as Record<string, string | null>;
      if (!report['kind'] || !KINDS.has(report['kind'])) {
        return invalid('kind must be one of render, query, mutation, other');
      }
      if (!report['message']?.trim()) return invalid('message is mandatory');
      received.push(report);
      return new HttpResponse(null, { status: 202 });
    }),
  ];
}
