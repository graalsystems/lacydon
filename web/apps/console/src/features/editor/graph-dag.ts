// SPDX-License-Identifier: Apache-2.0
import type { ContractGraphDetail } from '@/api/contract';
import { DagConversionError, toDag, type LowCodeDag } from './dag';
import { checkFlow, toEdges, toNodes, type FlowProblem } from './graph-flow';

/**
 * A saved graph (`Graph.metadata.flow`) → the DAG a low-code job carries
 * (`LowCodeOptions.definition`). Same chain as the editor's export: `checkFlow`, then `toDag`.
 * Used by the `jobs/new` wizard and by the canvas's "Create a job" button, so that a job
 * never goes out with a DAG the engine would reject.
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
