// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { z } from 'zod';
import { MEDIA } from '../api/media.ts';
import { readZip } from '../api/zip.ts';
import { defineTool, type ToolContext } from './types.ts';
import { bucketPath, fileContent, id, items, pageQuery, pageShape, paged, pick } from './shared.ts';

/**
 * Lecture — fichiers de bucket, entrepôts de données et moteur low-code (ADR 0022). `get_table`
 * vit dans `catalog.ts` depuis le 2026-10-19.
 *
 * `verify_lowcode` et `generate_lowcode_code` appellent un `POST` (`/code?verify`,
 * `/code?download`) mais sont des LECTURES : le backend relaie le DAG au moteur low-code, qui
 * valide ou traduit sans rien enregistrer (`CodeManager`, `EtlInterpreter` → `POST /tasks/actions`
 * du service sans état, ADR 0009). Rien n'est créé, rien n'est notifié.
 */

const DATAWAREHOUSE_FIELDS = [
  'id',
  'name',
  'type',
  'description',
  'version',
  'status',
  'public_url',
  'owner',
  'infrastructure_id',
  'created',
  'updated',
  'labels',
] as const;

export const readBucketFile = defineTool({
  name: 'read_bucket_file',
  title: 'Read a bucket file',
  description:
    'Content of one file of a bucket (find it with `list_bucket_files`). UTF-8 text is returned as is, binary ' +
    'as base64; truncated to `max_bytes` (default 64 KiB) — enough to peek at a CSV header or a config file.',
  readOnly: true,
  inputShape: {
    bucket_id: id('Bucket id.'),
    path: bucketPath('Absolute path of the file in the bucket, e.g. /raw/eco2mix.csv.'),
    max_bytes: z.number().int().min(1).max(1_048_576).optional().describe('Maximum bytes returned.'),
  },
  operations: [{ method: 'GET', path: '/buckets/{bucketId}/data?download', operationId: 'downloadFile' }],
  async run(context, args) {
    const { bytes } = await context.api.bytes({
      method: 'GET',
      path: `/buckets/${encodeURIComponent(args.bucket_id)}/data?download`,
      query: { path: args.path },
      // Un `Accept` JSON ferait LISTER au lieu de télécharger (routeur backend, cf. console bucket-api.ts).
      accept: 'application/octet-stream',
    });
    return { bucket_id: args.bucket_id, path: args.path, ...fileContent(bytes, args.max_bytes ?? 65_536) };
  },
});

export const listDatawarehouses = defineTool({
  name: 'list_datawarehouses',
  title: 'List data warehouses',
  description:
    'List the data warehouses (SQL engines such as Trino or PostgreSQL) of the tenant with their status and ' +
    'URL. Credentials are never returned. Paginated.',
  readOnly: true,
  inputShape: { ...pageShape },
  operations: [{ method: 'GET', path: '/datawarehouses', operationId: 'findDataWarehouses' }],
  async run(context, args) {
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: '/datawarehouses',
      query: pageQuery(args),
      accept: MEDIA.datawarehouse,
    });
    return paged(items<unknown>(data), 'datawarehouses', (warehouse) =>
      pick(warehouse, DATAWAREHOUSE_FIELDS),
    );
  },
});

export const getDatawarehouse = defineTool({
  name: 'get_datawarehouse',
  title: 'Get a data warehouse',
  description:
    'Details of one data warehouse (type, version, status, URL — never its username or password). With ' +
    '`include_tables`, also the tables it exposes (paginated with `page` / `size`).',
  readOnly: true,
  inputShape: {
    datawarehouse_id: id('Data warehouse id.'),
    include_tables: z.boolean().optional().describe('Also list the tables it exposes (one more call).'),
    ...pageShape,
  },
  operations: [
    { method: 'GET', path: '/datawarehouses/{datawarehouseId}', operationId: 'findDataWarehouseById' },
    {
      method: 'GET',
      path: '/datawarehouses/{datawarehouseId}/tables',
      operationId: 'findTables',
      when: 'include_tables',
    },
  ],
  async run(context, args) {
    const path = `/datawarehouses/${encodeURIComponent(args.datawarehouse_id)}`;
    const { data } = await context.api.call<{ options?: unknown }>({
      method: 'GET',
      path,
      accept: MEDIA.datawarehouse,
    });
    // `username` / `password` et les options de connexion (qui portent des identifiants selon le
    // type) ne sortent pas : seul le type d'options est gardé.
    const datawarehouse = {
      ...pick(data, DATAWAREHOUSE_FIELDS),
      ...(data?.options ? { options: pick(data.options, ['type']) } : {}),
    };
    if (!args.include_tables) return { datawarehouse };
    const { data: tables } = await context.api.call<unknown>({
      method: 'GET',
      path: `${path}/tables`,
      query: pageQuery(args),
      accept: MEDIA.table,
    });
    return { datawarehouse, ...paged(items<unknown>(tables), 'tables', (table) => table) };
  },
});

