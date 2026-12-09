// SPDX-License-Identifier: Apache-2.0
import { defineConfig } from 'orval';

/**
 * Les 8 opérations du contrat dont la réponse 200 est `type: string, format: binary`
 * (7 jusqu'au C7 du 2026-09-28, qui a ajouté `/data?download` au contrat).
 * Le générateur de mocks MSW ne sait pas fabriquer de `Blob` : il émet
 * `export const getXxxResponseMock = (): Blob => ({})`, soit une erreur TS2740 par opération
 * (cf. docs/design/spikes.md, spike a). Avec `mock.data`, orval inline l'expression
 * telle quelle **et supprime l'annotation de retour** — les erreurs disparaissent
 * sans `@ts-expect-error` et sans perdre les mocks.
 *
 * `MockData` est typé `Record<string, unknown>` côté orval (seuls les objets sont
 * prévus) : le cast est le prix à payer pour une réponse binaire.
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
  'downloadManagedKdcKeytab', // GET /kerberos/kdc/principals/{principalId}/keytab (lot KG1 ; absent d'ici jusqu'à KG2c)
  'relayKdcProxyMessage', // POST /kerberos/kdcproxy/{proxyId} (MS-KKDCP, application/kerberos, lot KG2c)
] as const;

const blobMockData = (() => new Blob([])) as unknown as () => Record<string, unknown>;

const binaryMockOverrides = Object.fromEntries(
  BINARY_RESPONSE_OPERATIONS.map((operationId) => [operationId, { mock: { data: blobMockData } }]),
);

/**
 * `POST /sessions` (`CreateSession`, ADR 0042 §5) répond un `Session` en `vnd…session+json` ET un corps
 * libre (`schema: {}`, hérité du moteur) en `application/json` : orval type alors le mock
 * `Session | unknown`, et le spread de `overrideResponse` ne compile plus (TS2322, TS2698). Même remède
 * que pour les binaires : un mock fixe, inliné tel quel.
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
 * Spike J1 — génération du client REST depuis le contrat figé (`contract/merged.yaml`).
 * Conclusions et limites : `docs/design/spikes.md`.
 *
 * `pnpm -C web/packages/api generate` — la sortie (`src/generated/`) est gitignorée :
 * elle se régénère à chaque évolution du contrat.
 */
export default defineConfig({
  graal: {
    input: {
      target: './contract/merged.yaml',
      // merged.yaml pointe sur common-v100.yaml : orval refuse les $ref externes par défaut.
      parserOptions: { externalRefs: { allow: ['common-v100.yaml'] } },
      override: { transformer: './orval/strip-x-tenant.js' },
    },
    output: {
      mode: 'tags-split',
      target: './src/generated/endpoints.ts',
      // `schemas` ne doit pas s'appeler « model » : le contrat a un tag `model`, et
      // src/generated/model/model.ts masquerait alors le baril de schémas (collision réelle).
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
  // Schémas zod (validation des réponses / des formulaires), générés depuis le même contrat.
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
