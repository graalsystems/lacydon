// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import {
  fieldGovernanceDefaults,
  governanceDefaults,
  toFieldGovernancePayload,
  toGovernancePayload,
} from '@/features/data/catalog/catalog-governance';
import {
  glossaryDefaults,
  toGlossaryEditPayload,
  toGlossaryInput,
} from '@/features/data/catalog/glossary-forms';
import { GLOSSARY_IDS, ICEBERG_NAMESPACE } from './data-db';

/**
 * Contract test cases for catalog governance (2026-10-19, contract 929e8437):
 * synchronization, snapshots, statistics, preview, usages (501), facets, faceted search,
 * glossary, and the governance edits of a table and a column. The request bodies
 * come from the SAME encoders as the screens (`catalog-governance.ts`, `glossary-forms.ts`).
 */
export type CatalogueCase = {
  name: string;
  method: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE';
  path: string;
  query?: string;
  body?: unknown;
  contentType?: string;
  status: number;
};

const PATCH = 'application/json-patch+json';
const vnd = (resource: string) => `application/vnd.graal.systems.v1.${resource}+json`;
const ICEBERG = `/layers/iceberg/databases/${ICEBERG_NAMESPACE}/tables`;
const CONSUMPTION_PATH = `${ICEBERG}/conso_temperature`;

/** The seed's `conso_temperature` table, as the sheet reads it (governance included). */
const CONSUMPTION_SEED = {
  id: 'd5b0c3e2-8a4f-4b7e-9c21-000000000101',
  technical_name: 'conso_temperature',
  owner: { type: 'user' as const, id: 'usr_camille' },
  stewards: [{ type: 'group' as const, id: 'grp_data_team' }],
  tags: ['energie', 'monthly', 'reporting'],
  glossary_terms: [
    { id: GLOSSARY_IDS.consumption, name: 'Consommation' },
    { id: GLOSSARY_IDS.region, name: 'Région' },
  ],
  certification: { status: 'certified' as const, note: 'Approved for monthly reporting' },
};
const TERMS = [
  { id: GLOSSARY_IDS.consumption, name: 'Consommation' },
  { id: GLOSSARY_IDS.region, name: 'Région' },
  { id: GLOSSARY_IDS.deliveryPoint, name: 'Point de livraison' },
];
const TMOY_SEED = {
  id: 'f-ice-conso_temperature-05',
  technical_name: 'tmoy',
  description: 'Average temperature of the month, °C',
  classification: 'public' as const,
  tags: ['measure'],
};
const TERM_SEED = {
  id: GLOSSARY_IDS.region,
  name: 'Région',
  description: 'French administrative region, identified by its INSEE code.',
  synonyms: ['region INSEE code'],
  owner: { type: 'group' as const, id: 'grp_data_team' },
};

