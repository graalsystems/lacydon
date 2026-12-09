// SPDX-License-Identifier: Apache-2.0
import { afterEach, describe, expect, it, vi } from 'vitest';
import { stubFetch } from '@/test/render';
import {
  createExperiment,
  getRunParams,
  listExperimentRuns,
  listExperiments,
  patchExperiment,
} from './experiments/experiment-api';
import {
  createModelVersion,
  downloadModelVersion,
  getModelVersionMetadata,
  listModels,
  patchModelVersion,
} from './models/model-api';

type Call = [RequestInfo | URL, RequestInit | undefined];
const calls = () => (fetch as unknown as { mock: { calls: Call[] } }).mock.calls;
const header = (call: Call | undefined, name: string) => new Headers(call?.[1]?.headers).get(name);
const vnd = (resource: string) => `application/vnd.graal.systems.v1.${resource}+json`;

/**
 * Appels typés locaux de l'aire ML (« TODO client généré ») : chemins du contrat, et les en-têtes qui
 * décident de la route backend — `Content-Type` exact sur une création (`contentType(<vnd>)`),
 * `application/json-patch+json` sur une édition, `application/octet-stream` pour le binaire.
 */
describe('aire ML — requêtes', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('expériences : sous le projet, paginées, identifiants encodés', async () => {
    stubFetch([{ match: /experiments/u, body: { content: [], number: 0, size: 20, total: 0, pages: 1 } }]);
    const page = await listExperiments('prj conso', { page: 1, size: 20 });
    expect(String(calls()[0]?.[0])).toMatch(/\/projects\/prj%20conso\/experiments\?page=1&size=20$/u);
    expect(page).toEqual({ items: [], total: 0, page: 0, size: 20, pages: 1 });
  });

  it('runs : `page`/`size` envoyés (le backend les lit, le contrat ne les déclare pas)', async () => {
    stubFetch([{ match: /runs/u, body: [] }]);
    await listExperimentRuns('prj_conso', 'exp_1', { page: 0, size: 100 });
    expect(String(calls()[0]?.[0])).toMatch(
      /\/projects\/prj_conso\/experiments\/exp_1\/runs\?page=0&size=100$/u,
    );
  });

  it('créer une expérience : Content-Type experiment+json exact ; éditer : JSON Patch', async () => {
    stubFetch([{ match: /experiments/u, status: 201, body: { id: 'exp_2' } }]);
    await createExperiment('prj_conso', { name: 'x' });
    expect(calls()[0]?.[1]?.method).toBe('POST');
    expect(header(calls()[0], 'Content-Type')).toBe(vnd('experiment'));
    await patchExperiment('prj_conso', 'exp_2', [{ op: 'replace', path: '/name', value: 'y' }]);
    expect(calls()[1]?.[1]?.method).toBe('PATCH');
    expect(header(calls()[1], 'Content-Type')).toBe('application/json-patch+json');
  });

  it('paramètres d’un run : le bon chemin', async () => {
    stubFetch([{ match: /params/u, body: [{ key: 'max_depth', value: '3' }] }]);
    expect(await getRunParams('prj_conso', 'exp_1', 'run_gbr')).toEqual([{ key: 'max_depth', value: '3' }]);
    expect(String(calls()[0]?.[0])).toMatch(/\/experiments\/exp_1\/runs\/run_gbr\/params$/u);
  });

  it('modèles : au niveau du tenant ; créer une version = JSON modelversion+json (pas le multipart du backend)', async () => {
    stubFetch([
      { match: /\/models\?/u, body: { content: [], number: 0, size: 20, total: 0, pages: 1 } },
      { match: /\/versions$/u, status: 201, body: { id: 'mv_3' } },
    ]);
    await listModels({ page: 0, size: 20 });
    expect(String(calls()[0]?.[0])).toMatch(/\/api\/v1\/models\?page=0&size=20$/u);
    await createModelVersion('mdl_1', { name: '3', metadata: { stage: 'None' } });
    expect(String(calls()[1]?.[0])).toMatch(/\/models\/mdl_1\/versions$/u);
    expect(header(calls()[1], 'Content-Type')).toBe(vnd('modelversion'));
  });

  it('étape d’une version : PATCH JSON Patch sur la version', async () => {
    stubFetch([{ match: /versions\/mv_1$/u, body: { id: 'mv_1' } }]);
    await patchModelVersion('mdl_1', 'mv_1', [{ op: 'replace', path: '/metadata/stage', value: 'Staging' }]);
    expect(calls()[0]?.[1]?.method).toBe('PATCH');
    expect(header(calls()[0], 'Content-Type')).toBe('application/json-patch+json');
    expect(JSON.parse(String(calls()[0]?.[1]?.body))).toEqual([
      { op: 'replace', path: '/metadata/stage', value: 'Staging' },
    ]);
  });

  it('artefact : métadonnées en JSON, binaire en `Accept: application/octet-stream`', async () => {
    stubFetch([
      { match: /\/metadata$/u, body: { filename: 'model.pkl', size: 18432 } },
      { match: /versions\/mv_2$/u, body: 'PKL', contentType: 'application/octet-stream' },
    ]);
    expect(await getModelVersionMetadata('mdl_1', 'mv_2')).toEqual({ filename: 'model.pkl', size: 18432 });
    expect(header(calls()[0], 'Accept')).toBe('application/*+json');
    const blob = await downloadModelVersion('mdl_1', 'mv_2');
    expect(blob).toBeInstanceOf(Blob);
    expect(header(calls()[1], 'Accept')).toBe('application/octet-stream');
  });
});
