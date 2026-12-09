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
 * Cas du test de contrat pour la gouvernance du catalogue (2026-10-19, contrat 929e8437) :
 * synchronisation, snapshots, statistiques, aperçu, usages (501), facettes, recherche à facettes,
 * glossaire, et les éditions de gouvernance d'une table et d'une colonne. Les corps de requête
 * sortent des MÊMES encodeurs que les écrans (`catalog-governance.ts`, `glossary-forms.ts`).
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
const CONSO = `${ICEBERG}/conso_temperature`;

/** La table `conso_temperature` de la graine, telle que la fiche la lit (gouvernance comprise). */
const CONSO_SEED = {
  id: 'd5b0c3e2-8a4f-4b7e-9c21-000000000101',
  technical_name: 'conso_temperature',
  owner: { type: 'user' as const, id: 'usr_camille' },
  stewards: [{ type: 'group' as const, id: 'grp_data_team' }],
  tags: ['energie', 'mensuel', 'reporting'],
  glossary_terms: [
    { id: GLOSSARY_IDS.consommation, name: 'Consommation' },
    { id: GLOSSARY_IDS.region, name: 'Région' },
  ],
  certification: { status: 'certified' as const, note: 'Validée pour le reporting mensuel' },
};
const TERMS = [
  { id: GLOSSARY_IDS.consommation, name: 'Consommation' },
  { id: GLOSSARY_IDS.region, name: 'Région' },
  { id: GLOSSARY_IDS.pointLivraison, name: 'Point de livraison' },
];
const TMOY_SEED = {
  id: 'f-ice-conso_temperature-05',
  technical_name: 'tmoy',
  description: 'Température moyenne du mois, °C',
  classification: 'public' as const,
  tags: ['mesure'],
};
const TERM_SEED = {
  id: GLOSSARY_IDS.region,
  name: 'Région',
  description: 'Région administrative française, identifiée par son code INSEE.',
  synonyms: ['code INSEE région'],
  owner: { type: 'group' as const, id: 'grp_data_team' },
};

