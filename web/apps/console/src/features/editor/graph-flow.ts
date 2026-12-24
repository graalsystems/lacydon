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
 * Conversion `Graph.metadata.flow` ↔ xyflow nodes/edges.
 *
 * **The contract has no room for a graph.** The `Graph` schema of `merged.yaml` exposes
 * `id`, `name`, `description`, `version`, `owner`, `type`, `created`, `updated`, `labels` and
 * `metadata` — nothing more. The legacy stored the nodes in `metadata.flow` and the preview in
 * `metadata.preview` (`draw/draw.service.ts`, patches on `/metadata/flow`). We keep
 * exactly this convention: the console does not invent a shape that would suit it, it
 * keeps the one that already exists in the database. The gap is raised in the porting report.
 *
 * Everything that comes from `metadata` is treated as **untrusted**: it is a free `object` in the
 * contract, so an old version or an agent may have written anything into it. An unreadable
 * node is ignored, not half rendered.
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
  // Only the registry keys are kept: `metadata` is free in the contract, an unknown
  // key would have neither a translated label nor a field to correct it.
  for (const [key, item] of Object.entries(raw)) {
    if (typeof item === 'string' && isNodeParamKey(key)) params[key] = item;
  }
  return params;
}

/** `metadata.flow` → xyflow nodes. Unusable entries are silently discarded. */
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
    // An edge dangling in the void would break rendering: we do not keep it.
    if (!known.has(source) || !known.has(target)) return;
    edges.push({ id: asString(edge['id'], `e${index}`), source, target, type: 'smoothstep' });
  });
  return edges;
}

/** Nodes/edges → the shape stored in `metadata.flow`, and sent to `applyTask` as `dag`. */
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

/** Unique node id in the current graph: `filter`, `filter-2`, `filter-3`… */
export function nextNodeId(type: NodeTypeId, nodes: GraalNode[]): string {
  const taken = new Set(nodes.map((node) => node.id));
  if (!taken.has(type)) return type;
  let index = 2;
  while (taken.has(`${type}-${index}`)) index += 1;
  return `${type}-${index}`;
}

/**
 * Minimal validation before export: a pipeline without a source or a destination produces nothing
 * runnable. We say so on screen rather than sending an empty DAG to the generator.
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
