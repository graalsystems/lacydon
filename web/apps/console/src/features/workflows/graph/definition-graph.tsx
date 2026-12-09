// SPDX-License-Identifier: Apache-2.0
import {
  Background,
  BackgroundVariant,
  Controls,
  Panel,
  ReactFlow,
  type BuiltInEdge,
  type NodeChange,
  type ReactFlowInstance,
} from '@xyflow/react';
import '@xyflow/react/dist/style.css';
import '@/features/design-lab/flow.css';
import { useQuery } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { useCallback, useEffect, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import type { ContractWorkflow, ContractWorkflowRunStep } from '@/api/contract';
import { jobsQuery } from '@/api/queries';
import { connectionsQuery } from '@/features/data/connections/connection-api';
import type { RunStatus } from '@/components/patterns';
import { cn } from '@/lib/utils';
import { boxesOf, edgeRoutes, estimatedStepSize, fittedLayout, type Size } from './graph-layout';
import { DataPanel, GraphIoProvider } from './graph-io';
import { edgeOpacity, useIoHighlight } from './io-highlight';
import { EMPTY_IO, ioRowsOf, workflowIo } from './step-io';
import { readOnlyNodeLinks } from './step-links';
import { StepNode, type StepFlowNode } from './step-node';
import { computeLevels, stepEdges, stepsFromWorkflow } from './workflow-graph';

/** Hauteur maximale du cadre d'un résumé : au-delà, la page défilerait pour rien. */
const MAX_FRAME_HEIGHT = 760;
const MIN_FRAME_HEIGHT = 220;

/**
 * Le graphe d'une définition, en lecture seule : une révision de l'historique, ou le résumé d'un workflow
 * (étapes colorées par le dernier run quand `statuses` est donné).
 *
 * Avec `links` (résumé d'un workflow, 2026-11-05) : une étape `job` ou `workflow` montre le NOM de ce
 * qu'elle lance et mène à sa page — au run lancé par la dernière tentative quand `latest` le connaît. Un
 * clic sur le nœud navigue ; un glisser déplace le graphe (le clic qui suit un glisser est absorbé par
 * le zoom de React Flow), la molette zoome. Le lien ↗ du nœud reste le chemin du clavier.
 *
 * Avec `links` aussi (ADR 0109, refonte du 2026-11-08) : le graphe ne dessine que le flux de CONTRÔLE, mis en
 * page en couches (`graph-layout.ts`, croisements réduits, tailles MESURÉES dans le calcul) ; les connexions
 * liées aux jobs sont des PASTILLES sur les cartes (`step-io.ts`), déduites de la liste des jobs du projet (une
 * requête). Survoler une pastille, ou choisir une connexion dans le panneau « Données (n) », met en évidence les
 * étapes qui l'utilisent. Une révision de l'historique garde les positions de l'éditeur, sans pastilles.
 */
export function DefinitionGraph({
  workflow,
  statuses,
  fit = false,
  className,
  testId,
  links,
}: {
  workflow: ContractWorkflow;
  statuses?: ReadonlyMap<string, RunStatus>;
  links?: {
    tenantId: string;
    projectId: string;
    /** La dernière tentative de chaque étape au run affiché (`StepRunView.latest`). */
    latest?: ReadonlyMap<string, ContractWorkflowRunStep | undefined>;
  };
  /** Hauteur à la mesure du graphe et zoom lisible, plutôt qu'un cadre fixe. */
  fit?: boolean;
  className?: string;
  testId?: string;
}) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const [measured, setMeasured] = useState<Record<string, Size>>({});
  const [flow, setFlow] = useState<ReactFlowInstance<StepFlowNode, BuiltInEdge> | null>(null);
  const highlight = useIoHighlight();
  // Largeur du cadre : la mise en page qui tient au plus grand zoom en dépend.
  const [frameWidth, setFrameWidth] = useState(0);
  const frameRef = useCallback((element: HTMLDivElement | null) => {
    if (!element || typeof ResizeObserver === 'undefined') return;
    setFrameWidth(element.clientWidth);
    const observer = new ResizeObserver(([entry]) => setFrameWidth(entry?.contentRect.width ?? 0));
    observer.observe(element);
    return () => observer.disconnect();
  }, []);
  const steps = useMemo(() => stepsFromWorkflow(workflow), [workflow]);
  // Sans `links` (révision de l'historique), aucune liste n'est demandée.
  const jobs = useQuery({
    ...jobsQuery(links?.tenantId ?? '', links?.projectId ?? ''),
    enabled: Boolean(links),
  });
  const connections = useQuery({
    ...connectionsQuery(links?.tenantId ?? '', links?.projectId ?? ''),
    enabled: Boolean(links),
  });
  // `links` est un objet neuf à chaque rendu de la page : les mémos dépendent de ce qu'il dit, pas de lui.
  const linked = Boolean(links);
  const io = useMemo(
    () => (linked ? workflowIo(steps, jobs.data?.items, connections.data) : EMPTY_IO),
    [linked, steps, jobs.data, connections.data],
  );

  // Mise en page et routes recalculées quand l'emprise change, pas à chaque survol d'une pastille.
  const { layout, routes } = useMemo(() => {
    const footer = new Map(
      steps.map((step) => [
        step.id,
        Boolean(statuses?.get(step.task.name ?? '') || step.task.for_each || step.task.lock),
      ]),
    );
    const size = (id: string): Size =>
      measured[id] ?? estimatedStepSize(footer.get(id) ?? false, ioRowsOf(io.byStep.get(id)));
    // Le résumé est mis en page ; une révision garde les positions de l'éditeur.
    const placed = linked
      ? fittedLayout(steps, size, { width: frameWidth || 1200, height: MAX_FRAME_HEIGHT })
      : undefined;
    return {
      layout: placed,
      routes: placed ? edgeRoutes(stepEdges(steps), boxesOf(placed.positions, size)) : undefined,
    };
  }, [linked, steps, statuses, measured, io, frameWidth]);
  const positionOf = (id: string) => {
    const step = steps.find((item) => item.id === id)!;
    return (
      layout?.positions.get(id) ?? {
        x: Number(step.task.position?.x ?? 0),
        y: Number(step.task.position?.y ?? 0),
      }
    );
  };

  const nodes: StepFlowNode[] = steps.map((step) => {
    const status = statuses?.get(step.task.name ?? '');
    const linked = links
      ? readOnlyNodeLinks(
          t,
          links.tenantId,
          links.projectId,
          step.task,
          links.latest?.get(step.task.name ?? ''),
        )
      : {};
    const stepIo = io.byStep.get(step.id);
    return {
      id: step.id,
      type: 'step',
      position: positionOf(step.id),
      draggable: false,
      connectable: false,
      selectable: false,
      ...(measured[step.id] ? { measured: measured[step.id] } : {}),
      ...(linked.link ? { className: 'cursor-pointer' } : {}),
      data: { task: step.task, ...(status ? { status } : {}), ...linked, ...(stepIo ? { io: stepIo } : {}) },
    };
  });
  const graphEdges = stepEdges(steps);
  // Trait plus marqué que celui de l'éditeur (`--color-border`, à peine visible en lecture).
  const edges: BuiltInEdge[] = graphEdges.map((edge) => {
    const stepPosition = routes?.get(edge.id);
    const opacity = edgeOpacity(io, highlight.active, edge.source, edge.target);
    return {
      ...edge,
      type: 'smoothstep',
      ...(stepPosition !== undefined ? { pathOptions: { stepPosition, borderRadius: 6, offset: 8 } } : {}),
      style: { stroke: 'var(--color-subtle-foreground)', ...(opacity !== undefined ? { opacity } : {}) },
    };
  });

  const rows = Math.max(1, ...computeLevels(workflow.tasks ?? []).map((level) => level.length));
  const height = fit
    ? layout
      ? Math.min(MAX_FRAME_HEIGHT, Math.max(MIN_FRAME_HEIGHT, Math.round(layout.height * layout.zoom) + 72))
      : Math.min(460, Math.max(220, 100 + rows * 120))
    : undefined;

  // Les pastilles arrivent après les étapes, les tailles mesurées après le premier rendu : le graphe se recadre
  // chaque fois que la mise en page change d'emprise.
  const extent = layout ? `${Math.round(layout.width)}x${Math.round(layout.height)}` : '';
  useEffect(() => {
    if (!flow || !extent) return;
    const frame = window.requestAnimationFrame(() => void flow.fitView(fitOptions(fit)));
    return () => window.cancelAnimationFrame(frame);
  }, [extent, flow, fit, height]);

  const onNodesChange = (changes: NodeChange<StepFlowNode>[]) => {
    const sized = changes.flatMap((change) =>
      change.type === 'dimensions' && change.dimensions ? [[change.id, change.dimensions] as const] : [],
    );
    if (sized.length === 0) return;
    setMeasured((current) =>
      sized.every(([id, size]) => current[id]?.width === size.width && current[id]?.height === size.height)
        ? current
        : { ...current, ...Object.fromEntries(sized) },
    );
  };

  const graph = (
    <div
      ref={frameRef}
      className={cn('overflow-hidden rounded-xl border', !fit && 'h-80', className)}
      style={height ? { height } : undefined}
      data-testid={testId}
    >
      <ReactFlow<StepFlowNode, BuiltInEdge>
        className="graal-flow"
        nodes={nodes}
        edges={edges}
        nodeTypes={NODE_TYPES}
        onNodesChange={onNodesChange}
        onInit={setFlow}
        nodesDraggable={false}
        nodesConnectable={false}
        elementsSelectable={false}
        onNodeClick={(event, node) => {
          // Le lien ↗ et les pastilles naviguent eux-mêmes ; ailleurs sur le nœud, le clic suit le lien.
          if (!node.data.link || (event.target as Element).closest('a, button')) return;
          void navigate({ to: node.data.link.href });
        }}
        fitView
        fitViewOptions={fitOptions(fit)}
        minZoom={0.3}
        proOptions={{ hideAttribution: true }}
        aria-label={t('workflowEditor.history.graph')}
      >
        <Background variant={BackgroundVariant.Dots} gap={18} size={1} color="var(--color-border)" />
        <Controls showInteractive={false} />
        {io.connections.length > 0 && (
          <Panel position="top-right">
            <DataPanel connections={io.connections} />
          </Panel>
        )}
      </ReactFlow>
    </div>
  );
  if (!links) return graph;
  return (
    <GraphIoProvider
      value={{
        tenantId: links.tenantId,
        projectId: links.projectId,
        commonPrefix: io.commonPrefix,
        ...highlight,
      }}
    >
      {graph}
    </GraphIoProvider>
  );
}

const NODE_TYPES = { step: StepNode };

/** Tout le graphe dans le cadre ; on zoome ensuite à la molette. */
const fitOptions = (fit: boolean) => ({ padding: 0.06, minZoom: fit ? 0.45 : 0.3, maxZoom: 1 });
