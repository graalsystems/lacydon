// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import { runtimeEnv } from '@/lib/env';
import { adminDb } from './admin-db';
import { previewFile } from './file-preview-fixtures';
import { rangedResponse } from './ranged-response';
import { catalogueDb } from './catalogue-db';
import {
  dataDb,
  isMockManagedDatabase,
  type MockDatabase,
  type MockField,
  type MockLayer,
  type MockTable,
} from './data-db';

/**
 * Handlers MSW de l'aire **Données** : buckets et explorateur, catalogue, entrepôts SQL. Chemins,
 * statuts et médias types du backend, validés contre `merged.yaml` par `handlers.contract.test.ts`.
 *
 * Deux prédicats du routeur backend sont reproduits exprès (`system/…/api/RestApiConfig.java`),
 * parce qu'ils décident de la route atteinte et qu'un client qui les ignore se trompe en silence :
 *   - `GET /buckets/{id}/data` : la route de LISTING (`accept(file+json)`) est déclarée AVANT celle
 *     du téléchargement (`?download&path`). Un `Accept` compatible avec `file+json` (`*∕*`,
 *     `application/*+json`) liste au lieu de télécharger : la console envoie
 *     `Accept: application/octet-stream`.
 *   - `POST /buckets/{id}/data` : `accept(multipart/form-data)` porte sur l'`Accept`, pas sur le
 *     `Content-Type`. Un `Accept: application/*+json` ne trouve pas la route (404).
 */
const MEDIA = (resource: string) => ({ 'Content-Type': `application/vnd.graal.systems.v1.${resource}+json` });
const route = (path: string) => `${runtimeEnv().apiUrl.replace(/\/+$/u, '')}${path}`;
const notFound = (code: string, message: string) =>
  HttpResponse.json({ code, message }, { status: 404, headers: MEDIA('error') });
const badRequest = (code: string, reason: string) =>
  HttpResponse.json({ code, message: 'Bad request', reason }, { status: 400, headers: MEDIA('error') });

/** `MimeType.isCompatibleWith` de Spring, réduit à ce que la console et les tests envoient. */
export function acceptsMedia(accept: string | null, media: string): boolean {
  const [type, subtype] = media.split('/');
  const suffix = subtype?.includes('+') ? subtype.slice(subtype.indexOf('+')) : undefined;
  return (accept && accept.trim() ? accept : '*/*')
    .split(',')
    .map((part) => (part.split(';')[0] ?? '').trim())
    .some((candidate) => {
      const [cType, cSubtype] = candidate.split('/');
      if (cType === '*') return true;
      if (cType !== type) return false;
      return cSubtype === '*' || cSubtype === subtype || (suffix !== undefined && cSubtype === `*${suffix}`);
    });
}

/**
 * Bases GÉRÉES (ADR 0100). `sessionStorage['graal.mock.managed-databases-off'] = '1'` : l'installation ne
 * les déploie pas (aucun `ManagedDatabaseSchedulerAdapter`) — création, démarrage, arrêt et suppression
 * d'une base gérée répondent 501 `feature_disabled` (`datawarehouse.managed-database`).
 */
const managedDatabasesOff = () =>
  typeof sessionStorage !== 'undefined' && sessionStorage.getItem('graal.mock.managed-databases-off') === '1';
const managedDisabled = () =>
  HttpResponse.json(
    {
      code: 'feature_disabled',
      message: 'feature_disabled: datawarehouse.managed-database',
      reason: 'Fonction désactivée sur cette installation.',
    },
    { status: 501, headers: MEDIA('error') },
  );
const MANAGED_ENGINES = ['postgresql', 'mysql', 'mariadb'];
/** Namespace des runs de la plateforme (`graal.run.namespace`) : jamais une base gérée (règle 9). */
const RUN_NAMESPACE = 'graal-run';

