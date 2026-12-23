// SPDX-License-Identifier: Apache-2.0
import { createContext, useCallback, useContext, useState } from 'react';
import { stepUses, type StepIo, type WorkflowIo } from './step-io';

/**
 * CROSS-CUTTING reading of the data flow, without edges (feedback from Vincent of 2026-11-08): hovering or
 * focusing a chip highlights the steps that use the SAME connection and fades the others; a row of the
 * "Data" panel does the same and keeps it (clicking again releases it). Shared by the summary of a
 * workflow and the editor, through a context: the cards (React Flow nodes) read it without being recreated.
 */
export type GraphIoValue = {
  tenantId: string;
  projectId: string;
  commonPrefix: string;
  /** The editor opens a connection page in a new tab: nothing that is not saved gets lost. */
  newTab?: boolean;
  /** The highlighted connection: hovered, otherwise kept by the panel. */
  active: string | null;
  pinned: string | null;
  setHovered: (connectionId: string | null) => void;
  togglePinned: (connectionId: string) => void;
};

export const GraphIoContext = createContext<GraphIoValue | null>(null);

export function useIoHighlight() {
  const [hovered, setHovered] = useState<string | null>(null);
  const [pinned, setPinned] = useState<string | null>(null);
  const togglePinned = useCallback(
    (connectionId: string) => setPinned((current) => (current === connectionId ? null : connectionId)),
    [],
  );
  return { active: hovered ?? pinned, pinned, setHovered, togglePinned };
}

/** Outside a graph that knows the bindings (run page, revision): nothing to highlight. */
export const useGraphIo = (): GraphIoValue | null => useContext(GraphIoContext);

/** A step with respect to the highlighted connection: `on`, `dim`, or nothing if none is. */
export function highlightOf(io: StepIo | undefined, active: string | null): 'on' | 'dim' | undefined {
  if (!active) return undefined;
  return stepUses(io, active) ? 'on' : 'dim';
}

/** Style of a step link according to the highlight: faded as soon as one of its two steps is. */
export function edgeOpacity(
  io: WorkflowIo,
  active: string | null,
  source: string,
  target: string,
): number | undefined {
  if (!active) return undefined;
  return stepUses(io.byStep.get(source), active) && stepUses(io.byStep.get(target), active) ? 1 : 0.2;
}
