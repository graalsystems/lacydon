// SPDX-License-Identifier: Apache-2.0
import type { ContractGraphDetail } from '@/api/contract';
import { DagConversionError, toDag, type LowCodeDag } from './dag';
import { checkFlow, toEdges, toNodes, type FlowProblem } from './graph-flow';

/**
 * Un graphe enregistré (`Graph.metadata.flow`) → le DAG que porte un job low-code
 * (`LowCodeOptions.definition`). Même chaîne que l'export de l'éditeur : `checkFlow`, puis `toDag`.
 * Utilisé par l'assistant `jobs/new` et par le bouton « Créer un job » du canevas, pour qu'un job
 * ne parte jamais avec un DAG que le moteur refuserait.
 */
export type GraphDagOutcome =
  | { kind: 'ready'; dag: LowCodeDag }
  | { kind: 'incomplete'; problem: Exclude<FlowProblem, null> }
  | { kind: 'invalid'; error: DagConversionError };

export function graphDag(graph: ContractGraphDetail): GraphDagOutcome {
  const nodes = toNodes(graph);
  const edges = toEdges(graph);
  const problem = checkFlow(nodes, edges);
  if (problem) return { kind: 'incomplete', problem };
  try {
    return { kind: 'ready', dag: toDag(graph.name ?? 'pipeline', nodes, edges) };
  } catch (error) {
    if (error instanceof DagConversionError) return { kind: 'invalid', error };
    throw error;
  }
}
