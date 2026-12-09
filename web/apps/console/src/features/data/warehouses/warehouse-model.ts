// SPDX-License-Identifier: Apache-2.0
/**
 * État, moteur et mode d'un entrepôt. Le contrat les porte en chaînes libres (`DataWarehouse.status`,
 * `type`, `options.type`) : les valeurs connues ont leur libellé, une valeur inconnue s'affiche
 * telle quelle — jamais maquillée en « en service ».
 */
export const WAREHOUSE_STATUSES = ['running', 'starting', 'stopped', 'pending', 'failed'] as const;
export type WarehouseStatus = (typeof WAREHOUSE_STATUSES)[number];

export const warehouseStatus = (value: string | undefined): WarehouseStatus | 'unknown' =>
  WAREHOUSE_STATUSES.find((status) => status === value?.toLowerCase()) ?? 'unknown';

/**
 * Moteur de l'entrepôt (`options.type`) : Trino de la plateforme (ADR 0020) ou une base externe
 * (`EXTERNAL_ENGINES`, DB2 et Snowflake compris depuis l'ADR 0094). Un autre moteur (`starburst`…) : « autre ».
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

/** Mode : `managed` (graal l'héberge) ou `external` (connexion à un entrepôt existant). */
export const warehouseKind = (type: string | undefined): 'managed' | 'external' | 'unknown' =>
  type === 'managed' || type === 'external' ? type : 'unknown';
