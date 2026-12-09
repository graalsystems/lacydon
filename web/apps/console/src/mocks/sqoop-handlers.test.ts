// SPDX-License-Identifier: Apache-2.0
import { getResponse } from 'msw';
import { beforeEach, describe, expect, it } from 'vitest';
import { jobDefaults, NO_CHOICE, toJobPayload } from '@/features/jobs/job-types';
import { resetDb } from './db';
import { handlers, MOCK_PROJECT_ID } from './handlers';
import { resetL07Db } from './l07-db';

/**
 * Sqoop clé en main (ADR 0071) : ce que le mock répond à l'assistant, avec les corps du VRAI
 * `toJobPayload` — les connexions relationnelles du projet, puis les refus de `JobManager#checkOptions`.
 */
const ORIGIN = 'http://localhost:3000';
const request = (path: string, init: RequestInit = {}) =>
  new Request(`${ORIGIN}/api/v1${path}`, {
    ...init,
    headers: { 'X-Tenant': 'energie-demo', Accept: 'application/*+json', ...init.headers },
  });
const createSqoop = (values: Record<string, unknown>) =>
  getResponse(
    handlers(),
    request(`/projects/${MOCK_PROJECT_ID}/jobs`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/vnd.graal.systems.v1.job+json' },
      body: JSON.stringify(
        toJobPayload(MOCK_PROJECT_ID, { ...jobDefaults('apachesqoop'), name: 'import-conso', ...values }),
      ),
    }),
  );

describe('mocks — job Sqoop sur une connexion du projet', () => {
  beforeEach(() => {
    resetDb();
    resetL07Db();
  });

  it('le projet expose au moins une connexion relationnelle (le sélecteur de l’assistant)', async () => {
    const response = await getResponse(handlers(), request(`/projects/${MOCK_PROJECT_ID}/connections`));
    const connections = (await response!.json()) as { id: string; type: string }[];
    expect(connections.filter((item) => item.type === 'postgresql').map((item) => item.id)).toContain(
      'cnx_pg_conso',
    );
  });

  it('connexion + --connect ou password_env : 400 INVALID_DEFINITION', async () => {
    for (const values of [
      { connectionId: 'cnx_pg_conso', command: 'import --connect jdbc:postgresql://pg/conso --table conso' },
      { connectionId: 'cnx_pg_conso', command: 'import --username lecteur --table conso' },
      { connectionId: 'cnx_pg_conso', command: 'import --table conso', passwordEnv: 'PG_PASSWORD' },
    ]) {
      const response = await createSqoop(values);
      expect(response?.status, JSON.stringify(values)).toBe(400);
      expect(((await response!.json()) as { code: string }).code).toBe('INVALID_DEFINITION');
    }
  });

  it('ni connexion ni --connect : 400 MISSING_PARAMETER', async () => {
    const response = await createSqoop({ connectionId: NO_CHOICE, command: 'import --table conso' });
    expect(response?.status).toBe(400);
    expect(((await response!.json()) as { code: string }).code).toBe('MISSING_PARAMETER');
  });

  it('une définition valide (connexion OU ancienne syntaxe) passe la liste blanche : créée (type prouvé, #180)', async () => {
    for (const values of [
      {
        name: 'import-conso-connexion',
        connectionId: 'cnx_pg_conso',
        command: 'import --table conso --target-dir s3a://bkt/sqoop/conso',
      },
      {
        name: 'import-conso-connect',
        connectionId: NO_CHOICE,
        command: 'import --connect jdbc:postgresql://pg/conso --table conso',
        passwordEnv: 'PG_PASSWORD',
      },
    ]) {
      const response = await createSqoop(values);
      expect(response?.status, JSON.stringify(values)).toBe(201);
      expect(((await response!.json()) as { id?: string }).id).toBeTruthy();
    }
  });
});
