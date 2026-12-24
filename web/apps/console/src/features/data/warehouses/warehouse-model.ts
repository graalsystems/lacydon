// SPDX-License-Identifier: Apache-2.0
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

export const warehouseEngine = (type: string | undefined): WarehouseEngine | 'unknown' =>
  WAREHOUSE_ENGINES.find((engine) => engine === type) ?? 'unknown';

/** Mode: `managed` (graal hosts it) or `external` (connection to an existing warehouse). */
export const warehouseKind = (type: string | undefined): 'managed' | 'external' | 'unknown' =>
  type === 'managed' || type === 'external' ? type : 'unknown';
