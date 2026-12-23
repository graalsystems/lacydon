// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import type { ResourceRef } from '@/components/patterns/permissions';
import { catalogEntryQuery, type CatalogParent } from './catalog-api';

export type CatalogGuard = { permission: string; resource: ResourceRef };

/**
 * The permission to create a catalog entry, as `MetaManager` checks it (ADR 0096):
 *   - a LAYER: `/catalog/create` on the TENANT (Tenant Administrator, Tenant Privileged, Data
 *     Engineer) — the creator becomes its Catalog Owner;
 *   - a database, a table, a field: `/catalog/edit` on the LAYER (`onLayer`), hence also for the
 *     Catalog Owner of that layer, who has nothing on the tenant.
 * Before, the console guarded all four levels with `/catalog/edit` on the tenant: the "New
 * layer" button was armed for those the backend rejected, and stayed greyed out for a layer's owner.
 */
export function catalogCreateGuard(tenantId: string, parent: CatalogParent, layerId?: string): CatalogGuard {
  if (parent === undefined)
    return { permission: '/catalog/create', resource: { type: 'tenant', id: tenantId } };
  return { permission: '/catalog/edit', resource: { type: 'catalog', id: layerId ?? parent.layer } };
}

/** {@link catalogCreateGuard}, with the layer id read from the catalog (the URL segment may be its technical name). */
export function useCatalogCreateGuard(tenantId: string, parent: CatalogParent): CatalogGuard {
  const layer = useQuery({
    ...catalogEntryQuery(tenantId, { level: 'layer', layer: parent?.layer ?? '' }),
    enabled: parent !== undefined,
  });
  return catalogCreateGuard(tenantId, parent, layer.data?.id);
}
