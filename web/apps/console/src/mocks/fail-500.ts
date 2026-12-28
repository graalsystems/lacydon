// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import { runtimeEnv } from '@/lib/env';

/**
 * Server failure on demand (e2e, mocks only): `sessionStorage['graal.mock.fail-500'] =
 * '/secrets'` makes every request whose path ends with that value answer **500**, with the
 * correlation reference that graal-api will set: `traceId` in the `Error` body AND the
 * `X-Request-Id` header. `sessionStorage['graal.mock.fail-500-trace'] = 'header'` removes the field from
 * the body
 * (the API from before the `traceId` field: only the header carries the reference).
 *
 * Without the key, the handler answers nothing and the request moves on to the following ones.
 */
export const MOCK_TRACE_ID = '4bf92f3577b34da6a3ce929d0e0e4736';

const read = (key: string) => (typeof sessionStorage === 'undefined' ? null : sessionStorage.getItem(key));

export function failHandlers() {
  const base = runtimeEnv().apiUrl.replace(/\/+$/, '');
  return [
    // 2026-11-06: `sessionStorage['graal.mock.fail-501'] = '/projects/prj_conso/endpoints'` disables ONE kind
    // (501 `feature_disabled`, the response of a disabled feature) — the overview of a project shows it in
    // its section, without breaking anything else (`e2e/project-overview.spec.ts`).
    http.all(`${base}/*`, ({ request }) => {
      const target = read('graal.mock.fail-501');
      if (!target || !new URL(request.url).pathname.endsWith(target)) return undefined;
      return HttpResponse.json(
        { code: 'feature_disabled', message: 'This feature is disabled on this installation' },
        { status: 501, headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' } },
      );
    }),
    // 2026-12-28: `sessionStorage['graal.mock.run-not-stopped'] = '1'`: the cluster of a run refuses to stop it (502).
    http.patch(`${base}/jobs/:jobId/runs/:runId`, ({ params }) => {
      if (!read('graal.mock.run-not-stopped')) return undefined;
      return HttpResponse.json(
        {
          code: 'RUN_NOT_STOPPED',
          message: `The run ${String(params['runId'])} was not stopped (http_403): its program may still be running. Try again later; if its cluster no longer exists, delete the run`,
        },
        { status: 502, headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' } },
      );
    }),
    http.all(`${base}/*`, ({ request }) => {
      const target = read('graal.mock.fail-500');
      if (!target || !new URL(request.url).pathname.endsWith(target)) return undefined;
      const headerOnly = read('graal.mock.fail-500-trace') === 'header';
      return HttpResponse.json(
        {
          code: 'INTERNAL_ERROR',
          message: 'Internal server error',
          ...(headerOnly ? {} : { traceId: MOCK_TRACE_ID }),
        },
        {
          status: 500,
          headers: {
            'Content-Type': 'application/vnd.graal.systems.v1.error+json',
            'X-Request-Id': MOCK_TRACE_ID,
          },
        },
      );
    }),
  ];
}