export function catalogueCases(): CatalogueCase[] {
  const governance = toJsonPatch(
    CONSO_SEED,
    toGovernancePayload(
      CONSO_SEED,
      {
        ...governanceDefaults(CONSO_SEED),
        owner: 'group:grp_dsi',
        tags: ['energie', 'mensuel', 'reporting', 'rte'],
        certification: 'deprecated',
        certificationNote: 'Remplacée par la v2',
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
      description: 'Température moyenne mensuelle, °C (Météo-France)',
      tags: ['mesure', 'meteo'],
    }),
  );
  const term = toJsonPatch(
    TERM_SEED,
    toGlossaryEditPayload(TERM_SEED, {
      ...glossaryDefaults(TERM_SEED),
      synonyms: ['code INSEE région', 'région administrative'],
    }),
  );
  return [
    // --- synchronisation -------------------------------------------------------------------
    {
      name: 'gouvernance : dernière synchronisation du catalogue iceberg',
      method: 'GET',
      path: '/layers/iceberg/synchronization',
      status: 200,
    },
    {
      name: 'gouvernance : une couche non synchronisée',
      method: 'GET',
      path: '/layers/raw/synchronization',
      status: 404,
    },
    {
      name: 'gouvernance : resynchroniser le catalogue iceberg',
      method: 'POST',
      path: '/layers/iceberg/synchronization',
      status: 200,
    },
    {
      name: 'gouvernance : resynchroniser une couche non synchronisée',
      method: 'POST',
      path: '/layers/raw/synchronization',
      status: 400,
    },
    // --- une table vue du moteur -------------------------------------------------------------
    { name: 'gouvernance : table iceberg (Table1 gouvernée)', method: 'GET', path: CONSO, status: 200 },
    {
      name: 'gouvernance : colonne iceberg (Field gouverné)',
      method: 'GET',
      path: `${CONSO}/fields/tmoy`,
      status: 200,
    },
    {
      name: 'gouvernance : snapshots d’une table',
      method: 'GET',
      path: `${CONSO}/snapshots`,
      query: 'limit=50',
      status: 200,
    },
    {
      name: 'gouvernance : snapshots d’une table sans moteur',
      method: 'GET',
      path: '/layers/raw/databases/energie_demo/tables/eco2mix/snapshots',
      query: 'limit=50',
      status: 400,
    },
    {
      name: 'gouvernance : snapshots d’une table disparue du moteur',
      method: 'GET',
      path: `${ICEBERG}/conso_2024_tmp/snapshots`,
      query: 'limit=50',
      status: 404,
    },
    {
      name: 'gouvernance : statistiques d’une table',
      method: 'GET',
      path: `${CONSO}/statistics`,
      status: 200,
    },
    {
      name: 'gouvernance : aperçu d’une table',
      method: 'GET',
      path: `${CONSO}/preview`,
      query: 'limit=100',
      status: 200,
    },
    {
      name: 'gouvernance : aperçu d’une table sans moteur',
      method: 'GET',
      path: '/layers/raw/databases/energie_demo/tables/eco2mix/preview',
      query: 'limit=100',
      status: 400,
    },
    {
      name: 'gouvernance : usages d’une table (fonction coupée)',
      method: 'GET',
      path: `${CONSO}/usage`,
      status: 501,
    },
    // --- recherche --------------------------------------------------------------------------
    {
      name: 'gouvernance : rechercher avec facettes',
      method: 'GET',
      path: '/tables',
      query: 'search=conso&certification=certified&limit=50',
      status: 200,
    },
    {
      name: 'gouvernance : rechercher par colonne, tables disparues comprises',
      method: 'GET',
      path: '/tables',
      query: 'column=code_insee&include_dropped=true&limit=50',
      status: 200,
    },
    {
      name: 'gouvernance : facettes d’une recherche',
      method: 'GET',
      path: '/tables/facets',
      query: 'search=temp',
      status: 200,
    },
    {
      name: 'gouvernance : facettes filtrées par classification',
      method: 'GET',
      path: '/tables/facets',
      query: 'classification=pii&layer=iceberg',
      status: 200,
    },
    // --- éditions de gouvernance -------------------------------------------------------------
    {
      name: 'gouvernance : éditer propriétaire, tags, certification et glossaire d’une table',
      method: 'PATCH',
      path: CONSO,
      body: governance,
      contentType: PATCH,
      status: 200,
    },
    // Un tag invalide rend 400 au mock (`catalogue-db.ts#normalize`), mais `updateTable` déclare un 400
    // SANS corps au contrat : le cas n'est pas validable ici, le formulaire refuse ce tag avant l'envoi.
    {
      name: 'gouvernance : éditer classification, description et tags d’une colonne',
      method: 'PATCH',
      path: `${CONSO}/fields/tmoy`,
      body: field,
      contentType: PATCH,
      status: 200,
    },
    // --- glossaire --------------------------------------------------------------------------
    {
      name: 'glossaire : les termes',
      method: 'GET',
      path: '/glossary/terms',
      query: 'limit=500',
      status: 200,
    },
    {
      name: 'glossaire : recherche',
      method: 'GET',
      path: '/glossary/terms',
      query: 'search=pdl&limit=500',
      status: 200,
    },
    {
      name: 'glossaire : créer un terme',
      method: 'POST',
      path: '/glossary/terms',
      body: toGlossaryInput({
        ...glossaryDefaults(),
        name: 'Puissance souscrite',
        description: 'Puissance maximale du contrat, kVA.',
        synonyms: ['PS'],
        owner: 'user:usr_camille',
      }),
      contentType: vnd('glossaryterm'),
      status: 201,
    },
    {
      name: 'glossaire : un nom déjà pris',
      method: 'POST',
      path: '/glossary/terms',
      body: toGlossaryInput({ ...glossaryDefaults(), name: 'consommation' }),
      contentType: vnd('glossaryterm'),
      status: 409,
    },
    {
      name: 'glossaire : un terme',
      method: 'GET',
      path: `/glossary/terms/${GLOSSARY_IDS.region}`,
      status: 200,
    },
    { name: 'glossaire : un terme inconnu', method: 'GET', path: '/glossary/terms/gls_inconnu', status: 404 },
    {
      name: 'glossaire : éditer un terme',
      method: 'PATCH',
      path: `/glossary/terms/${GLOSSARY_IDS.region}`,
      body: term,
      contentType: PATCH,
      status: 200,
    },
    {
      name: 'glossaire : supprimer un terme',
      method: 'DELETE',
      path: `/glossary/terms/${GLOSSARY_IDS.pointLivraison}`,
      status: 202,
    },
    {
      name: 'glossaire : actifs liés à un terme',
      method: 'GET',
      path: `/glossary/terms/${GLOSSARY_IDS.consommation}/assets`,
      status: 200,
    },
  ];
}
