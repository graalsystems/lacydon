// SPDX-License-Identifier: Apache-2.0
import type { LineageDataset } from '../lineage/lineage-api';
import type { ContractCatalogTable } from './catalog-api';

/**
 * Le jeu OpenLineage d'une table du catalogue, pour l'onglet Lignage (2026-10-19, toutes les
 * tables et plus seulement la couche `lineage`). Trois sources, dans l'ordre :
 *   1. `metadata.lineage_namespace` : posé par `LineageManager#syncOutputs` sur les tables que le
 *      lignage a versées — namespace exact, nom = nom technique ;
 *   2. l'emplacement (`uri`) : un jeu dont `namespace/name` est cet emplacement (s3://bucket/chemin) ;
 *   3. le nom côté moteur, QUALIFIÉ : un jeu nommé `<namespace>.<table>` (ou terminé par lui, comme
 *      `iceberg.<namespace>.<table>`), ou dont le chemin finit par `/<namespace>/<table>` (emplacement
 *      d'entrepôt). Jamais le nom nu : `conso` d'un autre namespace n'est pas cette table.
 * Aucune correspondance : `undefined`, l'onglet dit « aucun lignage connu », sans requête en 404.
 */
export type LineageTarget = { namespace: string; name: string };

const trimSlashes = (value: string) => value.replace(/\/+$/u, '');

export function lineageTarget(
  table: ContractCatalogTable | undefined,
  datasets: LineageDataset[] | undefined,
): LineageTarget | undefined {
  if (!table) return undefined;
  const metadata = (table.metadata ?? {}) as Record<string, unknown>;
  const declared = metadata['lineage_namespace'];
  if (typeof declared === 'string' && declared && table.technical_name)
    return { namespace: declared, name: table.technical_name };

  const known = (datasets ?? []).filter((dataset): dataset is LineageDataset & LineageTarget =>
    Boolean(dataset.namespace && dataset.name),
  );
  const uri = table.uri ? trimSlashes(table.uri) : '';
  if (uri) {
    const byLocation = known.find(
      (dataset) => `${trimSlashes(dataset.namespace)}/${dataset.name.replace(/^\/+/u, '')}` === uri,
    );
    if (byLocation) return pick(byLocation);
  }

  const engine = table.engine;
  if (!engine?.namespace || !engine.name) return undefined;
  const qualified = `${engine.namespace}.${engine.name}`;
  const path = `/${engine.namespace}/${engine.name}`;
  const match = known.find(
    (dataset) =>
      dataset.name === qualified ||
      dataset.name.endsWith(`.${qualified}`) ||
      `/${trimSlashes(dataset.name).replace(/^\/+/u, '')}`.endsWith(path),
  );
  return match ? pick(match) : undefined;
}

const pick = (dataset: LineageTarget): LineageTarget => ({
  namespace: dataset.namespace,
  name: dataset.name,
});

/** Le texte cherché dans `GET /lineage/datasets?search` pour trouver le jeu d'une table. */
export const lineageSearchText = (table: ContractCatalogTable | undefined) =>
  table?.engine?.name ?? table?.technical_name ?? '';
