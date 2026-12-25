// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import { runtimeEnv } from '@/lib/env';

/**
 * `GET /modules` (ADR 0130). The mocked platform has no add-on module; a test of a console built with
 * one puts what the server lists in `localStorage['graal.mock.modules']` (JSON array of
 * `{ id, features }`).
 */
function listed(): { id: string; features: string[] }[] {
  const value = globalThis.localStorage?.getItem('graal.mock.modules');
  return value ? (JSON.parse(value) as { id: string; features: string[] }[]) : [];
}

export function moduleHandlers() {
  return [
    http.get(`${runtimeEnv().apiUrl.replace(/\/+$/u, '')}/modules`, () =>
      HttpResponse.json(
        {
          extension_api: 1,
          modules: listed().map(({ id, features }) => ({ id, name: id, version: '0.0.0', features })),
        },
        { headers: { 'Content-Type': 'application/vnd.graal.systems.v1.modules+json' } },
      ),
    ),
  ];
}
