// SPDX-License-Identifier: Apache-2.0
import type { LineageGraph, LineageNode } from './lineage-api';

/**
 * Layout of the lineage graph, pure (tested by `lineage-layout.test.ts`): layers from left
 * to right by the longest path from the sources (a dataset read, then the job, then the dataset written),
 * nodes of a layer stacked in the server's order. A cycle (a job that reads back what it writes) does not
 * loop: each node is placed at most once per visited layer, at most `nodes.length` passes.
 */
export const COLUMN_WIDTH = 300;
export const ROW_HEIGHT = 96;

export type PlacedNode = { node: LineageNode; layer: number; x: number; y: number };

export function layoutLineage(graph: LineageGraph): PlacedNode[] {
  const nodes = (graph.nodes ?? []).filter((node): node is LineageNode & { id: string } => Boolean(node.id));
  const edges = (graph.edges ?? []).filter((edge) => edge.from && edge.to && edge.from !== edge.to);
  const layer = new Map(nodes.map((node) => [node.id, 0]));
  for (let pass = 0; pass < nodes.length; pass += 1) {
    let moved = false;
    for (const edge of edges) {
      const from = layer.get(edge.from!);
      const to = layer.get(edge.to!);
      if (from === undefined || to === undefined) continue;
      if (to < from + 1) {
        layer.set(edge.to!, from + 1);
        moved = true;
      }
    }
    if (!moved) break;
  }
  const rows = new Map<number, number>();
  return nodes.map((node) => {
    const column = layer.get(node.id) ?? 0;
    const row = rows.get(column) ?? 0;
    rows.set(column, row + 1);
    return { node, layer: column, x: column * COLUMN_WIDTH, y: row * ROW_HEIGHT };
  });
}

/** `dataset:<namespace>|<name>` → `{namespace, name}`; `job:<id>` → the job id. */
export function parseNodeId(
  id: string,
): { kind: 'dataset'; namespace: string; name: string } | { kind: 'job'; jobId: string } | undefined {
  if (id.startsWith('job:')) return { kind: 'job', jobId: id.slice(4) };
  if (!id.startsWith('dataset:')) return undefined;
  const rest = id.slice('dataset:'.length);
  const bar = rest.indexOf('|');
  return bar < 0 ? undefined : { kind: 'dataset', namespace: rest.slice(0, bar), name: rest.slice(bar + 1) };
}

/** Short label of a dataset in the column lineage table: its name, without the namespace. */
export function datasetLabel(id: string | undefined): string {
  if (!id) return '—';
  const parsed = parseNodeId(id);
  return parsed?.kind === 'dataset' ? parsed.name : id;
}

/** Datasets and jobs of a graph, for the header counter. */
export function lineageCounts(graph: { nodes?: LineageNode[] } | undefined) {
  const nodes = (graph?.nodes ?? []).filter((node) => node.id);
  return {
    datasets: nodes.filter((node) => node.kind !== 'job').length,
    jobs: nodes.filter((node) => node.kind === 'job').length,
  };
}