/**
 * Les `LanguageType` que le moteur low-code sait produire (`LowCodeLanguages.SUPPORTED_MODES`). Polars et
 * DuckDB (2026-10-27) : exports générés et vérifiés, lancés dans l'image `polars-duckdb` (501
 * `runtime-image/polars-duckdb` au lancement tant que graal-api n'a pas cette image).
 */
export const LOWCODE_LANGUAGES = [
  'pandas',
  'pyspark',
  'dask',
  'flink',
  'beam',
  'java',
  'polars',
  'duckdb',
] as const;

const lowcodeShape = {
  dag: z
    .record(z.string(), z.unknown())
    .describe(
      'The low-code DAG, as exported by the console editor or stored in a lowcode job `definition` ' +
        '(object with `tasks`...). Never put credentials in it.',
    ),
  language: z.enum(LOWCODE_LANGUAGES).describe('Target language of the generated code.'),
};

/** Le DAG part en pièce multipart (schéma du contrat : `filename`), comme le fait la console. */
function dagForm(dag: Record<string, unknown>): FormData {
  const form = new FormData();
  form.append('filename', new Blob([JSON.stringify(dag)], { type: 'application/json' }), 'dag.json');
  return form;
}

async function codeCall(
  context: ToolContext,
  action: 'verify' | 'download',
  args: z.infer<z.ZodObject<typeof lowcodeShape>>,
) {
  if (!Array.isArray((args.dag as { tasks?: unknown }).tasks)) {
    throw new TypeError('`dag.tasks` must be an array: pass the DAG exported by the low-code editor.');
  }
  return context.api.bytes({
    method: 'POST',
    path: `/code?${action}`,
    query: { source: 'etl', destination: args.language },
    form: dagForm(args.dag),
    accept: '*/*',
  });
}

export const verifyLowcode = defineTool({
  name: 'verify_lowcode',
  title: 'Verify a low-code DAG',
  description:
    'Ask the low-code engine whether a DAG is valid for a target language, without running or saving ' +
    'anything. Returns `valid: true`, or `valid: false` with the reason given by the engine (unknown task, ' +
    'missing field, unsupported language...). Run it before `create_job` with type lowcode.',
  readOnly: true,
  inputShape: lowcodeShape,
  operations: [{ method: 'POST', path: '/code?verify', operationId: 'verifyCode' }],
  async run(context, args) {
    try {
      await codeCall(context, 'verify', args);
      return { valid: true, language: args.language };
    } catch (error) {
      // Un DAG refusé n'est pas une panne de l'outil : c'est sa réponse (400 INVALID_DEFINITION,
      // ou WRONG_TYPE_PARAMETER sur un langage que le moteur ne sait pas produire).
      if (
        error instanceof ApiError &&
        error.status >= 400 &&
        error.status < 500 &&
        error.status !== 401 &&
        error.status !== 403
      ) {
        const body = (error.body ?? {}) as { message?: string; code?: string };
        return {
          valid: false,
          language: args.language,
          code: error.code ?? null,
          reason: body.message ?? null,
        };
      }
      throw error;
    }
  },
});

export const generateLowcodeCode = defineTool({
  name: 'generate_lowcode_code',
  title: 'Generate code from a low-code DAG',
  description:
    'Translate a low-code DAG into source code (Pandas, PySpark, Dask, Flink, Beam, Java, Polars, or DuckDB SQL) with the low-code ' +
    'engine. Returns the files of the generated archive (the code and its requirements.txt or pom.xml) as ' +
    'text. Nothing is saved: upload the code with `upload_code` to use it in a job.',
  readOnly: true,
  inputShape: lowcodeShape,
  operations: [{ method: 'POST', path: '/code?download', operationId: 'downloadCode' }],
  async run(context, args) {
    const { bytes, response } = await codeCall(context, 'download', args);
    const archive = /filename="?([^";]+)"?/.exec(response.headers.get('Content-Disposition') ?? '')?.[1];
    const files = readZip(bytes).map((entry) =>
      entry.data
        ? { name: entry.name, ...fileContent(entry.data, 262_144) }
        : { name: entry.name, size_bytes: entry.size, skipped: entry.skipped },
    );
    return { language: args.language, archive: archive ?? null, total: files.length, files };
  },
});

export const dataReadTools = [
  readBucketFile,
  listDatawarehouses,
  getDatawarehouse,
  verifyLowcode,
  generateLowcodeCode,
];
