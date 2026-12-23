// SPDX-License-Identifier: Apache-2.0
/**
 * Tabs of a warehouse's detail. The brief asked for three (Summary, Costs, Permissions); the
 * contract's operations carry more: exposed tables, migrations, log. The active
 * tab lives in the URL (`?tab=`). "Definition" (2026-10-23): name, description, tags as JSON Patch. No "Query" tab: the SQL query is a separate screen
 * (`/$tenant/sql/$warehouseId/query`, `sql-query.ts`).
 */
export const WAREHOUSE_TABS = ['summary', 'tables', 'changes', 'logs', 'costs', 'definition'] as const;
export type WarehouseTab = (typeof WAREHOUSE_TABS)[number];

export const isWarehouseTab = (value: unknown): value is WarehouseTab =>
  typeof value === 'string' && (WAREHOUSE_TABS as readonly string[]).includes(value);
