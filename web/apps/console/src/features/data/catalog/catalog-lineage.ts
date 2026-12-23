// SPDX-License-Identifier: Apache-2.0
import type { LineageDataset } from '../lineage/lineage-api';
import type { ContractCatalogTable } from './catalog-api';

/**
 * The OpenLineage dataset of a catalog table, for the Lineage tab (2026-10-19, all
 * tables and no longer only the `lineage` layer). Three sources, in order:
 *   1. `metadata.lineage_namespace`: set by `LineageManager#syncOutputs` on the tables that
 *      lineage has written — exact namespace, name = technical name;
 *   2. the location (`uri`): a dataset whose `namespace/name` is this location (s3://bucket/path);
 *   3. the engine-side name, QUALIFIED: a dataset named `<namespace>.<table>` (or ending with it, like
 *      `iceberg.<namespace>.<table>`), or whose path ends with `/<namespace>/<table>` (warehouse
 *      location). Never the bare name: `conso` from another namespace is not this table.
 * No match: `undefined`, the tab says "no known lineage", without a 404 request.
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

/** The text searched in `GET /lineage/datasets?search` to find a table's dataset. */
export const lineageSearchText = (table: ContractCatalogTable | undefined) =>
  table?.engine?.name ?? table?.technical_name ?? '';
