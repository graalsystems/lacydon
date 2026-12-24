// SPDX-License-Identifier: Apache-2.0
import { defineConfig } from 'orval';

/**
 * The 8 operations of the contract whose 200 response is `type: string, format: binary`
 * (7 until C7 of 2026-09-28, which added `/data?download` to the contract).
 * The MSW mock generator cannot make a `Blob`: it emits
 * `export const getXxxResponseMock = (): Blob => ({})`, that is one TS2740 error per operation
 * (see docs/design/spikes.md, spike a). With `mock.data`, orval inlines the expression
 * as is **and removes the return annotation** — the errors disappear
 * without `@ts-expect-error` and without losing the mocks.
 *
 * `MockData` is typed `Record<string, unknown>` on the orval side (only objects are
 * expected): the cast is the price to pay for a binary response.
 */
const BINARY_RESPONSE_OPERATIONS = [
  'downloadFile', // GET /buckets/{bucketId}/data?download
  'downloadTenantDataFile', // GET /data?download
  'downloadInvoiceById', // GET /invoices/{invoiceId}?download
  'createSepaDirectDebits', // POST /sepa/direct-debits (pain.008.001.08, L01 vague 2)
  'downloadLibrary', // GET /libraries/{libraryId}
  'downloadModel', // GET /models/{modelId}/versions/{versionId}/data
  'findBannerByProjectId', // GET /projects/{projectId}/banner
  'getFile', // GET /projects/{p}/jobs/{j}/runs/{r}/files/{path}
  'findSecretDataById', // GET /secrets/{secretId}?data
  'downloadManagedKdcKeytab', // GET /kerberos/kdc/principals/{principalId}/keytab (lot KG1; missing here until KG2c)
  'relayKdcProxyMessage', // POST /kerberos/kdcproxy/{proxyId} (MS-KKDCP, application/kerberos, lot KG2c)
] as const;

const blobMockData = (() => new Blob([])) as unknown as () => Record<string, unknown>;

const binaryMockOverrides = Object.fromEntries(
  BINARY_RESPONSE_OPERATIONS.map((operationId) => [operationId, { mock: { data: blobMockData } }]),
);

/**
 * `POST /sessions` (`CreateSession`, ADR 0042 §5) answers a `Session` in `vnd…session+json` AND a free-form
 * body (`schema: {}`, inherited from the engine) in `application/json`: orval then types the mock
 * `Session | unknown`, and the spread of `overrideResponse` no longer compiles (TS2322, TS2698). Same remedy
 * as for the binaries: a fixed mock, inlined as is.
 */
const sessionMockData = (() => ({
  id: 'ses_mock',
  name: 'exploration',
  status: 'running',
})) as unknown as () => Record<string, unknown>;

const operationOverrides = {
  ...binaryMockOverrides,
  CreateSession: { mock: { data: sessionMockData } },
};

/**
 * Spike J1 — generation of the REST client from the frozen contract (`contract/merged.yaml`).
 * Conclusions and limits: `docs/design/spikes.md`.
 *
 * `pnpm -C web/packages/api generate` — the output (`src/generated/`) is gitignored:
 * it is regenerated at each change of the contract.
 */
export default defineConfig({
  graal: {
    input: {
      target: './contract/merged.yaml',
      // merged.yaml points to common-v100.yaml: orval refuses external $refs by default.
      parserOptions: { externalRefs: { allow: ['common-v100.yaml'] } },
      override: { transformer: './orval/strip-x-tenant.js' },
    },
    output: {
      mode: 'tags-split',
      target: './src/generated/endpoints.ts',
      // `schemas` must not be called "model": the contract has a `model` tag, and
      // src/generated/model/model.ts would then hide the schema barrel (real collision).
      schemas: './src/generated/schemas',
      client: 'react-query',
      httpClient: 'fetch',
      clean: true,
      mock: { generators: [{ type: 'msw' }] },
      override: {
        mutator: { path: './src/orval-fetch.ts', name: 'customFetch' },
        query: { useQuery: true, signal: true, version: 5 },
        operations: operationOverrides,
      },
    },
  },
  // Zod schemas (validation of responses / forms), generated from the same contract.
  graalZod: {
    input: {
      target: './contract/merged.yaml',
      parserOptions: { externalRefs: { allow: ['common-v100.yaml'] } },
      override: { transformer: './orval/strip-x-tenant.js' },
    },
    output: {
      mode: 'tags-split',
      target: './src/generated-zod/endpoints.ts',
      client: 'zod',
      clean: true,
    },
  },
});
