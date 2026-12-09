// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import type { ResourceRef } from '@/components/patterns/permissions';
import { catalogEntryQuery, type CatalogParent } from './catalog-api';

export type CatalogGuard = { permission: string; resource: ResourceRef };

/**
 * Le droit de créer une entrée du catalogue, tel que `MetaManager` le vérifie (ADR 0096) :
 *   - une COUCHE : `/catalog/create` sur le LOCATAIRE (Tenant Administrator, Tenant Privileged, Data
 *     Engineer) — le créateur en devient Catalog Owner ;
 *   - une base, une table, un champ : `/catalog/edit` sur la COUCHE (`onLayer`), donc aussi pour le
 *     Catalog Owner de cette couche, qui n'a rien sur le locataire.
 * Avant, la console gardait les quatre niveaux par `/catalog/edit` sur le locataire : le bouton « Nouvelle
 * couche » s'armait pour qui le backend refusait, et restait grisé pour le propriétaire d'une couche.
 */
export function catalogCreateGuard(tenantId: string, parent: CatalogParent, layerId?: string): CatalogGuard {
  if (parent === undefined)
    return { permission: '/catalog/create', resource: { type: 'tenant', id: tenantId } };
  return { permission: '/catalog/edit', resource: { type: 'catalog', id: layerId ?? parent.layer } };
}

/** {@link catalogCreateGuard}, avec l'identifiant de la couche lu au catalogue (le segment d'URL peut être son nom technique). */
export function useCatalogCreateGuard(tenantId: string, parent: CatalogParent): CatalogGuard {
  const layer = useQuery({
    ...catalogEntryQuery(tenantId, { level: 'layer', layer: parent?.layer ?? '' }),
    enabled: parent !== undefined,
  });
  return catalogCreateGuard(tenantId, parent, layer.data?.id);
}
