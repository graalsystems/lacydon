// SPDX-License-Identifier: Apache-2.0
import { createContext, useCallback, useContext, useState } from 'react';
import { stepUses, type StepIo, type WorkflowIo } from './step-io';

/**
 * Lecture TRANSVERSALE du flux de données, sans arête (retour de Vincent du 2026-11-08) : survoler ou focaliser
 * une pastille met en évidence les étapes qui utilisent la MÊME connexion et estompe les autres ; une ligne du
 * panneau « Données » fait de même et la garde (cliquer à nouveau la relâche). Partagé par le résumé d'un
 * workflow et l'éditeur, via un contexte : les cartes (nœuds React Flow) le lisent sans être recréées.
 */
export type GraphIoValue = {
  tenantId: string;
  projectId: string;
  commonPrefix: string;
  /** L'éditeur ouvre la page d'une connexion dans un nouvel onglet : rien de ce qui n'est pas enregistré ne se perd. */
  newTab?: boolean;
  /** La connexion mise en évidence : survolée, sinon retenue par le panneau. */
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

/** Hors d'un graphe qui connaît les liaisons (page d'un run, révision) : rien à mettre en évidence. */
export const useGraphIo = (): GraphIoValue | null => useContext(GraphIoContext);

/** Une étape au regard de la connexion mise en évidence : `on`, `dim`, ou rien si aucune ne l'est. */
export function highlightOf(io: StepIo | undefined, active: string | null): 'on' | 'dim' | undefined {
  if (!active) return undefined;
  return stepUses(io, active) ? 'on' : 'dim';
}

/** Style d'un lien d'étapes selon la mise en évidence : estompé dès qu'une de ses deux étapes l'est. */
export function edgeOpacity(
  io: WorkflowIo,
  active: string | null,
  source: string,
  target: string,
): number | undefined {
  if (!active) return undefined;
  return stepUses(io.byStep.get(source), active) && stepUses(io.byStep.get(target), active) ? 1 : 0.2;
}
