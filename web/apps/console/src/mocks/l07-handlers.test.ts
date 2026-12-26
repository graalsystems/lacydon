// SPDX-License-Identifier: Apache-2.0
import { getResponse } from 'msw';
import { beforeEach, describe, expect, it } from 'vitest';
import { accessDb, resetAccessDb } from './access-db';
import { resetDb } from './db';
import { resetL07Db } from './l07-db';
import { l07Handlers } from './l07-handlers';

/**
 * Like the backend (`ConnectionSecrets`): the platform opens the secret of a connection as base64, a
 * value written as typed is refused when the connection is tested or inspected.
 */
const BASE = 'http://localhost:3000/api/v1/projects/prj_conso/connections';
const call = async (path: string) => {
  const response = await getResponse(
    l07Handlers(),
    new Request(`${BASE}${path}`, { method: 'POST', headers: { 'X-Tenant': 'energie-demo' } }),
  );
  if (!response) throw new Error(`no handler for ${path}`);
  return { status: response.status, body: (await response.json()) as Record<string, unknown> };
};

beforeEach(() => {
  resetDb();
  resetAccessDb();
  resetL07Db();
});

describe('mock: the secret of a connection', () => {
  it.each(['test', 'inspect'])('%s: refused when its value is not base64, never quoted', async (action) => {
    expect((await call(`/cnx_pg_conso/${action}`)).status).toBe(200);
    const secret = accessDb.secret('pg-conso-reader') as { data: string };
    secret.data = 'S3cret-pass';
    const refused = await call(`/cnx_pg_conso/${action}`);
    expect(refused).toMatchObject({ status: 400, body: { code: 'CONNECTION_SECRET' } });
    expect(JSON.stringify(refused.body)).not.toContain('S3cret-pass');
  });
});