export function catalogueCases(): CatalogueCase[] {
  const governance = toJsonPatch(
    CONSUMPTION_SEED,
    toGovernancePayload(
      CONSUMPTION_SEED,
      {
        ...governanceDefaults(CONSUMPTION_SEED),
        owner: 'group:grp_dsi',
        tags: ['energie', 'monthly', 'reporting', 'rte'],
        certification: 'deprecated',
        certificationNote: 'Replaced by v2',
        glossary: ['Consommation', 'Région', 'Point de livraison'],
      },
      TERMS,
    ),
  );
  const field = toJsonPatch(
    TMOY_SEED,
    toFieldGovernancePayload(TMOY_SEED, {
      ...fieldGovernanceDefaults(TMOY_SEED),
      classification: 'internal',
      description: 'Monthly average temperature, °C (Météo-France)',
      tags: ['measure', 'meteo'],
    }),
  );
  const term = toJsonPatch(
    TERM_SEED,
    toGlossaryEditPayload(TERM_SEED, {
      ...glossaryDefaults(TERM_SEED),
      synonyms: ['region INSEE code', 'administrative region'],
    }),
  );
  return [
    // --- synchronisation -------------------------------------------------------------------
    {
      name: 'governance: last synchronization of the iceberg catalog',
      method: 'GET',
      path: '/layers/iceberg/synchronization',
      status: 200,
    },
    {
      name: 'governance: a layer not synchronized',
      method: 'GET',
      path: '/layers/raw/synchronization',
      status: 404,
    },
    {
      name: 'governance: resynchronize the iceberg catalog',
      method: 'POST',
      path: '/layers/iceberg/synchronization',
      status: 200,
    },
    {
      name: 'governance: resynchronize a layer not synchronized',
      method: 'POST',
      path: '/layers/raw/synchronization',
      status: 400,
    },
    // --- a table as seen by the engine -------------------------------------------------------
    {
      name: 'governance: iceberg table (governed Table1)',
      method: 'GET',
      path: CONSUMPTION_PATH,
      status: 200,
    },
    {
      name: 'governance: iceberg column (governed Field)',
      method: 'GET',
      path: `${CONSUMPTION_PATH}/fields/tmoy`,
      status: 200,
    },
    {
      name: 'governance: snapshots of a table',
      method: 'GET',
      path: `${CONSUMPTION_PATH}/snapshots`,
      query: 'limit=50',
      status: 200,
    },
    {
      name: 'governance: snapshots of a table without an engine',
      method: 'GET',
      path: '/layers/raw/databases/energie_demo/tables/eco2mix/snapshots',
      query: 'limit=50',
      status: 400,
    },
    {
      name: 'governance: snapshots of a table gone from the engine',
      method: 'GET',
      path: `${ICEBERG}/conso_2024_tmp/snapshots`,
      query: 'limit=50',
      status: 404,
    },
    {
      name: 'governance: statistics of a table',
      method: 'GET',
      path: `${CONSUMPTION_PATH}/statistics`,
      status: 200,
    },
    {
      name: 'governance: maintenances of a table',
      method: 'GET',
      path: `${CONSUMPTION_PATH}/maintenance`,
      status: 200,
    },
    {
      name: 'governance: ask for the maintenance of a table',
      method: 'POST',
      path: `${CONSUMPTION_PATH}/maintenance`,
      body: { operations: ['optimize', 'expire_snapshots'], retention_days: 7 },
      status: 202,
    },
    {
      name: 'governance: cancel a maintenance nobody asked for',
      method: 'DELETE',
      path: `${CONSUMPTION_PATH}/maintenance/mnt_unknown`,
      status: 404,
    },
    {
      name: 'governance: preview of a table',
      method: 'GET',
      path: `${CONSUMPTION_PATH}/preview`,
      query: 'limit=100',
      status: 200,
    },
    {
      name: 'governance: preview of a table without an engine',
      method: 'GET',
      path: '/layers/raw/databases/energie_demo/tables/eco2mix/preview',
      query: 'limit=100',
      status: 400,
    },
    {
      name: 'governance: usages of a table (feature disabled)',
      method: 'GET',
      path: `${CONSUMPTION_PATH}/usage`,
      status: 501,
    },
    // --- search --------------------------------------------------------------------------
    {
      name: 'governance: search with facets',
      method: 'GET',
      path: '/tables',
      query: 'search=conso&certification=certified&limit=50',
      status: 200,
    },
    {
      name: 'governance: search by column, dropped tables included',
      method: 'GET',
      path: '/tables',
      query: 'column=code_insee&include_dropped=true&limit=50',
      status: 200,
    },
    {
      name: 'governance: facets of a search',
      method: 'GET',
      path: '/tables/facets',
      query: 'search=temp',
      status: 200,
    },
    {
      name: 'governance: facets filtered by classification',
      method: 'GET',
      path: '/tables/facets',
      query: 'classification=pii&layer=iceberg',
      status: 200,
    },
    // --- governance edits --------------------------------------------------------------------
    {
      name: 'governance: edit owner, tags, certification and glossary of a table',
      method: 'PATCH',
      path: CONSUMPTION_PATH,
      body: governance,
      contentType: PATCH,
      status: 200,
    },
    // An invalid tag returns 400 in the mock (`catalog-db.ts#normalize`), but `updateTable` declares a 400
    // WITHOUT a body in the contract: the case cannot be validated here, the form refuses that tag before sending.
    {
      name: 'governance: edit classification, description and tags of a column',
      method: 'PATCH',
      path: `${CONSUMPTION_PATH}/fields/tmoy`,
      body: field,
      contentType: PATCH,
      status: 200,
    },
    // --- glossary --------------------------------------------------------------------------
    {
      name: 'glossary: the terms',
      method: 'GET',
      path: '/glossary/terms',
      query: 'limit=500',
      status: 200,
    },
    {
      name: 'glossary: search',
      method: 'GET',
      path: '/glossary/terms',
      query: 'search=pdl&limit=500',
      status: 200,
    },
    {
      name: 'glossary: create a term',
      method: 'POST',
      path: '/glossary/terms',
      body: toGlossaryInput({
        ...glossaryDefaults(),
        name: 'Subscribed power',
        description: 'Maximum power of the contract, kVA.',
        synonyms: ['PS'],
        owner: 'user:usr_camille',
      }),
      contentType: vnd('glossaryterm'),
      status: 201,
    },
    {
      name: 'glossary: a name already taken',
      method: 'POST',
      path: '/glossary/terms',
      body: toGlossaryInput({ ...glossaryDefaults(), name: 'consommation' }),
      contentType: vnd('glossaryterm'),
      status: 409,
    },
    {
      name: 'glossary: a term',
      method: 'GET',
      path: `/glossary/terms/${GLOSSARY_IDS.region}`,
      status: 200,
    },
    { name: 'glossary: an unknown term', method: 'GET', path: '/glossary/terms/gls_unknown', status: 404 },
    {
      name: 'glossary: edit a term',
      method: 'PATCH',
      path: `/glossary/terms/${GLOSSARY_IDS.region}`,
      body: term,
      contentType: PATCH,
      status: 200,
    },
    {
      name: 'glossary: delete a term',
      method: 'DELETE',
      path: `/glossary/terms/${GLOSSARY_IDS.deliveryPoint}`,
      status: 202,
    },
    {
      name: 'glossary: assets linked to a term',
      method: 'GET',
      path: `/glossary/terms/${GLOSSARY_IDS.consumption}/assets`,
      status: 200,
    },
  ];
}
