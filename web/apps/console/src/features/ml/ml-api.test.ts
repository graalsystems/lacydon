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
 * Local typed calls of the ML area ("TODO generated client"): contract paths, and the headers that
 * decide the backend route — exact `Content-Type` on a creation (`contentType(<vnd>)`),
 * `application/json-patch+json` on an edit, `application/octet-stream` for binary.
 */
describe('ML area — requests', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('experiments: under the project, paginated, ids encoded', async () => {
    stubFetch([{ match: /experiments/u, body: { content: [], number: 0, size: 20, total: 0, pages: 1 } }]);
    const page = await listExperiments('prj conso', { page: 1, size: 20 });
    expect(String(calls()[0]?.[0])).toMatch(/\/projects\/prj%20conso\/experiments\?page=1&size=20$/u);
    expect(page).toEqual({ items: [], total: 0, page: 0, size: 20, pages: 1 });
  });

  it('runs: `page`/`size` sent (the backend reads them, the contract does not declare them)', async () => {
    stubFetch([{ match: /runs/u, body: [] }]);
    await listExperimentRuns('prj_conso', 'exp_1', { page: 0, size: 100 });
    expect(String(calls()[0]?.[0])).toMatch(
      /\/projects\/prj_conso\/experiments\/exp_1\/runs\?page=0&size=100$/u,
    );
  });

  it('create an experiment: exact Content-Type experiment+json; edit: JSON Patch', async () => {
    stubFetch([{ match: /experiments/u, status: 201, body: { id: 'exp_2' } }]);
    await createExperiment('prj_conso', { name: 'x' });
    expect(calls()[0]?.[1]?.method).toBe('POST');
    expect(header(calls()[0], 'Content-Type')).toBe(vnd('experiment'));
    await patchExperiment('prj_conso', 'exp_2', [{ op: 'replace', path: '/name', value: 'y' }]);
    expect(calls()[1]?.[1]?.method).toBe('PATCH');
    expect(header(calls()[1], 'Content-Type')).toBe('application/json-patch+json');
  });

  it('parameters of a run: the right path', async () => {
    stubFetch([{ match: /params/u, body: [{ key: 'max_depth', value: '3' }] }]);
    expect(await getRunParams('prj_conso', 'exp_1', 'run_gbr')).toEqual([{ key: 'max_depth', value: '3' }]);
    expect(String(calls()[0]?.[0])).toMatch(/\/experiments\/exp_1\/runs\/run_gbr\/params$/u);
  });

  it('models: at tenant level; creating a version = modelversion+json JSON (not the backend multipart)', async () => {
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

  it('stage of a version: JSON Patch PATCH on the version', async () => {
    stubFetch([{ match: /versions\/mv_1$/u, body: { id: 'mv_1' } }]);
    await patchModelVersion('mdl_1', 'mv_1', [{ op: 'replace', path: '/metadata/stage', value: 'Staging' }]);
    expect(calls()[0]?.[1]?.method).toBe('PATCH');
    expect(header(calls()[0], 'Content-Type')).toBe('application/json-patch+json');
    expect(JSON.parse(String(calls()[0]?.[1]?.body))).toEqual([
      { op: 'replace', path: '/metadata/stage', value: 'Staging' },
    ]);
  });

  it('artifact: metadata as JSON, binary with `Accept: application/octet-stream`', async () => {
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
