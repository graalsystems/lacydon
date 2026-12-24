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

/** Maximum height of a summary frame: beyond it, the page would scroll for nothing. */
const MAX_FRAME_HEIGHT = 760;
const MIN_FRAME_HEIGHT = 220;

/**
 * The graph of a definition, read-only: a revision of the history, or the summary of a workflow
 * (steps colored by the last run when `statuses` is given).
 *
 * With `links` (workflow summary, 2026-11-05): a `job` or `workflow` step shows the NAME of what
 * it launches and leads to its page — to the run launched by the last attempt when `latest` knows it. A
 * click on the node navigates; a drag moves the graph (the click that follows a drag is absorbed by
 * React Flow's zoom), the wheel zooms. The node's ↗ link remains the keyboard path.
 *
 * With `links` also (ADR 0109, redesign of 2026-11-08): the graph draws only the CONTROL flow, laid
 * out in layers (`graph-layout.ts`, reduced crossings, MEASURED sizes in the computation); the connections
 * bound to the jobs are CHIPS on the cards (`step-io.ts`), derived from the list of the project's jobs (one
 * request). Hovering a chip, or choosing a connection in the "Data (n)" panel, highlights the
 * steps that use it. A revision of the history keeps the editor's positions, without chips.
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
    /** The last attempt of each step in the displayed run (`StepRunView.latest`). */
    latest?: ReadonlyMap<string, ContractWorkflowRunStep | undefined>;
  };
  /** Height sized to the graph and readable zoom, rather than a fixed frame. */
  fit?: boolean;
  className?: string;
  testId?: string;
}) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const [measured, setMeasured] = useState<Record<string, Size>>({});
  const [flow, setFlow] = useState<ReactFlowInstance<StepFlowNode, BuiltInEdge> | null>(null);
  const highlight = useIoHighlight();
  // Width of the frame: the layout that fits at the largest zoom depends on it.
  const [frameWidth, setFrameWidth] = useState(0);
  const frameRef = useCallback((element: HTMLDivElement | null) => {
    if (!element || typeof ResizeObserver === 'undefined') return;
    setFrameWidth(element.clientWidth);
    const observer = new ResizeObserver(([entry]) => setFrameWidth(entry?.contentRect.width ?? 0));
    observer.observe(element);
    return () => observer.disconnect();
  }, []);
  const steps = useMemo(() => stepsFromWorkflow(workflow), [workflow]);
  // Without `links` (revision of the history), no list is requested.
  const jobs = useQuery({
    ...jobsQuery(links?.tenantId ?? '', links?.projectId ?? ''),
    enabled: Boolean(links),
  });
  const connections = useQuery({
    ...connectionsQuery(links?.tenantId ?? '', links?.projectId ?? ''),
    enabled: Boolean(links),
  });
  // `links` is a new object on each render of the page: the memos depend on what it says, not on it.
  const linked = Boolean(links);
  const io = useMemo(
    () => (linked ? workflowIo(steps, jobs.data?.items, connections.data) : EMPTY_IO),
    [linked, steps, jobs.data, connections.data],
  );

  // Layout and routes recomputed when the footprint changes, not at each hover of a chip.
  const { layout, routes } = useMemo(() => {
    const footer = new Map(
      steps.map((step) => [
        step.id,
        Boolean(statuses?.get(step.task.name ?? '') || step.task.for_each || step.task.lock),
      ]),
    );
    const size = (id: string): Size =>
      measured[id] ?? estimatedStepSize(footer.get(id) ?? false, ioRowsOf(io.byStep.get(id)));
    // The summary is laid out; a revision keeps the editor's positions.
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
  // Stroke more marked than the editor's (`--color-border`, barely visible in reading).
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

  // The chips arrive after the steps, the measured sizes after the first render: the graph reframes
  // each time the layout changes its footprint.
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
          // The ↗ link and the chips navigate themselves; elsewhere on the node, the click follows the link.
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

/** The whole graph in the frame; one then zooms with the wheel. */
const fitOptions = (fit: boolean) => ({ padding: 0.06, minZoom: fit ? 0.45 : 0.3, maxZoom: 1 });
