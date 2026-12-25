// SPDX-License-Identifier: Apache-2.0
/**
 * Contract test cases of MANAGED warehouses (ADR 0100, 2026-10-28): create a PostgreSQL, MySQL or
 * MariaDB database on a trusted, private infrastructure of the tenant, start it, stop it, restart a dedicated
 * Trino, delete it with or without its volume; and the explicit refusals (infrastructure refused, missing parameter, unreadable
 * purge).
 * Each response AND each request body is validated against `merged.yaml` by `handlers.contract.test.ts`.
 */
export type ManagedWarehouseCase = {
  name: string;
  method: 'POST' | 'DELETE';
  path: string;
  query?: string;
  body?: unknown;
  contentType?: string;
  tenant?: string;
  status: number;
};

const TENANT = 'graal-admin';

/**
 * Deviations OF THE CONTRACT (the mock follows the backend), same rule as `CONTRACT_DEFECTS`. Empty since
 * ADR 0100 lot 2 (2026-10-28): `createDataWarehouse` now declares the `Error` body of its 400 (and its 501),
 * the four explicit refusals below are validated against the real schema.
 */
export const MANAGED_WAREHOUSE_CONTRACT_DEFECTS: Record<string, { proof: string; symptom: string }> = {};
const MANAGED = 'dwh_pg_managed';
const TRINO = 'dwh_trino_conso';
const vnd = (resource: string) => `application/vnd.graal.systems.v1.${resource}+json`;

const managedBody = (infrastructureId: string, options: Record<string, unknown> = {}) => ({
  name: 'analytics',
  type: 'managed',
  infrastructure_id: infrastructureId,
  options: {
    type: 'postgresql',
    database: 'analytics',
    instance_type: 'Standard_General_D4_v1',
    storage_size: '10Gi',
    storage_class: 'csi-rbd-sc',
    ...options,
  },
});

export function managedWarehouseCases(): ManagedWarehouseCase[] {
  return [
    {
      name: 'G create a managed PostgreSQL database',
      method: 'POST',
      path: '/datawarehouses',
      body: managedBody('inf_private_warehouses'),
      contentType: vnd('datawarehouse'),
      tenant: TENANT,
      status: 201,
    },
    {
      name: 'G create a managed MariaDB database',
      method: 'POST',
      path: '/datawarehouses',
      body: managedBody('inf_private_warehouses', { type: 'mariadb', storage_size: '5Gi' }),
      contentType: vnd('datawarehouse'),
      tenant: TENANT,
      status: 201,
    },
    {
      name: 'G create a dedicated Trino (ADR 0104)',
      method: 'POST',
      path: '/datawarehouses',
      body: {
        name: 'conso-sql',
        type: 'managed',
        infrastructure_id: 'inf_private_warehouses',
        options: { type: 'trino', instance_type: 'Standard_General_D4_v1' },
      },
      contentType: vnd('datawarehouse'),
      tenant: TENANT,
      status: 201,
    },
    {
      name: 'G managed database on the runs namespace → 400 INFRASTRUCTURE_WORKLOAD_UNSUPPORTED',
      method: 'POST',
      path: '/datawarehouses',
      body: managedBody('inf_private_execution'),
      contentType: vnd('datawarehouse'),
      tenant: TENANT,
      status: 400,
    },
    {
      name: 'G managed database on a shared infrastructure → 400',
      method: 'POST',
      path: '/datawarehouses',
      body: managedBody('inf_graal_run'),
      contentType: vnd('datawarehouse'),
      status: 400,
    },
    {
      name: 'G managed database without a storage class → 400 MISSING_PARAMETER',
      method: 'POST',
      path: '/datawarehouses',
      body: managedBody('inf_private_warehouses', { storage_class: '' }),
      contentType: vnd('datawarehouse'),
      tenant: TENANT,
      status: 400,
    },
    {
      name: 'G managed database on an unknown infrastructure → 400 INFRASTRUCTURE_NOT_FOUND',
      method: 'POST',
      path: '/datawarehouses',
      body: managedBody('inf_unknown'),
      contentType: vnd('datawarehouse'),
      tenant: TENANT,
      status: 400,
    },
    {
      name: 'G start a managed database',
      method: 'POST',
      path: `/datawarehouses/${MANAGED}/start`,
      status: 202,
    },
    {
      name: 'G stop a managed database',
      method: 'POST',
      path: `/datawarehouses/${MANAGED}/stop`,
      status: 202,
    },
    {
      name: 'G start a Trino schema → 400 DATAWAREHOUSE_INVALID',
      method: 'POST',
      path: `/datawarehouses/${TRINO}/start`,
      status: 400,
    },
    {
      name: 'G stop an unknown warehouse → 404',
      method: 'POST',
      path: '/datawarehouses/dwh_unknown/stop',
      status: 404,
    },
    {
      name: 'G restart a managed database → 400, a dedicated Trino only',
      method: 'POST',
      path: `/datawarehouses/${MANAGED}/rotate`,
      status: 400,
    },
    {
      name: 'G restart an unknown warehouse → 404',
      method: 'POST',
      path: '/datawarehouses/dwh_unknown/rotate',
      status: 404,
    },
    {
      name: 'G delete a managed database and its volume',
      method: 'DELETE',
      path: `/datawarehouses/${MANAGED}`,
      query: 'purge=true',
      status: 202,
    },
    {
      name: 'G delete a managed database, keeping the volume',
      method: 'DELETE',
      path: `/datawarehouses/${MANAGED}`,
      query: 'purge=false',
      status: 202,
    },
  ];
}
