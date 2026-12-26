// SPDX-License-Identifier: Apache-2.0
import { HttpResponse } from 'msw';

/**
 * ORDINARY member (e2e, mocks only: `sessionStorage['graal.mock.no-admin'] = '1'`): neither
 * `/tenant/admin` nor `/audit/read`. Serves the handlers which, like the backend, then refuse a
 * read or an action.
 */
export const withoutAdmin = () =>
  typeof sessionStorage !== 'undefined' && sessionStorage.getItem('graal.mock.no-admin') === '1';

/** The 403 of the real backend: its body and English text, which the console must never display. */
export const forbiddenFor = (actions: string) =>
  HttpResponse.json(
    { code: 'UNAUTHORIZED', message: `You need at one of the following action: ${actions}` },
    { status: 403, headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' } },
  );

/**
 * `sessionStorage['graal.mock.lake-read'] = 'refused'` (e2e, mocks only): a caller without the right to
 * read the table they query, in the SQL editor and in the previews.
 */
export const lakeReadRefused = () =>
  typeof sessionStorage !== 'undefined' && sessionStorage.getItem('graal.mock.lake-read') === 'refused';

/**
 * Project Reader (e2e, mocks only: `sessionStorage['graal.mock.project-reader'] = '1'`): reads the
 * project and changes nothing in it.
 */
export const projectReader = () =>
  typeof sessionStorage !== 'undefined' && sessionStorage.getItem('graal.mock.project-reader') === '1';
