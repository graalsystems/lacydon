// SPDX-License-Identifier: Apache-2.0
import { isDedicatedTrino } from './managed-warehouse';
import type { ContractDataWarehouse } from './warehouse-api';

/**
 * State, engine and mode of a warehouse. The contract carries them as free strings (`DataWarehouse.status`,
 * `type`, `options.type`): known values have their label, an unknown value is displayed
 * as is — never disguised as "running".
 */
export const WAREHOUSE_STATUSES = ['running', 'starting', 'stopped', 'pending', 'failed'] as const;
export type WarehouseStatus = (typeof WAREHOUSE_STATUSES)[number];

export const warehouseStatus = (value: string | undefined): WarehouseStatus | 'unknown' =>
  WAREHOUSE_STATUSES.find((status) => status === value?.toLowerCase()) ?? 'unknown';

/**
 * The organization's Trino (ADR 0029: it carries the WHOLE tenant): its dedicated engine, a running one first, then the
 * oldest, as graal-api chooses it (`DataWarehouseManager#findTenantTrino`, ADR 0104). Without any, another Trino of the
 * list: a schema of the platform's former one, or an external one.
 */
export function tenantTrino(warehouses: readonly ContractDataWarehouse[]): ContractDataWarehouse | undefined {
  const dedicated = (warehouse: ContractDataWarehouse) => Number(isDedicatedTrino(warehouse));
  const runs = (warehouse: ContractDataWarehouse) => Number(warehouseStatus(warehouse.status) === 'running');
  const created = (warehouse: ContractDataWarehouse) =>
    Date.parse(warehouse.created ?? '') || Number.MAX_SAFE_INTEGER;
  return warehouses
    .filter((warehouse) => warehouse.options?.type === 'trino' && warehouse.id)
    .toSorted((a, b) => dedicated(b) - dedicated(a) || runs(b) - runs(a) || created(a) - created(b))[0];
}

/**
 * Engine of the warehouse (`options.type`): platform Trino (ADR 0020) or an external database
 * (`EXTERNAL_ENGINES`, DB2 and Snowflake included since ADR 0094). Another engine (`starburst`…): "other".
 */
export const WAREHOUSE_ENGINES = [
  'trino',
  'postgresql',
  'mysql',
  'mariadb',
  'oracle',
  'sqlserver',
  'db2',
  'snowflake',
] as const;
export type WarehouseEngine = (typeof WAREHOUSE_ENGINES)[number];

/** ADR 0140: the engine of a database whose kind an add-on module declares (`options.kind`). */
export const MODULE_ENGINE = 'module';

/** The identifier of the declared kind of a warehouse, shown as its engine's name; else `undefined`. */
export const declaredEngine = (options: { type?: string; kind?: string } | undefined) =>
  options?.type === MODULE_ENGINE ? options.kind : undefined;

export const warehouseEngine = (type: string | undefined): WarehouseEngine | 'unknown' =>
  WAREHOUSE_ENGINES.find((engine) => engine === type) ?? 'unknown';

/** Mode: `managed` (graal hosts it) or `external` (connection to an existing warehouse). */
export const warehouseKind = (type: string | undefined): 'managed' | 'external' | 'unknown' =>
  type === 'managed' || type === 'external' ? type : 'unknown';
