// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse, type JsonBodyType } from 'msw';
import { runtimeEnv } from '@/lib/env';
import { compareVersions, renderTemplate, TEMPLATES, verifyDag } from './lowcode-db';
import { forbiddenFor, sansAdmin } from './sans-admin';

/**
 * Handlers MSW de la galerie de gabarits et des actions sur un DAG (#54) : `GET /templates`,
 * `/templates/{name}/versions[/{version}]`, `POST /renders/{name}/versions/{version}`,
 * `GET`/`POST /tasks/actions` — comme `LowCodeHandler` et `LowCodeManager` :
 *   - corps en `application/json` (le contrat ne déclare AUCUN corps pour les métadonnées et le
 *     rendu, et `*\/*` binaire pour `applyTask` : écarts du contrat, déclarés dans le test) ;
 *   - gabarit ou version inconnus → 404 `TEMPLATE_NOT_FOUND` ; valeurs manquantes, inconnues ou mal
 *     typées → 400 `TEMPLATE_INVALID_VALUES` ;
 *   - droits : lire = `/lowcode/read`, rendre et vérifier = `/lowcode/execute`. Un membre ordinaire
 *     (`graal.mock.sans-admin`, = Tenant Member, qui ne porte que `/lowcode/read`) reçoit 403 ;
 *   - `sessionStorage['graal.mock.lowcode-off'] = '1'` : l'interpréteur est coupé
 *     (`graal.code.etl-interpreter.enabled`), tout répond 501 `feature_disabled`.
 */
const JSON_HEADERS = { 'Content-Type': 'application/json' };
const ERROR_HEADERS = { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' };
const route = (path: string) => `${runtimeEnv().apiUrl.replace(/\/+$/u, '')}${path}`;

const json = (body: JsonBodyType, status = 200) => HttpResponse.json(body, { status, headers: JSON_HEADERS });
const notFound = (name: string, version: string) =>
  HttpResponse.json(
    { code: 'TEMPLATE_NOT_FOUND', message: `Template ${name} ${version} not found` },
    { status: 404, headers: ERROR_HEADERS },
  );
const badRequest = (code: string, message: string) =>
  HttpResponse.json({ code, message }, { status: 400, headers: ERROR_HEADERS });

export const lowcodeOff = () =>
  typeof sessionStorage !== 'undefined' && sessionStorage.getItem('graal.mock.lowcode-off') === '1';
const disabled = () =>
  HttpResponse.json(
    { code: 'feature_disabled', message: 'Feature disabled', reason: 'code.etl-interpreter' },
    { status: 501, headers: ERROR_HEADERS },
  );

const LANGUAGES = ['pyspark', 'pandas', 'dask', 'java', 'flink', 'beam'];
const latest = (name: string) =>
  TEMPLATES.filter((template) => template.name === name).sort((a, b) =>
    compareVersions(b.version, a.version),
  )[0];

export function lowcodeHandlers() {
  return [
    http.get(route('/templates'), () => {
      if (lowcodeOff()) return disabled();
      const names = [...new Set(TEMPLATES.map((template) => template.name))].sort();
      return json(
        names.map((name) => {
          const last = latest(name)!;
          return { name, latest_version: last.version, description: last.description };
        }),
      );
    }),

    http.get(route('/templates/:name/versions'), ({ params }) => {
      if (lowcodeOff()) return disabled();
      const name = String(params['name']);
      const versions = TEMPLATES.filter((template) => template.name === name)
        .map((template) => template.version)
        .sort(compareVersions);
      return versions.length === 0 ? notFound(name, '*') : json(versions);
    }),

    http.get(route('/templates/:name/versions/:version'), ({ params }) => {
      if (lowcodeOff()) return disabled();
      const name = String(params['name']);
      const version = String(params['version']);
      const template = TEMPLATES.find((item) => item.name === name && item.version === version);
      if (!template) return notFound(name, version);
      return json({
        name: template.name,
        version: template.version,
        description: template.description,
        parameters: template.parameters,
      });
    }),

    http.post(route('/renders/:name/versions/:version'), async ({ params, request }) => {
      if (lowcodeOff()) return disabled();
      if (sansAdmin()) return forbiddenFor('/lowcode/execute');
      const name = String(params['name']);
      const version = String(params['version']);
      const template = TEMPLATES.find((item) => item.name === name && item.version === version);
      if (!template) return notFound(name, version);
      const values: unknown = await request.json().catch(() => undefined);
      const outcome = renderTemplate(template, values);
      if ('problem' in outcome) return badRequest('TEMPLATE_INVALID_VALUES', outcome.problem);
      return json(outcome.dag as JsonBodyType, 201);
    }),

    http.get(route('/tasks/actions'), () => {
      if (lowcodeOff()) return disabled();
      return json([
        {
          type: 'code',
          description:
            'Generate the code of a DAG for a language (zip archive with the code and its requirements)',
        },
        {
          type: 'verify',
          description: 'Check a DAG: column schema of each task and frameworks able to run it',
        },
      ]);
    }),

    http.post(route('/tasks/actions'), async ({ request }) => {
      if (lowcodeOff()) return disabled();
      if (sansAdmin()) return forbiddenFor('/lowcode/execute');
      const action = (await request.json().catch(() => undefined)) as Record<string, unknown> | undefined;
      if (!action || typeof action !== 'object')
        return badRequest('TASK_ACTION_INVALID', 'the body must be an object {type, language, dag}');
      if (action['type'] !== 'verify' && action['type'] !== 'code')
        return badRequest('WRONG_TYPE_PARAMETER', 'type must be one of code, verify');
      if (!LANGUAGES.includes(String(action['language'])))
        return badRequest('WRONG_TYPE_PARAMETER', `language ${String(action['language'])}`);
      if (typeof action['dag'] !== 'object' || action['dag'] === null)
        return badRequest('MISSING_PARAMETER', 'dag');
      const outcome = verifyDag(action['dag']);
      if ('problem' in outcome) return badRequest('TASK_ACTION_INVALID', outcome.problem);
      if (action['type'] === 'verify')
        return HttpResponse.json(outcome.report as JsonBodyType, {
          headers: { ...JSON_HEADERS, 'Content-Disposition': 'attachment; filename="verify.json"' },
        });
      // `code` : l'archive du moteur. Le mock rend un zip vide (signature seule) — l'export de
      // l'éditeur passe par `POST /code?download`, pas par ici.
      return new HttpResponse(new Uint8Array([0x50, 0x4b, 0x05, 0x06, ...new Array(18).fill(0)]), {
        headers: {
          'Content-Type': 'application/zip',
          'Content-Disposition': 'attachment; filename="code.zip"',
        },
      });
    }),
  ];
}
