// SPDX-License-Identifier: Apache-2.0
/**
 * Cas du test de contrat des entrepôts GÉRÉS (ADR 0100, 2026-10-28) : créer une base PostgreSQL, MySQL ou
 * MariaDB sur une infrastructure fiable et privée du locataire, la démarrer, l'arrêter, la supprimer avec
 * ou sans son volume ; et les refus nommés (infrastructure refusée, paramètre manquant, purge illisible).
 * Chaque réponse ET chaque corps de requête sont validés contre `merged.yaml` par `handlers.contract.test.ts`.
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
 * Écarts DU CONTRAT (le mock suit le backend), même règle que `CONTRACT_DEFECTS`. Vide depuis l'ADR 0100
 * lot 2 (2026-10-28) : `createDataWarehouse` déclare désormais le corps `Error` de son 400 (et son 501),
 * les quatre refus nommés ci-dessous sont validés contre le vrai schéma.
 */
export const MANAGED_WAREHOUSE_CONTRACT_DEFECTS: Record<string, { proof: string; symptom: string }> = {};
const MANAGED = 'dwh_pg_geree';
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
      name: 'G créer une base PostgreSQL gérée',
      method: 'POST',
      path: '/datawarehouses',
      body: managedBody('inf_entrepots_prives'),
      contentType: vnd('datawarehouse'),
      tenant: TENANT,
      status: 201,
    },
    {
      name: 'G créer une base MariaDB gérée',
      method: 'POST',
      path: '/datawarehouses',
      body: managedBody('inf_entrepots_prives', { type: 'mariadb', storage_size: '5Gi' }),
      contentType: vnd('datawarehouse'),
      tenant: TENANT,
      status: 201,
    },
    {
      name: 'G créer un Trino dédié (ADR 0104)',
      method: 'POST',
      path: '/datawarehouses',
      body: {
        name: 'conso-sql',
        type: 'managed',
        infrastructure_id: 'inf_entrepots_prives',
        options: { type: 'trino', instance_type: 'Standard_General_D4_v1' },
      },
      contentType: vnd('datawarehouse'),
      tenant: TENANT,
      status: 201,
    },
    {
      name: 'G base gérée sur le namespace des runs → 400 INFRASTRUCTURE_WORKLOAD_UNSUPPORTED',
      method: 'POST',
      path: '/datawarehouses',
      body: managedBody('inf_prive_execution'),
      contentType: vnd('datawarehouse'),
      tenant: TENANT,
      status: 400,
    },
    {
      name: 'G base gérée sur une infrastructure partagée → 400',
      method: 'POST',
      path: '/datawarehouses',
      body: managedBody('inf_graal_run'),
      contentType: vnd('datawarehouse'),
      status: 400,
    },
    {
      name: 'G base gérée sans classe de stockage → 400 MISSING_PARAMETER',
      method: 'POST',
      path: '/datawarehouses',
      body: managedBody('inf_entrepots_prives', { storage_class: '' }),
      contentType: vnd('datawarehouse'),
      tenant: TENANT,
      status: 400,
    },
    {
      name: 'G base gérée sur une infrastructure inconnue → 400 INFRASTRUCTURE_NOT_FOUND',
      method: 'POST',
      path: '/datawarehouses',
      body: managedBody('inf_inconnue'),
      contentType: vnd('datawarehouse'),
      tenant: TENANT,
      status: 400,
    },
    {
      name: 'G démarrer une base gérée',
      method: 'POST',
      path: `/datawarehouses/${MANAGED}/start`,
      status: 202,
    },
    {
      name: 'G arrêter une base gérée',
      method: 'POST',
      path: `/datawarehouses/${MANAGED}/stop`,
      status: 202,
    },
    {
      name: 'G démarrer un schéma Trino → 400 DATAWAREHOUSE_INVALID',
      method: 'POST',
      path: `/datawarehouses/${TRINO}/start`,
      status: 400,
    },
    {
      name: 'G arrêter un entrepôt inconnu → 404',
      method: 'POST',
      path: '/datawarehouses/dwh_inconnu/stop',
      status: 404,
    },
    {
      name: 'G supprimer une base gérée et son volume',
      method: 'DELETE',
      path: `/datawarehouses/${MANAGED}`,
      query: 'purge=true',
      status: 202,
    },
    {
      name: 'G supprimer une base gérée en gardant le volume',
      method: 'DELETE',
      path: `/datawarehouses/${MANAGED}`,
      query: 'purge=false',
      status: 202,
    },
  ];
}
