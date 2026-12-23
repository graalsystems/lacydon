// SPDX-License-Identifier: Apache-2.0
import { forceScimMode } from './scim-handlers';

/**
 * Contract test cases of SCIM administration (ADR 0121, §6), added to `CASES` by `handlers.contract.test.ts`.
 * Each handler of `scim-handlers.ts` is exercised there; the `PUT` body is the one the screen sends
 * (`scim-api.ts`), validated against `ScimConfigurationUpdate`.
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
    { name: 'SCIM: armed configuration', method: 'GET', path: '/scim/configuration', status: 200 },
    {
      name: 'SCIM: no configuration (not armed)',
      method: 'GET',
      path: '/scim/configuration',
      tenant: 'graal-admin',
      status: 200,
    },
    {
      name: 'SCIM: disabled on the installation (501)',
      method: 'GET',
      path: '/scim/configuration',
      setup: () => forceScimMode('off'),
      status: 501,
    },
    {
      name: 'SCIM: choose the linking IdP',
      method: 'PUT',
      path: '/scim/configuration',
      body: { identity_provider_id: 'idp_entra' },
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'SCIM: no linking IdP',
      method: 'PUT',
      path: '/scim/configuration',
      body: { identity_provider_id: null },
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'SCIM: an Active Directory federation cannot be linked (400)',
      method: 'PUT',
      path: '/scim/configuration',
      body: { identity_provider_id: 'idp_directory_ad' },
      contentType: JSON_TYPE,
      status: 400,
    },
    {
      name: 'SCIM: create the token',
      method: 'POST',
      path: '/scim/configuration/token',
      setup: () => forceScimMode('disarmed'),
      status: 200,
    },
    { name: 'SCIM: rotate the token', method: 'POST', path: '/scim/configuration/token', status: 200 },
    { name: 'SCIM: disarm', method: 'DELETE', path: '/scim/configuration', status: 204 },
  ];
}
