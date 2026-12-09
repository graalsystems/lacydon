// SPDX-License-Identifier: Apache-2.0
import type { Edge, Node } from '@xyflow/react';
import type { ContractGraphDetail } from '@/api/contract';
import {
  isNodeParamKey,
  isNodeTypeId,
  NODE_TYPES,
  type NodeKind,
  type NodeParams,
  type NodeTypeId,
} from './node-types';

/**
 * Conversion `Graph.metadata.flow` ↔ nœuds/arêtes xyflow.
 *
 * **Le contrat n'a pas de place pour un graphe.** Le schéma `Graph` de `merged.yaml` expose
 * `id`, `name`, `description`, `version`, `owner`, `type`, `created`, `updated`, `labels` et
 * `metadata` — rien de plus. Le legacy stockait les nœuds dans `metadata.flow` et l'aperçu dans
 * `metadata.preview` (`draw/draw.service.ts`, patches sur `/metadata/flow`). On reprend
 * exactement cette convention : la console n'invente pas une forme qui l'arrangerait, elle
 * reprend celle qui existe déjà en base. Le manque est remonté dans le rapport de portage.
 *
 * Tout ce qui vient de `metadata` est traité comme **non fiable** : c'est un `object` libre au
 * contrat, donc une ancienne version ou un agent peut y avoir écrit n'importe quoi. Un nœud
 * illisible est ignoré, pas rendu à moitié.
 */
export type GraalNodeData = {
  label: string;
  nodeType: NodeTypeId;
  kind: NodeKind;
  params: NodeParams;
  [key: string]: unknown;
};

export type GraalNode = Node<GraalNodeData, 'graal'>;

const asRecord = (value: unknown): Record<string, unknown> =>
  typeof value === 'object' && value !== null ? (value as Record<string, unknown>) : {};

const asString = (value: unknown, fallback = ''): string => (typeof value === 'string' ? value : fallback);

const asNumber = (value: unknown, fallback = 0): number =>
  typeof value === 'number' && Number.isFinite(value) ? value : fallback;

function paramsOf(value: unknown, type: NodeTypeId): NodeParams {
  const raw = asRecord(value);
  const params: NodeParams = { ...NODE_TYPES[type].defaults };
  // Seules les clés du registre sont reprises : `metadata` est libre au contrat, une clé
  // inconnue n'aurait ni libellé traduit ni champ pour la corriger.
  for (const [key, item] of Object.entries(raw)) {
    if (typeof item === 'string' && isNodeParamKey(key)) params[key] = item;
  }
  return params;
}

/** `metadata.flow` → nœuds xyflow. Les entrées inexploitables sont écartées en silence. */
export function toNodes(graph: ContractGraphDetail | undefined): GraalNode[] {
  const flow = asRecord(asRecord(graph?.metadata)['flow']);
  const raw = Array.isArray(flow['nodes']) ? flow['nodes'] : [];
  const nodes: GraalNode[] = [];
  raw.forEach((item, index) => {
    const node = asRecord(item);
    const id = asString(node['id']);
    const type = node['type'];
    if (!id || !isNodeTypeId(type)) return;
    const position = asRecord(node['position']);
    nodes.push({
      id,
      type: 'graal',
      position: { x: asNumber(position['x'], index * 300), y: asNumber(position['y']) },
      data: {
        label: asString(node['label'], id),
        nodeType: type,
        kind: NODE_TYPES[type].kind,
        params: paramsOf(node['params'], type),
      },
    });
  });
  return nodes;
}

export function toEdges(graph: ContractGraphDetail | undefined): Edge[] {
  const flow = asRecord(asRecord(graph?.metadata)['flow']);
  const raw = Array.isArray(flow['edges']) ? flow['edges'] : [];
  const known = new Set(toNodes(graph).map((node) => node.id));
  const edges: Edge[] = [];
  raw.forEach((item, index) => {
    const edge = asRecord(item);
    const source = asString(edge['source']);
    const target = asString(edge['target']);
    // Une arête qui pend dans le vide casserait le rendu : on ne la garde pas.
    if (!known.has(source) || !known.has(target)) return;
    edges.push({ id: asString(edge['id'], `e${index}`), source, target, type: 'smoothstep' });
  });
  return edges;
}

/** Nœuds/arêtes → la forme rangée dans `metadata.flow`, et envoyée à `applyTask` comme `dag`. */
export function toFlow(nodes: GraalNode[], edges: Edge[]) {
  return {
    nodes: nodes.map((node) => ({
      id: node.id,
      type: node.data.nodeType,
      kind: node.data.kind,
      label: node.data.label,
      position: { x: Math.round(node.position.x), y: Math.round(node.position.y) },
      params: node.data.params,
    })),
    edges: edges.map((edge) => ({ id: edge.id, source: edge.source, target: edge.target })),
  };
}

/** Identifiant de nœud unique dans le graphe courant : `filter`, `filter-2`, `filter-3`… */
export function nextNodeId(type: NodeTypeId, nodes: GraalNode[]): string {
  const taken = new Set(nodes.map((node) => node.id));
  if (!taken.has(type)) return type;
  let index = 2;
  while (taken.has(`${type}-${index}`)) index += 1;
  return `${type}-${index}`;
}

/**
 * Validation minimale avant export : un pipeline sans source ou sans destination ne produit rien
 * d'exécutable. On le dit dans l'écran plutôt que d'envoyer un DAG vide au générateur.
 */
export type FlowProblem = 'empty' | 'noSource' | 'noSink' | 'disconnected' | null;

export function checkFlow(nodes: GraalNode[], edges: Edge[]): FlowProblem {
  if (nodes.length === 0) return 'empty';
  if (!nodes.some((node) => node.data.kind === 'source')) return 'noSource';
  if (!nodes.some((node) => node.data.kind === 'sink')) return 'noSink';
  const linked = new Set(edges.flatMap((edge) => [edge.source, edge.target]));
  if (nodes.some((node) => !linked.has(node.id))) return 'disconnected';
  return null;
}