/** `RelayedWorkloads.managedDatabaseRefusal` : la raison du refus d'une infrastructure, ou `undefined`. */
export function managedRefusal(
  infrastructure: {
    id: string;
    type: string;
    trusted?: boolean;
    target?: { type: string; namespace?: string };
  },
  kind = 'managed-database',
): string | undefined {
  const prefix = `Infrastructure ${infrastructure.id} does not accept ${kind}:`;
  if (infrastructure.trusted === false)
    return `${prefix} its cluster is controlled by the tenant (trusted = false): no secret goes there and graal-api does not relay to it`;
  if (infrastructure.target?.type !== 'kubernetes')
    return `${prefix} the infrastructure is not a Kubernetes cluster`;
  if (infrastructure.type !== 'private')
    return `${prefix} the infrastructure is shared between tenants (no tenant_id): a managed database goes in a namespace owned by the tenant`;
  const own = infrastructure.target.namespace?.trim();
  if (!own)
    return `${prefix} the infrastructure has no namespace of its own: a managed database is never deployed in the run namespace`;
  if (own === RUN_NAMESPACE) return `${prefix} namespace ${own} is the run namespace: no Secret goes there`;
  return undefined;
}

const hasMedia = (request: Request, resource: string) =>
  (request.headers.get('Content-Type') ?? '').includes(`vnd.graal.systems.v1.${resource}+json`);

/** Corps d'une création du catalogue : `technical_name` est la clé des URL (`^[0-9a-z_]+$`). */
async function catalogInput(request: Request): Promise<Record<string, unknown> | Response> {
  const input = (await request.json()) as Record<string, unknown>;
  const technical = input['technical_name'];
  if (typeof technical !== 'string' || !/^[0-9a-z_]+$/u.test(technical))
    return badRequest('MISSING_PARAMETER', 'technical_name est obligatoire (minuscules, chiffres, _).');
  return input;
}

type Operations = { op: string; path: string; value?: unknown }[];

/**
 * JSON Patch d'une table ou d'une colonne (gouvernance, 2026-10-19) : appliqué sur une COPIE, puis ce
 * que le serveur pose lui-même (noms des termes, `by`/`at` de la certification) ; un tag ou un terme
 * refusé rend 400 et l'entrée reste intacte.
 */
function patchGoverned<T extends MockTable | MockField>(entry: T, operations: Operations): T | Response {
  const copy = structuredClone(entry);
  dataDb.patch(copy, operations);
  const refused = catalogueDb.normalize(copy, { certification: (entry as MockTable).certification });
  if (refused) return badRequest(refused.code, refused.reason);
  Object.assign(entry, copy);
  for (const key of Object.keys(entry)) if (!(key in copy)) delete (entry as Record<string, unknown>)[key];
  return entry;
}

/**
 * Pièces fichier d'un corps multipart. Le navigateur lit `formData()` ; sous jsdom (vitest), le
 * `File` de jsdom et le `Request` de Node ne se comprennent pas et `formData()` lève — on relit
 * alors le corps à la main. Seuls le nom, la taille et le type servent au mock.
 */
export async function multipartFiles(
  request: Request,
): Promise<{ name: string; size: number; type: string }[]> {
  try {
    const form = await request.clone().formData();
    return [...form.values()]
      .filter((value): value is File => typeof value !== 'string')
      .map((file) => ({ name: file.name, size: file.size, type: file.type }));
  } catch {
    const text = await request.text();
    const parts = text.matchAll(
      /filename="([^"]+)"\r\n(?:Content-Type: ([^\r\n]+)\r\n)?\r\n([\s\S]*?)\r\n--/gu,
    );
    return [...parts].map(([, name = '', type = '', content = '']) => ({
      name,
      size: new TextEncoder().encode(content).length,
      type,
    }));
  }
}

