// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import { runtimeEnv } from '@/lib/env';
import { db } from './db';
import { mlDb, type MockExperiment, type MockModel } from './ml-db';

/**
 * MSW handlers of the **ML** area: experiments (runs, metrics, parameters) and model registry
 * (models, versions, stages). Paths, statuses and media types of the contract, validated against
 * `merged.yaml` by `handlers.contract.test.ts`.
 *
 * The mock serves the CONTRACT, including where the backend has no router: `PATCH /models/{id}`,
 * `POST /models/{id}/versions` and `PATCH …/versions/{id}` answer here, and 404 on the real
 * backend (`RestApiConfig.java`, path `/models` — review DM-08, workstream C14). The table
 * screen → operation → backend state is in `web/apps/console/CLAUDE.md` (ML area).
 *
 * Creations answer 201 like the other creations of the backend (`ServerResponse.created`);
 * deletions 202 without body.
 */
const MEDIA = (resource: string) => ({ 'Content-Type': `application/vnd.graal.systems.v1.${resource}+json` });
const route = (path: string) => `${runtimeEnv().apiUrl.replace(/\/+$/u, '')}${path}`;
const notFound = (code: string, message: string) =>
  HttpResponse.json({ code, message }, { status: 404, headers: MEDIA('error') });
const badRequest = (code: string, reason: string) =>
  HttpResponse.json({ code, message: 'Bad request', reason }, { status: 400, headers: MEDIA('error') });
const accepted = () => new HttpResponse(null, { status: 202 });

const hasMedia = (request: Request, resource: string) =>
  (request.headers.get('Content-Type') ?? '').includes(`vnd.graal.systems.v1.${resource}+json`);

type Operations = { op: string; path: string; value?: unknown }[];
type Params = Record<string, string | readonly string[] | undefined>;

function pageOf(request: Request): { number: number; size: number } {
  const url = new URL(request.url);
  const number = Number(url.searchParams.get('page') ?? 0);
  const size = Number(url.searchParams.get('size') ?? 20);
  return {
    number: Number.isFinite(number) && number >= 0 ? number : 0,
    size: Number.isFinite(size) && size > 0 ? size : 20,
  };
}

/** A name is required when creating an experiment, a model or a version. */
async function namedInput(request: Request): Promise<Record<string, unknown> | Response> {
  const input = (await request.json()) as Record<string, unknown>;
  if (typeof input['name'] !== 'string' || input['name'].trim() === '')
    return badRequest('MISSING_PARAMETER', 'name is required.');
  return input;
}

