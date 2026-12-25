// SPDX-License-Identifier: Apache-2.0
import {
  Background,
  BackgroundVariant,
  Controls,
  MiniMap,
  Panel,
  ReactFlow,
  type Connection,
  type Edge,
  type EdgeChange,
  type NodeChange,
  type ReactFlowInstance,
} from '@xyflow/react';
import '@xyflow/react/dist/style.css';
import '@/features/design-lab/flow.css';
import { keepPreviousData, useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { toJsonPatch } from '@graal/api';
import {
  CheckCircle2Icon,
  LayoutGridIcon,
  LoaderIcon,
  SaveIcon,
  SlidersHorizontalIcon,
  TriangleAlertIcon,
} from 'lucide-react';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import {
  createWorkflow,
  patchWorkflow,
  validateWorkflow,
  type ContractTask,
  type ContractWorkflow,
} from '@/api/contract';
import { infrastructuresQuery, jobsQuery, queryKeys, workflowQuery } from '@/api/queries';
import {
  Can,
  classifyError,
  errorDetail,
  FormFields,
  PageHeader,
  ResourceState,
  type FieldSpec,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { ScrollArea } from '@/components/ui/scroll-area';
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs';
import { RevealedSecretsDialog } from '@/features/jobs/job-alerts';
import type { RevealedSecret } from '@/features/jobs/job-alerts-model';
import { connectionsQuery } from '@/features/data/connections/connection-api';
import { usableInfrastructures } from '@/features/runs/infrastructure-choice';
import { cn } from '@/lib/utils';
import { DataPanel, GraphIoProvider } from './graph-io';
import { edgeOpacity, useIoHighlight } from './io-highlight';
import {
  boxesOf,
  edgeRoutes,
  estimatedStepSize,
  layeredLayout,
  needsAutoLayout,
  type Size,
} from './graph-layout';
import { problemMessage } from './problem-text';
import { revealedWorkflowSecrets, settingsFieldOf, withSoleInfrastructure } from './settings-model';
import { SettingsPanel } from './settings-panel';
import { StepNode, type StepFlowNode } from './step-node';
import { ioRowsOf, workflowIo, type WorkflowIo } from './step-io';
import { StepPanel } from './step-panel';
import {
  PALETTE_GROUPS,
  STEP_ICONS,
  STEP_TONES,
  visibleFieldsOf,
  type OptionSource,
  type StepType,
} from './step-types';
import { useLiveForm } from './use-live-form';
import { useStepOptions } from './use-step-options';
import {
  addStep,
  ancestorsOf,
  connectSteps,
  definitionJson,
  disconnectSteps,
  parseDefinition,
  removeStep,
  renameStep,
  stepEdges,
  stepsFromWorkflow,
  toDefinition,
  validateDefinition,
  type EditorStep,
  type Problem,
  type WorkflowSettings,
} from './workflow-graph';
import { workflowRule, workflowCreateRule } from '@/features/workflows/workflow-permissions';

/**
 * Graph editor of a workflow (ADR 0102) — creation AND modification. @xyflow/react 12 canvas (same
 * styling as the low-code editor, `flow.css`), palette of the 12 step types, side panel per type,
 * JSON tab, immediate local validation and SERVER validation (`validateWorkflow`, debounced).
 *
 * Saving: `createWorkflow`, or a JSON Patch computed against the loaded workflow (`toJsonPatch`,
 * rule 5 of `web/CLAUDE.md`). Unknown fields and types go through the editor without being lost.
 */
const VALIDATE_DEBOUNCE_MS = 600;

function useDebounced<T>(value: T, delay: number): T {
  const [debounced, setDebounced] = useState(value);
  useEffect(() => {
    const timer = window.setTimeout(() => setDebounced(value), delay);
    return () => window.clearTimeout(timer);
  }, [value, delay]);
  return debounced;
}

export function WorkflowEditorPage({
  tenantId,
  projectId,
  workflowId,
}: {
  tenantId: string;
  projectId: string;
  workflowId?: string;
}) {
  const workflow = useQuery({ ...workflowQuery(tenantId, workflowId ?? ''), enabled: Boolean(workflowId) });
  if (workflowId) {
    if (workflow.isPending) return <ResourceState kind="loading" rows={6} />;
    if (workflow.error) return <ResourceState kind={classifyError(workflow.error)} error={workflow.error} />;
  }
  return (
    <WorkflowEditor
      key={workflow.data?.id ?? 'new'}
      tenantId={tenantId}
      projectId={projectId}
      original={workflowId ? workflow.data : undefined}
    />
  );
}

const NEW_WORKFLOW: ContractWorkflow = { name: '', schedule: { type: 'once' }, tasks: [] };

function splitWorkflow(workflow: ContractWorkflow): { settings: WorkflowSettings; steps: EditorStep[] } {
  const { tasks: _tasks, ...settings } = workflow;
  return { settings, steps: stepsFromWorkflow(workflow) };
}

function WorkflowEditor({
  tenantId,
  projectId,
  original,
}: {
  tenantId: string;
  projectId: string;
  original: ContractWorkflow | undefined;
}) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const [initial] = useState(() => splitWorkflow(original ?? NEW_WORKFLOW));
  const [settings, setSettings] = useState<WorkflowSettings>(initial.settings);
  const [steps, setSteps] = useState<EditorStep[]>(initial.steps);
  const [selected, setSelected] = useState<string | null>(null);
  // Incremented when the state changes outside the panels (JSON, parameter structure): they remount.
  const [revision, setRevision] = useState(0);
  const [tab, setTab] = useState<'graph' | 'json'>('graph');
  // Sizes measured by @xyflow (controlled nodes: without them, a node stays invisible).
  const [flow, setFlow] = useState<ReactFlowInstance<CanvasNode, Edge> | null>(null);
  // After a layout or an applied JSON, the canvas reframes the whole graph.
  const canvasRef = useRef<HTMLDivElement | null>(null);
  // Each reframe request (opening, layout, applied JSON) increments this counter; the effect further down
  // reframes once the cards are measured.
  const [refits, setRefits] = useState(1);
  const fitted = useRef(0);
  const refit = () => setRefits((value) => value + 1);
  const [measured, setMeasured] = useState<Record<string, { width: number; height: number }>>({});
  // The signing secret of a new webhook, returned ONCE by the save response.
  const [revealed, setRevealed] = useState<{ secrets: RevealedSecret[]; then: string } | null>(null);
  const infrastructures = useQuery(infrastructuresQuery(tenantId));
  const infrastructureOptions = useMemo(
    () =>
      usableInfrastructures(infrastructures.data).map((item) => ({
        value: item.id,
        label: item.detail ? `${item.name} · ${item.detail}` : item.name,
      })),
    [infrastructures.data],
  );
  const workflowHref = original?.id
    ? `/${tenantId}/projects/${projectId}/workflows/${original.id}`
    : `/${tenantId}/projects/${projectId}/workflows`;

  const definition = useMemo(
    () => toDefinition(withSoleInfrastructure(settings, infrastructureOptions), steps),
    [settings, steps, infrastructureOptions],
  );
  const problems = useMemo(
    () => validateDefinition(definition, original?.name),
    [definition, original?.name],
  );
  const tasks = definition.tasks ?? [];

  // Server validation: the debounced definition; a disabled validation (501) is not an outage.
  const json = useMemo(() => JSON.stringify(definition), [definition]);
  const debounced = useDebounced(json, VALIDATE_DEBOUNCE_MS);
  const server = useQuery({
    queryKey: [tenantId, 'project', projectId, 'workflow-validation', debounced],
    queryFn: ({ signal }) => validateWorkflow(projectId, JSON.parse(debounced) as ContractWorkflow, signal),
    placeholderData: keepPreviousData,
    retry: false,
    staleTime: Infinity,
  });
  const checking = json !== debounced || server.isFetching;

  // Project lists, requested only for the chosen step.
  const selectedStep = steps.find((step) => step.id === selected);
  const needed = useMemo(() => {
    const sources = new Set<OptionSource>();
    if (!selectedStep) return sources;
    for (const field of visibleFieldsOf(selectedStep.task)) if (field.source) sources.add(field.source);
    if (selectedStep.task.type === 'job' || selectedStep.task.type === 'script') {
      sources.add('infrastructures');
      sources.add('devices');
    }
    return sources;
  }, [selectedStep]);
  const options = useStepOptions(tenantId, projectId, needed, original?.id);

  const problemsByStep = useMemo(() => {
    const map = new Map<string, Problem[]>();
    for (const problem of problems)
      if (problem.step !== undefined) map.set(problem.step, [...(map.get(problem.step) ?? []), problem]);
    return map;
  }, [problems]);

  // ADR 0109: the connections bound to the jobs of the steps, as CHIPS on the cards (read-only, outside the
  // definition sent); the graph draws only the control flow.
  const projectJobs = useQuery(jobsQuery(tenantId, projectId));
  const projectConnections = useQuery(connectionsQuery(tenantId, projectId));
  const io = useMemo(
    () => workflowIo(steps, projectJobs.data?.items, projectConnections.data),
    [steps, projectJobs.data, projectConnections.data],
  );
  const highlight = useIoHighlight();
  const sizeOf = (id: string): Size => measured[id] ?? estimatedSize(steps, io, id);

  const nodes: StepFlowNode[] = steps.map((step) => {
    const stepIo = io.byStep.get(step.id);
    return {
      id: step.id,
      type: 'step',
      position: {
        x: Number(step.task.position?.x ?? 0),
        y: Number(step.task.position?.y ?? 0),
      },
      selected: step.id === selected,
      ...(measured[step.id] ? { measured: measured[step.id] } : {}),
      data: {
        task: step.task,
        problems: problemsByStep.get(step.task.name ?? '')?.length ?? 0,
        ...(stepIo ? { io: stepIo } : {}),
      },
    };
  });
  // Each link goes down in the free gap closest to the middle, at the current positions (`edgeRoutes`).
  const graphEdges = stepEdges(steps);
  const routes = edgeRoutes(
    graphEdges,
    boxesOf(
      new Map(
        steps.map((step) => [
          step.id,
          { x: Number(step.task.position?.x ?? 0), y: Number(step.task.position?.y ?? 0) },
        ]),
      ),
      sizeOf,
    ),
  );
  const edges: Edge[] = graphEdges.map((edge) => {
    const stepPosition = routes.get(edge.id);
    const opacity = edgeOpacity(io, highlight.active, edge.source, edge.target);
    return {
      ...edge,
      type: 'smoothstep',
      ...(stepPosition !== undefined ? { pathOptions: { stepPosition, borderRadius: 6, offset: 8 } } : {}),
      ...(opacity !== undefined ? { style: { opacity } } : {}),
    };
  });

  // Layering (reduced crossings, measured sizes included), offset by the canvas margin.
  const arrange = (current: EditorStep[], size: (id: string) => Size): EditorStep[] => {
    const { positions } = layeredLayout(current, size);
    return current.map((step) => {
      const position = positions.get(step.id);
      return position
        ? { ...step, task: { ...step.task, position: { x: position.x + 40, y: position.y + 40 } } }
        : step;
    });
  };
  // On opening, once the bindings are known (they give the card heights): saved positions that
  // are missing or overlap are redone; otherwise the user's are kept. Decided
  // during render (derived state, only once), the reframing follows in an effect.
  const [arranged, setArranged] = useState(false);
  if (!arranged && !projectJobs.isPending && !projectConnections.isPending) {
    setArranged(true);
    const estimated = (id: string) => estimatedSize(steps, io, id);
    if (original && steps.length > 0 && needsAutoLayout(steps, estimated)) {
      setSteps(arrange(steps, estimated));
      refit();
    }
  }
  const allMeasured = steps.every((step) => measured[step.id]);
  useEffect(() => {
    if (!flow || !allMeasured || fitted.current === refits) return;
    fitted.current = refits;
    const frame = window.requestAnimationFrame(() => frameGraph(flow, canvasRef.current));
    return () => window.cancelAnimationFrame(frame);
  }, [refits, flow, allMeasured]);

  const onNodesChange = useCallback((changes: NodeChange<CanvasNode>[]) => {
    const sized = changes.flatMap((change) =>
      change.type === 'dimensions' && change.dimensions ? [[change.id, change.dimensions] as const] : [],
    );
    if (sized.length > 0) setMeasured((current) => ({ ...current, ...Object.fromEntries(sized) }));
    if (!changes.some((change) => change.type === 'remove' || change.type === 'position')) return;
    setSteps((current) => {
      let next = current;
      for (const change of changes) {
        if (change.type === 'remove') next = removeStep(next, change.id);
        if (change.type === 'position' && change.position) {
          const position = change.position;
          next = next.map((step) =>
            step.id === change.id
              ? { ...step, task: { ...step.task, position: { x: position.x, y: position.y } } }
              : step,
          );
        }
      }
      return next;
    });
    if (changes.some((change) => change.type === 'remove')) setSelected(null);
  }, []);

  const onEdgesChange = useCallback((changes: EdgeChange[]) => {
    setSteps((current) =>
      changes.reduce((next, change) => {
        if (change.type !== 'remove') return next;
        const [source, target] = change.id.split('->');
        return source && target ? disconnectSteps(next, source, target) : next;
      }, current),
    );
  }, []);

  const onConnect = useCallback((connection: Connection) => {
    setSteps((current) => connectSteps(current, connection.source, connection.target));
  }, []);

  const isValidConnection = useCallback(
    (connection: Connection | Edge) => connectSteps(steps, connection.source, connection.target) !== steps,
    [steps],
  );

  const add = (type: StepType) => {
    const right = steps.reduce((max, step) => Math.max(max, Number(step.task.position?.x ?? 0)), -260);
    const result = addStep(steps, type, { x: right + 300, y: 40 + (steps.length % 4) * 30 });
    setSteps(result.steps);
    setSelected(result.id);
  };

  const updateTask = useCallback(
    (id: string) => (update: (task: ContractTask) => ContractTask) =>
      setSteps((current) =>
        current.map((step) => (step.id === id ? { ...step, task: update(step.task) } : step)),
      ),
    [],
  );

  const save = useMutation({
    mutationFn: async () => {
      if (!original?.id) return { created: await createWorkflow(projectId, definition) };
      const operations = toJsonPatch(original, definition);
      if (operations.length === 0) return { unchanged: true as const };
      return { patched: await patchWorkflow(original.id, operations) };
    },
    onSuccess: async (result) => {
      if ('unchanged' in result) {
        toast.info(t('workflowEditor.unchanged'));
        return;
      }
      await queryClient.invalidateQueries({ queryKey: [tenantId, 'project', projectId, 'workflows'] });
      const saved = 'created' in result ? result.created : result.patched;
      const next =
        'created' in result
          ? result.created?.id
            ? `/${tenantId}/projects/${projectId}/workflows/${result.created.id}`
            : `/${tenantId}/projects/${projectId}/workflows`
          : workflowHref;
      if ('created' in result)
        toast.success(t('workflowEditor.created', { name: result.created?.name ?? definition.name ?? '' }));
      else {
        toast.success(t('workflowEditor.saved'));
        await queryClient.invalidateQueries({ queryKey: queryKeys.workflow(tenantId, original!.id!) });
      }
      // A new webhook: its secret is shown before leaving the editor (it cannot be re-read).
      const secrets = revealedWorkflowSecrets(saved?.['notifications']);
      if (secrets.length > 0) setRevealed({ secrets, then: next });
      else await navigate({ to: next });
    },
    onError: (error) => toast.error(t('workflowEditor.saveFailed'), { description: errorDetail(error) }),
  });

  const serverErrors = server.data?.errors ?? [];
  const serverOff = server.error !== null && server.error !== undefined;
  const blocked = problems.length > 0;

  return (
    <div className="flex h-full min-h-0 flex-col" data-testid="workflow-editor">
      <div className="px-6 pt-5 pb-4">
        <PageHeader
          title={
            original
              ? t('workflowEditor.editTitle', { name: original.name ?? '' })
              : t('workflowEditor.newTitle')
          }
          description={t('workflowEditor.subtitle')}
          meta={
            <ValidationBadge
              problems={problems.length}
              serverErrors={serverErrors.length}
              checking={checking}
            />
          }
          actions={
            <>
              <Button
                variant="outline"
                onClick={() => {
                  // In layers, reduced crossings, cards at their size (`graph-layout.ts`).
                  setSteps((current) => arrange(current, sizeOf));
                  refit();
                }}
                data-testid="workflow-editor-layout"
              >
                <LayoutGridIcon />
                {t('workflowEditor.actions.autoLayout')}
              </Button>
              <Button
                variant="outline"
                onClick={() => setSelected(null)}
                disabled={selected === null}
                data-testid="workflow-editor-settings"
              >
                <SlidersHorizontalIcon />
                {t('workflowEditor.actions.settings')}
              </Button>
              <Button variant="outline" onClick={() => void navigate({ to: workflowHref })}>
                {t('workflowEditor.actions.cancel')}
              </Button>
              <Can
                {...(original?.id
                  ? workflowRule('/workflow/edit', original.id, projectId)
                  : workflowCreateRule(tenantId, projectId))}
                mode="disable"
              >
                <Button
                  onClick={() =>
                    blocked ? toast.error(t('workflowEditor.validation.blocked')) : save.mutate()
                  }
                  disabled={save.isPending}
                  data-testid="workflow-editor-save"
                >
                  <SaveIcon />
                  {original?.id ? t('workflowEditor.actions.save') : t('workflowEditor.actions.create')}
                </Button>
              </Can>
            </>
          }
        />
      </div>

      <Tabs
        value={tab}
        onValueChange={(next) => setTab(next === 'json' ? 'json' : 'graph')}
        className="flex min-h-0 flex-1 flex-col gap-0"
      >
        <div className="px-6 pb-2">
          <TabsList>
            <TabsTrigger value="graph" data-testid="workflow-editor-tab-graph">
              {t('workflowEditor.tabs.graph')}
            </TabsTrigger>
            <TabsTrigger value="json" data-testid="workflow-editor-tab-json">
              {t('workflowEditor.tabs.json')}
            </TabsTrigger>
          </TabsList>
        </div>
        <TabsContent value="graph" className="flex min-h-0 flex-1 flex-col">
          <div className="grid h-[38rem] grid-cols-[13rem_1fr_22rem] border-t">
            <Palette onAdd={add} />
            <div ref={canvasRef} className="relative min-h-0 border-x">
              <GraphIoProvider
                value={{ tenantId, projectId, commonPrefix: io.commonPrefix, newTab: true, ...highlight }}
              >
                <ReactFlow<CanvasNode>
                  className="graal-flow"
                  nodes={nodes}
                  edges={edges}
                  nodeTypes={STEP_NODE_TYPES}
                  onNodesChange={onNodesChange}
                  onEdgesChange={onEdgesChange}
                  onConnect={onConnect}
                  isValidConnection={isValidConnection}
                  onNodeClick={(event, node) => {
                    // A chip opens its connection, "+N" shows the rest: neither one chooses the step.
                    if ((event.target as Element).closest('a, button')) return;
                    setSelected(node.id);
                  }}
                  onPaneClick={() => setSelected(null)}
                  onInit={setFlow}
                  minZoom={0.2}
                  aria-label={t('workflowEditor.canvas.label')}
                  data-testid="workflow-editor-canvas"
                >
                  <Background
                    variant={BackgroundVariant.Dots}
                    gap={18}
                    size={1}
                    color="var(--color-border)"
                  />
                  {/* "See all": never beyond 1 (the opening reframe, for its part, goes through `frameGraph`). */}
                  <Controls showInteractive={false} fitViewOptions={{ padding: 0.08, maxZoom: 1 }} />
                  <MiniMap
                    pannable
                    zoomable
                    nodeColor="var(--color-primary)"
                    nodeStrokeColor="var(--color-border)"
                    maskColor="var(--color-overlay)"
                    className="rounded-lg border"
                    style={{ width: 140, height: 96 }}
                  />
                  {io.connections.length > 0 && (
                    <Panel position="top-right">
                      <DataPanel connections={io.connections} />
                    </Panel>
                  )}
                </ReactFlow>
              </GraphIoProvider>
              {steps.length === 0 && (
                <p className="pointer-events-none absolute inset-x-0 top-1/3 text-center text-control text-muted-foreground">
                  {t('workflowEditor.canvas.empty')}
                </p>
              )}
            </div>
            {selectedStep ? (
              <StepPanel
                key={`${selectedStep.id}:${revision}`}
                task={selectedStep.task}
                upstream={[...ancestorsOf(tasks, selectedStep.task.name ?? '')]}
                inputs={settings.inputs ?? []}
                problems={problemsByStep.get(selectedStep.task.name ?? '') ?? []}
                options={options}
                onTaskChange={updateTask(selectedStep.id)}
                onRename={(name) => setSteps((current) => renameStep(current, selectedStep.id, name))}
                onDelete={() => {
                  setSteps((current) => removeStep(current, selectedStep.id));
                  setSelected(null);
                }}
              />
            ) : (
              <SettingsPanel
                // Remounted when the infrastructures arrive: a new cron automatically takes the only usable one.
                key={`settings:${revision}:${infrastructures.isSuccess}`}
                settings={settings}
                infrastructures={infrastructureOptions}
                problems={problems.filter((problem) => problem.step === undefined)}
                onChange={setSettings}
                onStructureChange={(update) => {
                  setSettings(update);
                  setRevision((value) => value + 1);
                }}
              />
            )}
          </div>
        </TabsContent>
        <TabsContent value="json" className="min-h-0 flex-1 border-t px-6 py-4">
          <JsonTab
            key={`json:${revision}:${tab}`}
            definition={definition}
            onApply={(workflow) => {
              const next = splitWorkflow(workflow);
              setSettings(next.settings);
              setSteps(next.steps);
              setSelected(null);
              setRevision((value) => value + 1);
              setTab('graph');
              refit();
              toast.success(t('workflowEditor.json.applied'));
            }}
          />
        </TabsContent>
      </Tabs>

      <RevealedSecretsDialog
        revealed={revealed?.secrets ?? []}
        onDone={() => {
          const then = revealed?.then;
          setRevealed(null);
          if (then) void navigate({ to: then });
        }}
      />

      <ValidationList
        problems={problems}
        serverErrors={serverErrors}
        serverOff={serverOff}
        levels={server.data?.levels?.length}
        onSelect={(name) => {
          const step = steps.find((candidate) => candidate.task.name === name);
          if (step) {
            setSelected(step.id);
            setTab('graph');
          }
        }}
        onOpenSetting={(name) => {
          setSelected(null);
          setTab('graph');
          // The settings panel mounts on the next render: the field exists only afterwards.
          window.requestAnimationFrame(() => document.getElementById(`field-${name}`)?.focus());
        }}
      />
    </div>
  );
}

function ValidationBadge({
  problems,
  serverErrors,
  checking,
}: {
  problems: number;
  serverErrors: number;
  checking: boolean;
}) {
  const { t } = useTranslation();
  if (problems > 0)
    return (
      <Badge variant="outline" className="gap-1 text-danger-text" data-testid="workflow-editor-invalid">
        <TriangleAlertIcon className="size-3" aria-hidden />
        {t('workflowEditor.validation.local', { count: problems })}
      </Badge>
    );
  if (checking)
    return (
      <Badge variant="outline" className="gap-1 text-muted-foreground" data-testid="workflow-editor-checking">
        <LoaderIcon className="size-3 motion-safe:animate-spin" aria-hidden />
        {t('workflowEditor.validation.checking')}
      </Badge>
    );
  if (serverErrors > 0)
    return (
      <Badge variant="outline" className="gap-1 text-danger-text" data-testid="workflow-editor-invalid">
        <TriangleAlertIcon className="size-3" aria-hidden />
        {t('workflowEditor.validation.server')}
      </Badge>
    );
  return (
    <Badge variant="outline" className="gap-1 text-success-text" data-testid="workflow-editor-valid">
      <CheckCircle2Icon className="size-3" aria-hidden />
      {t('workflowEditor.validation.valid')}
    </Badge>
  );
}

function ValidationList({
  problems,
  serverErrors,
  serverOff,
  levels,
  onSelect,
  onOpenSetting,
}: {
  problems: Problem[];
  serverErrors: string[];
  serverOff: boolean;
  levels: number | undefined;
  onSelect: (step: string) => void;
  /** A workflow problem (not a step's): opens the settings on the field at fault. */
  onOpenSetting: (field: string) => void;
}) {
  const { t } = useTranslation();
  return (
    <section className="space-y-2 border-t px-6 py-3" data-testid="workflow-editor-validation">
      <div className="flex flex-wrap items-center gap-3">
        <h2 className="text-caption text-muted-foreground uppercase">
          {t('workflowEditor.validation.title')}
        </h2>
        {levels !== undefined && levels > 0 && (
          <span className="text-2xs text-muted-foreground">
            {t('workflowEditor.validation.levels', { count: levels })}
          </span>
        )}
        {serverOff && (
          <span className="text-2xs text-muted-foreground">
            {t('workflowEditor.validation.serverUnavailable')}
          </span>
        )}
      </div>
      {problems.length === 0 && serverErrors.length === 0 ? (
        <p className="text-2xs text-success-text">{t('workflowEditor.validation.valid')}</p>
      ) : (
        <ul className="grid gap-1 md:grid-cols-2" data-testid="workflow-editor-problems">
          {problems.map((problem, index) => (
            <li key={`local-${index}`} className="flex items-baseline gap-2 text-2xs">
              {problem.step !== undefined ? (
                <Button
                  type="button"
                  variant="link"
                  size="xs"
                  className="h-auto p-0 font-mono"
                  onClick={() => onSelect(problem.step!)}
                >
                  {problem.step || '—'}
                </Button>
              ) : settingsFieldOf(problem.field) ? (
                <Button
                  type="button"
                  variant="link"
                  size="xs"
                  className="h-auto p-0"
                  title={t('workflowEditor.validation.openField')}
                  onClick={() => onOpenSetting(settingsFieldOf(problem.field)!)}
                  data-testid="workflow-editor-problem-setting"
                >
                  {t('workflowEditor.validation.workflow')}
                </Button>
              ) : (
                <span className="text-muted-foreground">{t('workflowEditor.validation.workflow')}</span>
              )}
              <span className="text-danger-text">{problemMessage(t, problem)}</span>
            </li>
          ))}
          {serverErrors.map((error, index) => (
            <li
              key={`server-${index}`}
              className="flex items-baseline gap-2 text-2xs"
              data-testid="workflow-editor-server-error"
            >
              <span className="text-muted-foreground">{t('workflowEditor.validation.server')}</span>
              <span className="font-mono text-danger-text">{error}</span>
            </li>
          ))}
        </ul>
      )}
    </section>
  );
}

function Palette({ onAdd }: { onAdd: (type: StepType) => void }) {
  const { t } = useTranslation();
  return (
    <ScrollArea className="min-h-0">
      <div className="space-y-3 p-3" data-testid="workflow-editor-palette">
        <div>
          <p className="text-control font-medium text-foreground">{t('workflowEditor.palette.title')}</p>
          <p className="text-2xs text-muted-foreground">{t('workflowEditor.palette.hint')}</p>
        </div>
        {PALETTE_GROUPS.map((group) => (
          <div key={group.id} className="space-y-1.5">
            <p className="px-1 text-caption text-muted-foreground uppercase">
              {t(`workflowEditor.palette.groups.${group.id}`)}
            </p>
            {group.types.map((type) => {
              const Icon = STEP_ICONS[type];
              return (
                <button
                  key={type}
                  type="button"
                  title={t(`workflowEditor.typeHelp.${type}`)}
                  onClick={() => onAdd(type)}
                  data-testid={`workflow-palette-${type}`}
                  className="flex w-full items-center gap-2 rounded-lg border bg-surface-1 px-2 py-1.5 text-left text-control text-foreground hover:bg-surface-2"
                >
                  <span
                    className={cn(
                      'inline-flex size-5 items-center justify-center rounded-md',
                      STEP_TONES[type],
                    )}
                  >
                    <Icon className="size-3" aria-hidden />
                  </span>
                  <span className="truncate">{t(`workflowEditor.types.${type}`)}</span>
                </button>
              );
            })}
          </div>
        ))}
      </div>
    </ScrollArea>
  );
}

/** JSON tab: the editable definition; "Apply" re-reads it and goes back to the graph. */
function JsonTab({
  definition,
  onApply,
}: {
  definition: ContractWorkflow;
  onApply: (workflow: ContractWorkflow) => void;
}) {
  const { t } = useTranslation();
  const [initial] = useState(() => ({ definition: definitionJson(definition).split('\n') }));
  const [error, setError] = useState<string | null>(null);
  const form = useLiveForm(initial, () => setError(null), error ? { definition: error } : {});
  const fields: FieldSpec[] = [
    {
      name: 'definition',
      kind: 'script',
      label: t('workflowEditor.json.label'),
      description: t('workflowEditor.json.help'),
      rows: 24,
      wide: true,
    },
  ];
  const apply = () => {
    const lines = form.values['definition'];
    const parsed = parseDefinition(Array.isArray(lines) ? lines.join('\n') : '');
    if (!parsed.ok) {
      setError(
        parsed.reason === 'syntax'
          ? t('workflowEditor.json.invalidSyntax', { detail: parsed.detail ?? '' })
          : t('workflowEditor.json.invalidShape'),
      );
      return;
    }
    onApply(parsed.workflow);
  };
  return (
    <div className="space-y-3" data-testid="workflow-editor-json">
      <FormFields fields={fields} form={form} />
      <Button type="button" onClick={apply} data-testid="workflow-editor-json-apply">
        {t('workflowEditor.json.apply')}
      </Button>
    </div>
  );
}

/** The canvas nodes: the steps (the bound connections are chips on their cards). */
type CanvasNode = StepFlowNode;

/**
 * Editor reframing: the whole graph if it fits at a zoom of at least 0.6; otherwise, zoom 0.6 set on the
 * TOP LEFT corner of the graph (the first steps) — below that, a step name (14 px) is no longer readable; the rest
 * is reached with the minimap, the wheel or by dragging.
 */
const EDITOR_MIN_FIT = 0.6;
const EDITOR_PADDING = 24;
function frameGraph(flow: ReactFlowInstance<CanvasNode, Edge>, canvas: HTMLElement | null): void {
  const nodes = flow.getNodes();
  if (nodes.length === 0 || !canvas) return;
  const bounds = flow.getNodesBounds(nodes);
  const zoom = Math.min(
    1,
    (canvas.clientWidth - 2 * EDITOR_PADDING) / Math.max(bounds.width, 1),
    (canvas.clientHeight - 2 * EDITOR_PADDING) / Math.max(bounds.height, 1),
  );
  if (zoom >= EDITOR_MIN_FIT) {
    void flow.fitView({ padding: 0.08, maxZoom: 1 });
    return;
  }
  void flow.setViewport({
    x: EDITOR_PADDING - bounds.x * EDITOR_MIN_FIT,
    y: EDITOR_PADDING - bounds.y * EDITOR_MIN_FIT,
    zoom: EDITOR_MIN_FIT,
  });
}

/** A step with a footer (fan-out, lock) is taller as long as React Flow has not measured it. */
const footed = (task: ContractTask | undefined): boolean => Boolean(task?.lock || task?.for_each);

/** Estimated size of a card: footer, chip rows. */
const estimatedSize = (steps: readonly EditorStep[], io: WorkflowIo, id: string): Size =>
  estimatedStepSize(footed(steps.find((step) => step.id === id)?.task), ioRowsOf(io.byStep.get(id)));
const STEP_NODE_TYPES = { step: StepNode };
