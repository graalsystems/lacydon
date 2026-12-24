// SPDX-License-Identifier: Apache-2.0
import { demoKerberos, seedKerberos } from './kerberos-handlers';

/**
 * Contract test cases of the managed Kerberos KDC (ADR 0114, KG2e), added to `CASES` by
 * `handlers.contract.test.ts`. Each handler of `kerberos-handlers.ts` is exercised there; the request bodies are
 * those the screen sends (`kerberos-api.ts`) and are validated against `ManagedKdcRequest`, `ManagedKdcUpdate`,
 * `KerberosPrincipalRequest`.
 */
export type KerberosCase = {
  name: string;
  method: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE';
  path: string;
  query?: string;
  body?: unknown;
  contentType?: string;
  accept?: string;
  tenant?: string;
  setup?: () => void;
  status: number;
};

const JSON_TYPE = 'application/json';
const TENANT = 'energie-demo';
const withKdc =
  (ssoUsers = true) =>
  () =>
    seedKerberos(TENANT, demoKerberos(ssoUsers));

export function kerberosCases(): KerberosCase[] {
  return [
    { name: 'managed KDC: state', method: 'GET', path: '/kerberos/kdc', setup: withKdc(), status: 200 },
    { name: 'managed KDC: none', method: 'GET', path: '/kerberos/kdc', status: 404 },
    {
      name: 'managed KDC: create on a private and trusted infrastructure',
      method: 'POST',
      path: '/kerberos/kdc',
      tenant: 'graal-admin',
      body: { infrastructure_id: 'inf_private_warehouses', realm: 'GRAAL-ADMIN.GRAAL' },
      contentType: JSON_TYPE,
      status: 201,
    },
    {
      name: 'managed KDC: create on the runs namespace (explicit refusal)',
      method: 'POST',
      path: '/kerberos/kdc',
      tenant: 'graal-admin',
      body: { infrastructure_id: 'inf_private_execution' },
      contentType: JSON_TYPE,
      status: 400,
    },
    {
      name: 'managed KDC: already there',
      method: 'POST',
      path: '/kerberos/kdc',
      body: { infrastructure_id: 'inf_kerberos_energie' },
      contentType: JSON_TYPE,
      setup: withKdc(),
      status: 409,
    },
    {
      name: 'managed KDC: open tickets via SSO',
      method: 'PATCH',
      path: '/kerberos/kdc',
      body: { sso_users: true },
      contentType: JSON_TYPE,
      setup: withKdc(false),
      status: 200,
    },
    {
      // Deliberately off-schema (a field other than `sso_users`): no `contentType`, the body is not validated.
      name: 'managed KDC: PATCH of another field (explicit refusal)',
      method: 'PATCH',
      path: '/kerberos/kdc',
      body: { sso_users: true, realm: 'OTHER.GRAAL' },
      setup: withKdc(),
      status: 400,
    },
    { name: 'managed KDC: delete', method: 'DELETE', path: '/kerberos/kdc', setup: withKdc(), status: 204 },
    {
      name: 'Kerberos: configuration of the user’s workstation',
      method: 'GET',
      path: '/kerberos/kdc/me/client-config',
      setup: withKdc(),
      status: 200,
    },
    {
      name: 'Kerberos: workstation configuration, SSO closed',
      method: 'GET',
      path: '/kerberos/kdc/me/client-config',
      setup: withKdc(false),
      status: 409,
    },
    {
      name: 'Kerberos: workstation configuration, no KDC',
      method: 'GET',
      path: '/kerberos/kdc/me/client-config',
      status: 404,
    },
    {
      name: 'managed KDC: principals',
      method: 'GET',
      path: '/kerberos/kdc/principals',
      setup: withKdc(),
      status: 200,
    },
    {
      name: 'managed KDC: principals, revoked ones included (KG2c)',
      method: 'GET',
      path: '/kerberos/kdc/principals',
      query: 'include_retired=true',
      setup: () => {
        const seeded = demoKerberos();
        seeded.principals = seeded.principals.map((principal) =>
          principal.id === 'kp_yanis' ? { ...principal, retired: true } : principal,
        );
        seedKerberos(TENANT, seeded);
      },
      status: 200,
    },
    {
      name: 'managed KDC: restore a revoked member (KG2c)',
      method: 'POST',
      path: '/kerberos/kdc/principals/kp_yanis/restore',
      setup: () => {
        const seeded = demoKerberos();
        seeded.principals = seeded.principals.map((principal) =>
          principal.id === 'kp_yanis' ? { ...principal, retired: true } : principal,
        );
        seedKerberos(TENANT, seeded);
      },
      status: 200,
    },
    {
      name: 'managed KDC: restore a run (explicit refusal)',
      method: 'POST',
      path: '/kerberos/kdc/principals/kp_run/restore',
      setup: withKdc(),
      status: 400,
    },
    {
      name: 'managed KDC: declare a service principal',
      method: 'POST',
      path: '/kerberos/kdc/principals',
      body: { name: 'nn/namenode.energie.internal' },
      contentType: JSON_TYPE,
      setup: withKdc(),
      status: 201,
    },
    {
      name: 'managed KDC: reserved service principal',
      method: 'POST',
      path: '/kerberos/kdc/principals',
      body: { name: 'krbtgt/ENERGIE-DEMO.GRAAL' },
      contentType: JSON_TYPE,
      setup: withKdc(),
      status: 400,
    },
    {
      name: 'managed KDC: revoke a user',
      method: 'DELETE',
      path: '/kerberos/kdc/principals/kp_yanis',
      setup: withKdc(),
      status: 204,
    },
    {
      name: 'managed KDC: unknown principal',
      method: 'DELETE',
      path: '/kerberos/kdc/principals/kp_unknown',
      setup: withKdc(),
      status: 404,
    },
    {
      name: 'managed KDC: new key for a service',
      method: 'POST',
      path: '/kerberos/kdc/principals/kp_hive/rotate',
      setup: withKdc(),
      status: 200,
    },
    {
      name: 'managed KDC: keytab of a service',
      method: 'GET',
      path: '/kerberos/kdc/principals/kp_hive/keytab',
      accept: 'application/octet-stream',
      setup: withKdc(),
      status: 200,
    },
    {
      name: 'managed KDC: keytab of a run (never)',
      method: 'GET',
      path: '/kerberos/kdc/principals/kp_run/keytab',
      accept: 'application/octet-stream',
      setup: withKdc(),
      status: 400,
    },
  ];
}