export function mlHandlers() {
  const projectOf = (params: Params) => String(params['projectId']);
  const experimentOf = (params: Params): MockExperiment | undefined =>
    mlDb.experiment(projectOf(params), String(params['experimentId']));
  const modelOf = (params: Params): MockModel | undefined => mlDb.model(String(params['modelId']));
  const experimentNotFound = () => notFound('EXPERIMENT_NOT_FOUND', 'Unknown experiment.');
  const modelNotFound = () => notFound('MODEL_NOT_FOUND', 'Unknown model.');

  return [
    // --- experiments -----------------------------------------------------------
    http.get(route('/projects/:projectId/experiments'), ({ params, request }) => {
      if (!db.project(projectOf(params))) return notFound('PROJECT_NOT_FOUND', 'Unknown project.');
      const { number, size } = pageOf(request);
      return HttpResponse.json(mlDb.experiments(projectOf(params), number, size), {
        headers: MEDIA('experiment'),
      });
    }),

    http.post(route('/projects/:projectId/experiments'), async ({ params, request }) => {
      if (!db.project(projectOf(params))) return notFound('PROJECT_NOT_FOUND', 'Unknown project.');
      if (!hasMedia(request, 'experiment'))
        return notFound('not_found', 'Route unknown (Content-Type : experiment+json).');
      const input = await namedInput(request);
      if (input instanceof Response) return input;
      return HttpResponse.json(mlDb.createExperiment(projectOf(params), input), {
        status: 201,
        headers: MEDIA('experiment'),
      });
    }),

    http.get(route('/projects/:projectId/experiments/:experimentId'), ({ params }) => {
      const experiment = experimentOf(params);
      if (!experiment) return experimentNotFound();
      return HttpResponse.json(experiment, { headers: MEDIA('experiment') });
    }),

    http.patch(route('/projects/:projectId/experiments/:experimentId'), async ({ params, request }) => {
      const experiment = experimentOf(params);
      if (!experiment) return experimentNotFound();
      return HttpResponse.json(mlDb.patchExperiment(experiment, (await request.json()) as Operations), {
        headers: MEDIA('experiment'),
      });
    }),

    http.delete(route('/projects/:projectId/experiments/:experimentId'), ({ params }) => {
      const experiment = experimentOf(params);
      if (!experiment) return experimentNotFound();
      mlDb.deleteExperiment(experiment);
      return accepted();
    }),

    http.get(route('/projects/:projectId/experiments/:experimentId/metrics'), ({ params }) => {
      const experiment = experimentOf(params);
      if (!experiment) return experimentNotFound();
      return HttpResponse.json(mlDb.experimentMetrics(experiment), { headers: MEDIA('runmetric') });
    }),

    // --- experiment runs -------------------------------------------------------
    http.get(route('/projects/:projectId/experiments/:experimentId/runs'), ({ params, request }) => {
      const experiment = experimentOf(params);
      if (!experiment) return experimentNotFound();
      const { number, size } = pageOf(request);
      return HttpResponse.json(mlDb.runs(experiment, number, size), { headers: MEDIA('experimentrun') });
    }),

    http.get(route('/projects/:projectId/experiments/:experimentId/runs/:runId'), ({ params }) => {
      const experiment = experimentOf(params);
      const run = experiment ? mlDb.run(experiment, String(params['runId'])) : undefined;
      if (!run) return notFound('RUN_NOT_FOUND', 'Run unknown.');
      return HttpResponse.json(run, { headers: MEDIA('experimentrun') });
    }),

    http.delete(route('/projects/:projectId/experiments/:experimentId/runs/:runId'), ({ params }) => {
      const experiment = experimentOf(params);
      const run = experiment ? mlDb.run(experiment, String(params['runId'])) : undefined;
      if (!run) return notFound('RUN_NOT_FOUND', 'Run unknown.');
      mlDb.deleteRun(run);
      return accepted();
    }),

    http.get(route('/projects/:projectId/experiments/:experimentId/runs/:runId/metrics'), ({ params }) => {
      const experiment = experimentOf(params);
      const run = experiment ? mlDb.run(experiment, String(params['runId'])) : undefined;
      if (!run) return notFound('RUN_NOT_FOUND', 'Run unknown.');
      return HttpResponse.json(mlDb.runMetrics(run), { headers: MEDIA('runmetric') });
    }),

    http.get(route('/projects/:projectId/experiments/:experimentId/runs/:runId/params'), ({ params }) => {
      const experiment = experimentOf(params);
      const run = experiment ? mlDb.run(experiment, String(params['runId'])) : undefined;
      if (!run) return notFound('RUN_NOT_FOUND', 'Run unknown.');
      return HttpResponse.json(mlDb.runParams(run), { headers: MEDIA('runparam') });
    }),

    // --- model registry --------------------------------------------------------
    http.get(route('/models'), ({ request }) => {
      const { number, size } = pageOf(request);
      const name = new URL(request.url).searchParams.get('name');
      return HttpResponse.json(mlDb.models(request.headers.get('X-Tenant'), number, size, name), {
        headers: MEDIA('model'),
      });
    }),

    http.post(route('/models'), async ({ request }) => {
      if (!hasMedia(request, 'model'))
        return notFound('not_found', 'Route unknown (Content-Type : model+json).');
      const input = await namedInput(request);
      if (input instanceof Response) return input;
      return HttpResponse.json(mlDb.createModel(input), { status: 201, headers: MEDIA('model') });
    }),

    http.get(route('/models/:modelId'), ({ params }) => {
      const model = modelOf(params);
      if (!model) return modelNotFound();
      return HttpResponse.json(model, { headers: MEDIA('model') });
    }),

    http.patch(route('/models/:modelId'), async ({ params, request }) => {
      const model = modelOf(params);
      if (!model) return modelNotFound();
      return HttpResponse.json(mlDb.patchModel(model, (await request.json()) as Operations), {
        headers: MEDIA('model'),
      });
    }),

    http.delete(route('/models/:modelId'), ({ params }) => {
      const model = modelOf(params);
      if (!model) return modelNotFound();
      mlDb.deleteModel(model);
      return accepted();
    }),

    http.get(route('/models/:modelId/versions'), ({ params, request }) => {
      const model = modelOf(params);
      if (!model) return modelNotFound();
      const { number, size } = pageOf(request);
      return HttpResponse.json(mlDb.versions(model, number, size), { headers: MEDIA('modelversion') });
    }),

    http.post(route('/models/:modelId/versions'), async ({ params, request }) => {
      const model = modelOf(params);
      if (!model) return modelNotFound();
      if (!hasMedia(request, 'modelversion'))
        return notFound('not_found', 'Route unknown (Content-Type : modelversion+json).');
      const input = await namedInput(request);
      if (input instanceof Response) return input;
      return HttpResponse.json(mlDb.createVersion(model, input), {
        status: 201,
        headers: MEDIA('modelversion'),
      });
    }),

    http.get(route('/models/:modelId/versions/:versionId/metadata'), ({ params }) => {
      const model = modelOf(params);
      const version = model ? mlDb.version(model, String(params['versionId'])) : undefined;
      if (!model || !version) return modelNotFound();
      return HttpResponse.json(mlDb.versionMetadata(model, version), { headers: MEDIA('blobmetadata') });
    }),

    // `downloadModel`: the binary of the version (`ModelHandler#downloadVersionByModelId`).
    http.get(route('/models/:modelId/versions/:versionId'), ({ params }) => {
      const model = modelOf(params);
      const version = model ? mlDb.version(model, String(params['versionId'])) : undefined;
      if (!model || !version) return modelNotFound();
      const metadata = mlDb.versionMetadata(model, version);
      return new HttpResponse(new Uint8Array([0x80, 0x04, 0x95, 0x2e]), {
        headers: {
          'Content-Type': 'application/octet-stream',
          'Content-Disposition': `attachment; filename="${metadata.filename}"`,
        },
      });
    }),

    http.patch(route('/models/:modelId/versions/:versionId'), async ({ params, request }) => {
      const model = modelOf(params);
      const version = model ? mlDb.version(model, String(params['versionId'])) : undefined;
      if (!model || !version) return modelNotFound();
      return HttpResponse.json(mlDb.patchVersion(version, (await request.json()) as Operations), {
        headers: MEDIA('modelversion'),
      });
    }),

    http.delete(route('/models/:modelId/versions/:versionId'), ({ params }) => {
      const model = modelOf(params);
      const version = model ? mlDb.version(model, String(params['versionId'])) : undefined;
      if (!model || !version) return modelNotFound();
      mlDb.deleteVersion(model, version);
      return accepted();
    }),
  ];
}
