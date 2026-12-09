// SPDX-License-Identifier: Apache-2.0
import type { LineageGraph, LineageNode } from './lineage-api';

/**
 * Mise en page du graphe de lignage, pure (testée par `lineage-layout.test.ts`) : couches de gauche
 * à droite par le plus long chemin depuis les sources (un jeu lu, puis le job, puis le jeu écrit),
 * nœuds d'une couche empilés dans l'ordre du serveur. Un cycle (un job qui relit ce qu'il écrit) ne
 * boucle pas : chaque nœud est placé au plus une fois par couche visitée, `nodes.length` passes au plus.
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

/** `dataset:<namespace>|<name>` → `{namespace, name}` ; `job:<id>` → l'identifiant du job. */
export function parseNodeId(
  id: string,
): { kind: 'dataset'; namespace: string; name: string } | { kind: 'job'; jobId: string } | undefined {
  if (id.startsWith('job:')) return { kind: 'job', jobId: id.slice(4) };
  if (!id.startsWith('dataset:')) return undefined;
  const rest = id.slice('dataset:'.length);
  const bar = rest.indexOf('|');
  return bar < 0 ? undefined : { kind: 'dataset', namespace: rest.slice(0, bar), name: rest.slice(bar + 1) };
}

/** Libellé court d'un jeu dans le tableau du lignage colonne : son nom, sans le namespace. */
export function datasetLabel(id: string | undefined): string {
  if (!id) return '—';
  const parsed = parseNodeId(id);
  return parsed?.kind === 'dataset' ? parsed.name : id;
}

/** Jeux et jobs d'un graphe, pour le compteur de l'en-tête. */
export function lineageCounts(graph: { nodes?: LineageNode[] } | undefined) {
  const nodes = (graph?.nodes ?? []).filter((node) => node.id);
  return {
    datasets: nodes.filter((node) => node.kind !== 'job').length,
    jobs: nodes.filter((node) => node.kind === 'job').length,
  };
}