export function dataHandlers() {
  const layerOf = (params: Record<string, unknown>) => dataDb.layer(String(params['layer']));
  const databaseOf = (layer: MockLayer | undefined, params: Record<string, unknown>) =>
    layer ? dataDb.database(layer, String(params['database'])) : undefined;
  const tableOf = (database: MockDatabase | undefined, params: Record<string, unknown>) =>
    database ? dataDb.table(database, String(params['table'])) : undefined;
  const fieldOf = (table: MockTable | undefined, params: Record<string, unknown>) =>
    table ? dataDb.field(table, String(params['field'])) : undefined;

  return [
    // --- buckets ------------------------------------------------------------
    // Tableau nu (`findBuckets` → `collectList`), filtré par le tenant de l'en-tête.
    http.get(route('/buckets'), ({ request }) =>
      HttpResponse.json(dataDb.buckets(request.headers.get('X-Tenant')), { headers: MEDIA('bucket') }),
    ),

    http.get(route('/buckets/:bucketId'), ({ params }) => {
      const bucket = dataDb.bucket(String(params['bucketId']));
      if (!bucket) return notFound('BUCKET_NOT_FOUND', 'Bucket inconnu.');
      return HttpResponse.json(bucket, { headers: MEDIA('bucket') });
    }),

    /**
     * `createBucket` (2026-10-23) : une `S3Uri` avec ses deux clés (rangées dans le coffre, jamais
     * rendues). Sans `uri` → 400 `MISSING_PARAMETER`, comme `BucketManager#internalCreateBucket`.
     */
    http.post(route('/buckets'), async ({ request }) => {
      if (!hasMedia(request, 'bucket'))
        return notFound('not_found', 'Route inconnue (Content-Type : bucket+json).');
      const input = (await request.json()) as Parameters<typeof dataDb.createBucket>[0] & {
        uri?: {
          access_key?: string;
          secret_key?: string;
          account_key?: string;
          tenant_id?: string;
          client_id?: string;
          client_secret?: string;
        };
      };
      if (!input?.uri) return badRequest('MISSING_PARAMETER', 'uri est obligatoire.');
      if (!input.name || !input.uri.path)
        return badRequest('MISSING_PARAMETER', 'Nom, emplacement et clés sont obligatoires.');
      // Azure (2026-10-27, `BucketManager#checkAzureDeclaration`) : la clé du compte OU le principal de
      // service complet ; les deux → 400 BUCKET_INVALID, un chemin hors des formes Azure aussi.
      if (input.uri.type === 'azure') {
        const { account_key, tenant_id, client_id, client_secret } = input.uri;
        if (account_key && client_secret)
          return badRequest(
            'BUCKET_INVALID',
            'Bucket invalid: give uri.account_key or a service principal, not both',
          );
        if (!/^(?:https|abfss?|wasbs?):\/\/\S+$/u.test(input.uri.path))
          return badRequest('BUCKET_INVALID', 'Bucket invalid: uri.path');
        if (!account_key && !(tenant_id && client_id && client_secret))
          return badRequest('MISSING_PARAMETER', 'Parameter uri.tenant_id (or uri.account_key) is mandatory');
        return HttpResponse.json(dataDb.createBucket(input), { status: 201, headers: MEDIA('bucket') });
      }
      if (input.uri.type !== 's3' || !input.uri.access_key || !input.uri.secret_key)
        return badRequest('MISSING_PARAMETER', 'Nom, emplacement et clés sont obligatoires.');
      return HttpResponse.json(dataDb.createBucket(input), { status: 201, headers: MEDIA('bucket') });
    }),

    http.patch(route('/buckets/:bucketId'), async ({ params, request }) => {
      const result = dataDb.patchBucket(String(params['bucketId']), (await request.json()) as Operations);
      if (!result) return notFound('BUCKET_NOT_FOUND', 'Bucket inconnu.');
      if (result === 'immutable') return badRequest('BUCKET_IMMUTABLE', 'uri.path can not be changed');
      if (result === 'name') return badRequest('MISSING_PARAMETER', 'name est obligatoire.');
      return HttpResponse.json(result, { headers: MEDIA('bucket') });
    }),

    http.delete(route('/buckets/:bucketId'), ({ params }) =>
      dataDb.deleteBucket(String(params['bucketId']))
        ? new HttpResponse(null, { status: 202 })
        : notFound('BUCKET_NOT_FOUND', 'Bucket inconnu.'),
    ),

    http.get(route('/buckets/:bucketId/data'), ({ params, request }) => {
      const bucketId = String(params['bucketId']);
      if (!dataDb.bucket(bucketId)) return notFound('BUCKET_NOT_FOUND', 'Bucket inconnu.');
      const url = new URL(request.url);
      const path = url.searchParams.get('path');
      const wantsListing = acceptsMedia(
        request.headers.get('Accept'),
        'application/vnd.graal.systems.v1.file+json',
      );
      if (url.searchParams.has('download') && path !== null && !wantsListing) {
        const object = dataDb.object(bucketId, path);
        if (!object) return notFound('FILE_NOT_FOUND', 'Fichier inconnu.');
        // Le contenu servi dépend du nom (`file-preview-fixtures.ts`) : l'aperçu a un vrai fichier à lire.
        // `Range: bytes=…` servi comme le backend (206 / 416) : l'aperçu lit un Parquet par plages.
        return rangedResponse(request, previewFile(object.key), {
          'Content-Type': 'application/octet-stream',
          'Content-Disposition': `attachment; filename="${object.key}"`,
        });
      }
      return HttpResponse.json(dataDb.children(bucketId, path ?? '/'), { headers: MEDIA('file') });
    }),

    http.post(route('/buckets/:bucketId/data'), async ({ params, request }) => {
      const bucketId = String(params['bucketId']);
      if (!acceptsMedia(request.headers.get('Accept'), 'multipart/form-data'))
        return notFound('not_found', 'Route inconnue (Accept attendu : multipart/form-data).');
      if (!dataDb.bucket(bucketId)) return notFound('BUCKET_NOT_FOUND', 'Bucket inconnu.');
      const files = await multipartFiles(request);
      if (files.length === 0)
        return badRequest('MISSING_PARAMETER', 'Aucun fichier dans le corps multipart.');
      dataDb.upload(bucketId, new URL(request.url).searchParams.get('path') ?? '/', files);
      // `uploadFile` : 201 sans corps (`ServerResponse.created(…).build()`).
      return new HttpResponse(null, { status: 201 });
    }),

    http.delete(route('/buckets/:bucketId/data'), ({ params, request }) => {
      const bucketId = String(params['bucketId']);
      const paths = new URL(request.url).searchParams.getAll('path');
      if (paths.length === 0) return notFound('not_found', 'Route inconnue (paramètre path attendu).');
      if (!dataDb.bucket(bucketId)) return notFound('BUCKET_NOT_FOUND', 'Bucket inconnu.');
      dataDb.deleteObjects(bucketId, paths);
      return new HttpResponse(null, { status: 202 });
    }),

    // --- catalogue : couches ------------------------------------------------
    http.get(route('/layers'), ({ request }) =>
      HttpResponse.json(dataDb.layers(request.headers.get('X-Tenant')), { headers: MEDIA('layer') }),
    ),

    http.post(route('/layers'), async ({ request }) => {
      if (!hasMedia(request, 'layer'))
        return notFound('not_found', 'Route inconnue (Content-Type : layer+json).');
      const input = await catalogInput(request);
      if (input instanceof Response) return input;
      return HttpResponse.json(dataDb.createLayer(input), { status: 201, headers: MEDIA('layer') });
    }),

    http.get(route('/layers/:layer'), ({ params }) => {
      const layer = layerOf(params);
      if (!layer) return notFound('LAYER_NOT_FOUND', 'Couche inconnue.');
      return HttpResponse.json(layer, { headers: MEDIA('layer') });
    }),

    http.patch(route('/layers/:layer'), async ({ params, request }) => {
      const layer = layerOf(params);
      if (!layer) return notFound('LAYER_NOT_FOUND', 'Couche inconnue.');
      return HttpResponse.json(dataDb.patch(layer, (await request.json()) as Operations), {
        headers: MEDIA('layer'),
      });
    }),

    http.delete(route('/layers/:layer'), ({ params }) => {
      const layer = layerOf(params);
      if (!layer) return notFound('LAYER_NOT_FOUND', 'Couche inconnue.');
      dataDb.deleteLayer(layer);
      return new HttpResponse(null, { status: 202 });
    }),

    // --- catalogue : bases --------------------------------------------------
    http.get(route('/layers/:layer/databases'), ({ params }) => {
      const layer = layerOf(params);
      if (!layer) return notFound('LAYER_NOT_FOUND', 'Couche inconnue.');
      return HttpResponse.json(dataDb.databases(layer), { headers: MEDIA('database') });
    }),

    http.post(route('/layers/:layer/databases'), async ({ params, request }) => {
      const layer = layerOf(params);
      if (!layer) return notFound('LAYER_NOT_FOUND', 'Couche inconnue.');
      if (!hasMedia(request, 'database'))
        return notFound('not_found', 'Route inconnue (Content-Type : database+json).');
      const input = await catalogInput(request);
      if (input instanceof Response) return input;
      return HttpResponse.json(dataDb.createDatabase(layer, input), {
        status: 201,
        headers: MEDIA('database'),
      });
    }),

    http.get(route('/layers/:layer/databases/:database'), ({ params }) => {
      const database = databaseOf(layerOf(params), params);
      if (!database) return notFound('DATABASE_NOT_FOUND', 'Base inconnue.');
      return HttpResponse.json(dataDb.publicDatabase(database), { headers: MEDIA('database') });
    }),

    http.patch(route('/layers/:layer/databases/:database'), async ({ params, request }) => {
      const database = databaseOf(layerOf(params), params);
      if (!database) return notFound('DATABASE_NOT_FOUND', 'Base inconnue.');
      const patched = dataDb.patch(database, (await request.json()) as Operations);
      return HttpResponse.json(dataDb.publicDatabase(patched), { headers: MEDIA('database') });
    }),

    http.delete(route('/layers/:layer/databases/:database'), ({ params }) => {
      const database = databaseOf(layerOf(params), params);
      if (!database) return notFound('DATABASE_NOT_FOUND', 'Base inconnue.');
      dataDb.deleteDatabase(database);
      return new HttpResponse(null, { status: 202 });
    }),

    // --- catalogue : tables -------------------------------------------------
    http.get(route('/layers/:layer/databases/:database/tables'), ({ params }) => {
      const database = databaseOf(layerOf(params), params);
      if (!database) return notFound('DATABASE_NOT_FOUND', 'Base inconnue.');
      return HttpResponse.json(dataDb.tables(database), { headers: MEDIA('table') });
    }),

    http.post(route('/layers/:layer/databases/:database/tables'), async ({ params, request }) => {
      const database = databaseOf(layerOf(params), params);
      if (!database) return notFound('DATABASE_NOT_FOUND', 'Base inconnue.');
      if (!hasMedia(request, 'table'))
        return notFound('not_found', 'Route inconnue (Content-Type : table+json).');
      const input = await catalogInput(request);
      if (input instanceof Response) return input;
      return HttpResponse.json(dataDb.createTable(database, input), { status: 201, headers: MEDIA('table') });
    }),

    http.get(route('/layers/:layer/databases/:database/tables/:table'), ({ params }) => {
      const table = tableOf(databaseOf(layerOf(params), params), params);
      if (!table) return notFound('TABLE_NOT_FOUND', 'Table inconnue.');
      return HttpResponse.json(dataDb.publicTable(table), { headers: MEDIA('table') });
    }),

    http.patch(route('/layers/:layer/databases/:database/tables/:table'), async ({ params, request }) => {
      const table = tableOf(databaseOf(layerOf(params), params), params);
      if (!table) return notFound('TABLE_NOT_FOUND', 'Table inconnue.');
      const patched = patchGoverned(table, (await request.json()) as Operations);
      if (patched instanceof Response) return patched;
      return HttpResponse.json(dataDb.publicTable(patched), { headers: MEDIA('table') });
    }),

    http.delete(route('/layers/:layer/databases/:database/tables/:table'), ({ params }) => {
      const table = tableOf(databaseOf(layerOf(params), params), params);
      if (!table) return notFound('TABLE_NOT_FOUND', 'Table inconnue.');
      dataDb.deleteTable(table);
      return new HttpResponse(null, { status: 202 });
    }),

    // --- catalogue : champs -------------------------------------------------
    http.get(route('/layers/:layer/databases/:database/tables/:table/fields'), ({ params }) => {
      const table = tableOf(databaseOf(layerOf(params), params), params);
      if (!table) return notFound('TABLE_NOT_FOUND', 'Table inconnue.');
      return HttpResponse.json(dataDb.fields(table), { headers: MEDIA('field') });
    }),

    http.post(
      route('/layers/:layer/databases/:database/tables/:table/fields'),
      async ({ params, request }) => {
        const table = tableOf(databaseOf(layerOf(params), params), params);
        if (!table) return notFound('TABLE_NOT_FOUND', 'Table inconnue.');
        if (!hasMedia(request, 'field'))
          return notFound('not_found', 'Route inconnue (Content-Type : field+json).');
        const input = await catalogInput(request);
        if (input instanceof Response) return input;
        return HttpResponse.json(dataDb.createField(table, input), { status: 201, headers: MEDIA('field') });
      },
    ),

    http.get(route('/layers/:layer/databases/:database/tables/:table/fields/:field'), ({ params }) => {
      const field = fieldOf(tableOf(databaseOf(layerOf(params), params), params), params);
      if (!field) return notFound('FIELD_NOT_FOUND', 'Champ inconnu.');
      return HttpResponse.json(dataDb.publicField(field), { headers: MEDIA('field') });
    }),

    http.patch(
      route('/layers/:layer/databases/:database/tables/:table/fields/:field'),
      async ({ params, request }) => {
        const field = fieldOf(tableOf(databaseOf(layerOf(params), params), params), params);
        if (!field) return notFound('FIELD_NOT_FOUND', 'Champ inconnu.');
        const patched = patchGoverned(field, (await request.json()) as Operations);
        if (patched instanceof Response) return patched;
        return HttpResponse.json(dataDb.publicField(patched), { headers: MEDIA('field') });
      },
    ),

    http.delete(route('/layers/:layer/databases/:database/tables/:table/fields/:field'), ({ params }) => {
      const field = fieldOf(tableOf(databaseOf(layerOf(params), params), params), params);
      if (!field) return notFound('FIELD_NOT_FOUND', 'Champ inconnu.');
      dataDb.deleteField(field);
      return new HttpResponse(null, { status: 202 });
    }),

    // --- entrepôts SQL ------------------------------------------------------
    http.get(route('/datawarehouses'), ({ request }) => {
      const url = new URL(request.url);
      const number = Number(url.searchParams.get('page') ?? 0);
      const size = Number(url.searchParams.get('size') ?? 20);
      return HttpResponse.json(dataDb.warehouses(request.headers.get('X-Tenant'), number, size), {
        headers: MEDIA('datawarehouse'),
      });
    }),

    http.get(route('/datawarehouses/:warehouseId'), ({ params }) => {
      const warehouse = dataDb.warehouse(String(params['warehouseId']));
      if (!warehouse) return notFound('DATAWAREHOUSE_NOT_FOUND', 'Entrepôt inconnu.');
      return HttpResponse.json(warehouse, { headers: MEDIA('datawarehouse') });
    }),

    /**
     * `createDataWarehouse` (2026-10-23) : `managed` + `trino` → un Trino dédié sur une infrastructure (ADR 0104 :
     * sans elle, 501 `datawarehouse.trino-platform`) ;
     * `external` + moteur à pilote → la base déclarée ; Starburst → 501 `datawarehouse.starburst`
     * (coupé, dette 53), comme `DataWarehouseManager`. ADR 0094 : Snowflake se déclare par son compte
     * (`account`, pas d'hôte) ; DB2 répond 501 `datawarehouse.driver.db2`, comme une installation dont
     * l'exploitant n'a pas fourni le pilote d'IBM (le cas par défaut : graal ne le livre pas).
     */
    http.post(route('/datawarehouses'), async ({ request }) => {
      if (!hasMedia(request, 'datawarehouse'))
        return notFound('not_found', 'Route inconnue (Content-Type : datawarehouse+json).');
      const input = (await request.json()) as Parameters<typeof dataDb.createWarehouse>[0] & {
        password?: string;
        infrastructure_id?: string;
      };
      if (!input?.options) return badRequest('MISSING_PARAMETER', 'options est obligatoire.');
      const engine = input.options.type;
      // ADR 0100 : base gérée, déployée sur une infrastructure fiable et privée du locataire. Même ordre de
      // contrôle que `DataWarehouseManager` puis `KubernetesManagedDatabaseSchedulerAdapter#prepare`.
      if (input.type === 'managed' && MANAGED_ENGINES.includes(engine)) {
        if (managedDatabasesOff()) return managedDisabled();
        if (!input.infrastructure_id?.trim())
          return badRequest('MISSING_PARAMETER', 'Parameter infrastructure_id is mandatory');
        const size = input.options.storage_size?.trim();
        if (size && !/^[1-9][0-9]{0,5}(Mi|Gi|Ti)$/u.test(size))
          return badRequest(
            'WRONG_TYPE_PARAMETER',
            `Parameter storage_size is expected to be a size such as 10Gi, got value: ${size}`,
          );
        if (!input.options.instance_type?.trim())
          return badRequest('MISSING_PARAMETER', 'Parameter instance_type is mandatory');
        if (!input.options.storage_class?.trim())
          return badRequest('MISSING_PARAMETER', 'Parameter storage_class is mandatory');
        const tenant = request.headers.get('X-Tenant');
        const infrastructure = adminDb.infrastructure(tenant, input.infrastructure_id);
        // `INFRASTRUCTURE_NOT_FOUND` n'est pas un 404 du handler : `RefusalStatus` le rend en 400.
        if (!infrastructure)
          return badRequest(
            'INFRASTRUCTURE_NOT_FOUND',
            `Infrastructure ${input.infrastructure_id} doesn't exist`,
          );
        const refusal = managedRefusal(infrastructure);
        if (refusal) return badRequest('INFRASTRUCTURE_WORKLOAD_UNSUPPORTED', refusal);
        if (!input.name) return badRequest('MISSING_PARAMETER', 'Parameter name is mandatory');
        return HttpResponse.json(
          dataDb.createManagedWarehouse(
            { ...input, infrastructure_id: input.infrastructure_id },
            infrastructure.target?.namespace ?? '',
          ),
          { status: 201, headers: MEDIA('datawarehouse') },
        );
      }
      // ADR 0104 : plus de Trino de la plateforme. Un Trino géré SANS infrastructure → 501
      // `datawarehouse.trino-platform`, rien d'écrit ; AVEC, un Trino dédié (ADR 0100 lot 2), mêmes refus
      // d'infrastructure qu'une base gérée (`RelayedWorkloads.managedDatabaseRefusal`).
      if (input.type === 'managed' && engine === 'trino') {
        if (!input.infrastructure_id?.trim())
          return HttpResponse.json(
            {
              code: 'feature_disabled',
              message: 'feature_disabled: datawarehouse.trino-platform',
              reason: 'Fonction désactivée sur cette installation.',
            },
            { status: 501, headers: MEDIA('error') },
          );
        const tenant = request.headers.get('X-Tenant');
        const infrastructure = adminDb.infrastructure(tenant, input.infrastructure_id);
        if (!infrastructure)
          return badRequest(
            'INFRASTRUCTURE_NOT_FOUND',
            `Infrastructure ${input.infrastructure_id} doesn't exist`,
          );
        const refusal = managedRefusal(infrastructure);
        if (refusal) return badRequest('INFRASTRUCTURE_WORKLOAD_UNSUPPORTED', refusal);
        if (!input.options.instance_type?.trim())
          return badRequest('MISSING_PARAMETER', 'Parameter instance_type is mandatory');
        if (!input.name) return badRequest('MISSING_PARAMETER', 'Parameter name is mandatory');
        return HttpResponse.json(
          dataDb.createDedicatedTrino(
            { ...input, infrastructure_id: input.infrastructure_id },
            infrastructure.target?.namespace ?? '',
          ),
          { status: 201, headers: MEDIA('datawarehouse') },
        );
      }
      if (engine === 'starburst' || engine === 'db2') {
        const feature = engine === 'db2' ? 'datawarehouse.driver.db2' : 'datawarehouse.starburst';
        return HttpResponse.json(
          {
            code: 'feature_disabled',
            message: `feature_disabled: ${feature}`,
            reason: 'Fonction désactivée sur cette installation.',
          },
          { status: 501, headers: MEDIA('error') },
        );
      }
      const reachable =
        engine === 'snowflake'
          ? Boolean(input.options.account || input.options.host)
          : Boolean(input.options.host);
      const external =
        input.type === 'external' &&
        ['postgresql', 'mysql', 'mariadb', 'oracle', 'sqlserver', 'snowflake'].includes(engine) &&
        reachable &&
        Boolean(input.options.database && input.username && input.password);
      if (!input.name || !external)
        return badRequest('DATAWAREHOUSE_INVALID', 'Entrepôt incomplet ou moteur non pris en charge.');
      const declared = { ...input };
      delete declared.password;
      return HttpResponse.json(dataDb.createWarehouse(declared), {
        status: 201,
        headers: MEDIA('datawarehouse'),
      });
    }),

    http.patch(route('/datawarehouses/:warehouseId'), async ({ params, request }) => {
      const result = dataDb.patchWarehouse(
        String(params['warehouseId']),
        (await request.json()) as Operations,
      );
      if (!result) return notFound('DATAWAREHOUSE_NOT_FOUND', 'Entrepôt inconnu.');
      if (result === 'immutable') return badRequest('DATAWAREHOUSE_INVALID', 'type can not be changed');
      if (result === 'name') return badRequest('MISSING_PARAMETER', 'name est obligatoire.');
      return HttpResponse.json(result, { headers: MEDIA('datawarehouse') });
    }),

    /** `?purge=true|false` (ADR 0100) : le volume d'une base gérée part aussi ; toute autre valeur → 400. */
    http.delete(route('/datawarehouses/:warehouseId'), ({ params, request }) => {
      const purge = new URL(request.url).searchParams.get('purge') ?? 'false';
      if (purge !== 'true' && purge !== 'false')
        return badRequest(
          'WRONG_TYPE_PARAMETER',
          `Parameter purge is expected to be a boolean, got value: ${purge}`,
        );
      const warehouseId = String(params['warehouseId']);
      if (isMockManagedDatabase(dataDb.warehouse(warehouseId)) && managedDatabasesOff())
        return managedDisabled();
      return dataDb.deleteWarehouse(warehouseId)
        ? new HttpResponse(null, { status: 202 })
        : notFound('DATAWAREHOUSE_NOT_FOUND', 'Entrepôt inconnu.');
    }),

    // `startDataWarehouse` / `stopDataWarehouse` (ADR 0100) : 202 sans corps, base gérée seulement.
    ...(['start', 'stop'] as const).map((action) =>
      http.post(route(`/datawarehouses/:warehouseId/${action}`), ({ params }) => {
        const warehouseId = String(params['warehouseId']);
        const warehouse = dataDb.warehouse(warehouseId);
        if (!warehouse) return notFound('DATAWAREHOUSE_NOT_FOUND', 'Entrepôt inconnu.');
        if (!isMockManagedDatabase(warehouse))
          return badRequest(
            'DATAWAREHOUSE_INVALID',
            'only a managed postgresql, mysql or mariadb datawarehouse can be started or stopped',
          );
        if (managedDatabasesOff()) return managedDisabled();
        dataDb.powerWarehouse(warehouseId, action === 'start');
        return new HttpResponse(null, { status: 202 });
      }),
    ),

    http.get(route('/datawarehouses/:warehouseId/tables'), ({ params }) => {
      const warehouseId = String(params['warehouseId']);
      if (!dataDb.warehouse(warehouseId)) return notFound('DATAWAREHOUSE_NOT_FOUND', 'Entrepôt inconnu.');
      return HttpResponse.json(dataDb.warehouseTables(warehouseId), { headers: MEDIA('table') });
    }),

    http.get(route('/datawarehouses/:warehouseId/changes'), ({ params, request }) => {
      const warehouseId = String(params['warehouseId']);
      if (!dataDb.warehouse(warehouseId)) return notFound('DATAWAREHOUSE_NOT_FOUND', 'Entrepôt inconnu.');
      const url = new URL(request.url);
      const number = Number(url.searchParams.get('page') ?? 0);
      const size = Number(url.searchParams.get('size') ?? 20);
      return HttpResponse.json(dataDb.warehouseChanges(warehouseId, number, size), {
        headers: MEDIA('change'),
      });
    }),

    // Curseur en en-tête `X-Cursor`, comme les journaux de run (`DataWarehouseHandler#getLogs`).
    http.get(route('/datawarehouses/:warehouseId/logs'), ({ params }) => {
      const warehouseId = String(params['warehouseId']);
      if (!dataDb.warehouse(warehouseId)) return notFound('DATAWAREHOUSE_NOT_FOUND', 'Entrepôt inconnu.');
      const entries = dataDb.warehouseLogs(warehouseId);
      return HttpResponse.json(entries, { headers: { ...MEDIA('log'), 'X-Cursor': String(entries.length) } });
    }),

    /**
     * `POST /datawarehouses/{id}/queries` (`queryDataWarehouse`, ADR 0020 §5) : une instruction de
     * LECTURE (`SELECT`, `WITH`, `VALUES`, `SHOW`, `DESCRIBE`, `EXPLAIN`), sinon 400
     * `DATAWAREHOUSE_QUERY_FORBIDDEN` comme le serveur ; `limit` et `page` paginent.
     */
    http.post(route('/datawarehouses/:warehouseId/queries'), async ({ params, request }) => {
      const warehouse = dataDb.warehouse(String(params['warehouseId']));
      if (!warehouse) return notFound('DATAWAREHOUSE_NOT_FOUND', 'Entrepôt inconnu.');
      const input = (await request.json()) as { sql?: unknown; limit?: unknown; page?: unknown };
      const sql = typeof input.sql === 'string' ? input.sql.trim() : '';
      if (
        !/^(select|with|values|show|describe|desc|explain)\b/iu.test(sql) ||
        /^explain\s+analyze\b/iu.test(sql)
      )
        return badRequest('DATAWAREHOUSE_QUERY_FORBIDDEN', 'Seules les lectures sont permises.');
      const limit = typeof input.limit === 'number' ? input.limit : 100;
      const pageNumber = typeof input.page === 'number' ? input.page : 0;
      return HttpResponse.json(dataDb.query(sql, limit, pageNumber), { headers: MEDIA('query') });
    }),
  ];
}
