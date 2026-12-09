// SPDX-License-Identifier: Apache-2.0
import { forceScimMode } from './scim-handlers';

/**
 * Cas du test de contrat de l'administration SCIM (ADR 0121, §6), ajoutés à `CASES` par `handlers.contract.test.ts`.
 * Chaque handler de `scim-handlers.ts` y est exercé ; le corps du `PUT` est celui qu'envoie l'écran (`scim-api.ts`),
 * validé contre `ScimConfigurationUpdate`.
 */
export type ScimCase = {
  name: string;
  method: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE';
  path: string;
  body?: unknown;
  contentType?: string;
  tenant?: string;
  setup?: () => void;
  status: number;
};

const JSON_TYPE = 'application/json';

export function scimCases(): ScimCase[] {
  return [
    { name: 'SCIM : configuration armée', method: 'GET', path: '/scim/configuration', status: 200 },
    {
      name: 'SCIM : sans configuration (non armé)',
      method: 'GET',
      path: '/scim/configuration',
      tenant: 'graal-admin',
      status: 200,
    },
    {
      name: 'SCIM : coupé sur l’installation (501)',
      method: 'GET',
      path: '/scim/configuration',
      setup: () => forceScimMode('off'),
      status: 501,
    },
    {
      name: 'SCIM : choisir l’IdP de liaison',
      method: 'PUT',
      path: '/scim/configuration',
      body: { identity_provider_id: 'idp_entra' },
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'SCIM : aucun IdP de liaison',
      method: 'PUT',
      path: '/scim/configuration',
      body: { identity_provider_id: null },
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'SCIM : une fédération Active Directory ne se lie pas (400)',
      method: 'PUT',
      path: '/scim/configuration',
      body: { identity_provider_id: 'idp_annuaire_ad' },
      contentType: JSON_TYPE,
      status: 400,
    },
    {
      name: 'SCIM : créer le jeton',
      method: 'POST',
      path: '/scim/configuration/token',
      setup: () => forceScimMode('disarmed'),
      status: 200,
    },
    { name: 'SCIM : faire tourner le jeton', method: 'POST', path: '/scim/configuration/token', status: 200 },
    { name: 'SCIM : désarmer', method: 'DELETE', path: '/scim/configuration', status: 204 },
  ];
}
