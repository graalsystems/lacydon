// SPDX-License-Identifier: Apache-2.0
import {
  addEdge,
  applyEdgeChanges,
  applyNodeChanges,
  Background,
  BackgroundVariant,
  Controls,
  Handle,
  MiniMap,
  Position,
  ReactFlow,
  type Connection,
  type Edge,
  type EdgeChange,
  type NodeChange,
  type NodeProps,
} from '@xyflow/react';
import '@xyflow/react/dist/style.css';
import '@/features/design-lab/flow.css';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Link, useNavigate } from '@tanstack/react-router';
import type { JsonPatchOperation } from '@graal/api';
import {
  CheckCircle2Icon,
  ChevronDownIcon,
  DownloadIcon,
  PlayIcon,
  SaveIcon,
  ShieldCheckIcon,
  SparklesIcon,
  Trash2Icon,
  TriangleAlertIcon,
} from 'lucide-react';
import { useCallback, useMemo, useState, type ComponentType, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { deleteGraph, exportGraphCode, patchGraph, type ContractGraphDetail } from '@/api/contract';
import { DagConversionError, toDag } from './dag';
import { graphQuery, projectsQuery, queryKeys } from '@/api/queries';
import {
  Can,
  classifyError,
  errorDetail,
  FormFields,
  PageHeader,
  ResourceState,
  type FieldSpec,
  type FormApi,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
} from '@/components/ui/dropdown-menu';
import { ScrollArea } from '@/components/ui/scroll-area';
import { Tooltip, TooltipContent, TooltipTrigger } from '@/components/ui/tooltip';
import { pickProject, recallProject } from '@/features/shell/current-project';
import { Spinner } from '@/components/ui/spinner';
import { verifyDag } from './templates/template-api';
import { ConnectionPicker } from './connection-picker';
import { VerifyDialog, type VerifyOutcome } from './verify-dialog';
import { PipelineDialog } from '@/features/ai/assist/pipeline-dialog';
import { cn } from '@/lib/utils';
import {
  checkFlow,
  nextNodeId,
  toEdges,
  toFlow,
  toNodes,
  type GraalNode,
  type GraalNodeData,
} from './graph-flow';
import {
  EXPORT_LANGUAGES,
  NODE_TYPE_IDS,
  NODE_TYPES,
  type ExportLanguage,
  type NodeParamKey,
  type NodeParams,
  type NodeTypeId,
} from './node-types';

/**
 * Low-code editor — brief `docs/porting/wave-1/low-code-editor.md`, **act 3 of the demo**.
 *
 * What this port removes, and it is the point of the workstream: the legacy (`draw/draw.component.ts`)
 * was only a shell that loaded `environment.drawUrl` in an **`<iframe>`** and talked
 * with it through `MessageChannel` + `postMessage(..., "*")` — **without any origin check**.
 * Eighteen types of messages went through this channel, including job creation. Here: no
 * iframe, no `MessageChannel`, no `postMessage`. The canvas is @xyflow/react 12 mounted
 * in the console, and the contract operations are called directly.
 *
 * Since 2026-10-06 (#54): the **template gallery** (`findTemplates`…, `GenerateTemplate`)
 * has its screen, `templates/template-pages.tsx` ("Start from a template" of the graph list), and
 * "Check" calls `applyTask` `verify`: the engine judges the DAG (schema per task, frameworks)
 * without producing anything.
 *
 * Deliberately not ported: the **live preview / Zeppelin sessions** (`CreateSession`,
 * `CreateNotebook`, `RunSession`) — removed (`v1-scope.md` §7, 501 in the backend). None of these
 * calls is wired: a function that is not ported is not called "just in case".
 */
export function EditorPage({ tenantId, graphId }: { tenantId: string; graphId: string }) {
  const graph = useQuery(graphQuery(tenantId, graphId));

  if (graph.isPending) return <ResourceState kind="loading" rows={6} />;
  if (graph.error)
    return (
      <ResourceState
        kind={classifyError(graph.error)}
        detail={errorDetail(graph.error)}
        error={graph.error}
      />
    );
  if (!graph.data?.id) return <ResourceState kind="not-found" />;

  // `key`: changing graph remounts the editor, so its state restarts from the loaded graph. No
  // synchronization effect, hence no cascading renders or input overwritten by a refetch.
  return <GraphEditor key={graph.data.id} tenantId={tenantId} graphId={graphId} graph={graph.data} />;
}

function GraphEditor({
  tenantId,
  graphId,
  graph,
}: {
  tenantId: string;
  graphId: string;
  graph: ContractGraphDetail;
}) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const editorHref: string = `/${tenantId}/editor`;

  const [nodes, setNodes] = useState<GraalNode[]>(() => toNodes(graph));
  const [edges, setEdges] = useState<Edge[]>(() => toEdges(graph));
  const [selected, setSelected] = useState<string | null>(null);
  const [dirty, setDirty] = useState(false);

  const save = useMutation({
    mutationFn: () => {
      const operations: JsonPatchOperation[] = [
        // Same path as the legacy (`draw.service.ts#createPatchDraftJob`): the graph lives
        // in `metadata.flow`, the contract having no field for it.
        { op: 'replace', path: '/metadata/flow', value: toFlow(nodes, edges) },
      ];
      return patchGraph(graphId, operations);
    },
    onSuccess: async () => {
      toast.success(t('editor.saveDone'));
      setDirty(false);
      await queryClient.invalidateQueries({ queryKey: queryKeys.graph(tenantId, graphId) });
      await queryClient.invalidateQueries({ queryKey: queryKeys.graphs(tenantId) });
    },
    onError: () => toast.error(t('editor.saveFailed')),
  });

  const remove = useMutation({
    mutationFn: () => deleteGraph(graphId),
    onSuccess: async () => {
      toast.success(t('editor.deleted', { name: graph.name ?? '' }));
      await queryClient.invalidateQueries({ queryKey: queryKeys.graphs(tenantId) });
      await navigate({ to: editorHref });
    },
    onError: () => toast.error(t('editor.deleteFailed')),
  });

  /**
   * "Export the code" — the canvas is first converted into a DAG of the low-code service (`toDag`),
   * then sent to `POST /code?download&source=etl&destination=<language>`; the response is an
   * archive. A node without a low-code equivalent stops the export naming it, rather than
   * returning wrong code (`DagConversionError`).
   */
  const exportCode = useMutation({
    mutationFn: (language: ExportLanguage) =>
      exportGraphCode(toDag(graph.name ?? 'pipeline', nodes, edges), language),
    onSuccess: (blob, language) => {
      const url = URL.createObjectURL(blob);
      const anchor = document.createElement('a');
      anchor.href = url;
      anchor.download = `${graph.name ?? 'pipeline'}-${language}.zip`;
      anchor.click();
      URL.revokeObjectURL(url);
      toast.success(t('editor.exported', { language }));
    },
    onError: (error) =>
      toast.error(
        error instanceof DagConversionError
          ? t('editor.exportUnsupported', {
              node: error.nodeId,
              reason: t(`editor.dagProblems.${error.reason}`, { detail: error.detail }),
            })
          : t('editor.exportFailed'),
      ),
  });

  /**
   * "Check" — same conversion as the export (`toDag`), then `POST /tasks/actions`
   * `{type: 'verify', language: 'pyspark', dag}`. The report (or the engine's refusal) opens in
   * a dialog; a node without a low-code equivalent is named before any call.
   */
  const [verifyOutcome, setVerifyOutcome] = useState<VerifyOutcome | null>(null);
  // Lot L08: "Describe the pipeline" (natural language → `POST /graphs/generate`).
  const [describing, setDescribing] = useState(false);
  const verify = useMutation({
    mutationFn: () => verifyDag(toDag(graph.name ?? 'pipeline', nodes, edges), 'pyspark'),
    onSuccess: (report) => setVerifyOutcome({ kind: 'report', report }),
    onError: (error) => {
      if (error instanceof DagConversionError)
        toast.error(
          t('editor.exportUnsupported', {
            node: error.nodeId,
            reason: t(`editor.dagProblems.${error.reason}`, { detail: error.detail }),
          }),
        );
      else setVerifyOutcome({ kind: 'failure', error });
    },
  });

  const onNodesChange = useCallback((changes: NodeChange<GraalNode>[]) => {
    setNodes((current) => applyNodeChanges(changes, current));
    if (changes.some((change) => change.type !== 'select' && change.type !== 'dimensions')) setDirty(true);
  }, []);

  const onEdgesChange = useCallback((changes: EdgeChange[]) => {
    setEdges((current) => applyEdgeChanges(changes, current));
    if (changes.some((change) => change.type !== 'select')) setDirty(true);
  }, []);

  const onConnect = useCallback((connection: Connection) => {
    setEdges((current) => addEdge({ ...connection, type: 'smoothstep' }, current));
    setDirty(true);
  }, []);

  const addNode = (type: NodeTypeId) => {
    setNodes((current) => {
      const id = nextNodeId(type, current);
      const node: GraalNode = {
        id,
        type: 'graal',
        position: { x: 80 + current.length * 40, y: 80 + current.length * 30 },
        data: {
          label: id,
          nodeType: type,
          kind: NODE_TYPES[type].kind,
          params: { ...NODE_TYPES[type].defaults },
        },
      };
      return [...current, node];
    });
    setSelected(type);
    setDirty(true);
  };

  const updateParams = (nodeId: string, params: NodeParams) => {
    setNodes((current) =>
      current.map((node) => (node.id === nodeId ? { ...node, data: { ...node.data, params } } : node)),
    );
    setDirty(true);
  };

  const problem = checkFlow(nodes, edges);
  const selectedNode = nodes.find((node) => node.id === selected);

  /**
   * "Create a job" (review of 27/09, CW-02/CW-04): opens the `jobs/new` wizard prefilled — type
   * `lowcode`, this graph. The job copies the DAG of the SAVED graph: blocked while there are unsaved
   * changes, or while the DAG would not pass (same check as the export). The project
   * is that of the most recent URL (`recallProject`), otherwise the tenant's first.
   */
  const projects = useQuery(projectsQuery(tenantId));
  const projectIds = (projects.data?.items ?? [])
    .map((project) => project.id)
    .filter((id): id is string => Boolean(id));
  const targetProject = pickProject(projectIds, recallProject(tenantId));
  const targetProjectName = projects.data?.items?.find((project) => project.id === targetProject)?.name;
  const newJobHref: string = `/${tenantId}/projects/${targetProject ?? ''}/jobs/new`;
  const conversion = useMemo(() => {
    if (problem) return null;
    try {
      toDag(graph.name ?? 'pipeline', nodes, edges);
      return null;
    } catch (error) {
      return error instanceof DagConversionError ? error : null;
    }
  }, [problem, graph.name, nodes, edges]);
  const createJobBlocked = dirty
    ? t('editor.createJobUnsaved')
    : problem
      ? t(`editor.problems.${problem}`)
      : conversion
        ? t('editor.exportUnsupported', {
            node: conversion.nodeId,
            reason: t(`editor.dagProblems.${conversion.reason}`, { detail: conversion.detail }),
          })
        : !targetProject
          ? t('editor.createJobNoProject')
          : null;

  return (
    <div className="flex h-full min-h-0 flex-col" data-testid="editor">
      <div className="px-6 pt-5 pb-4">
        <PageHeader
          title={graph.name ?? graphId}
          description={graph.description ?? t('editor.title')}
          meta={
            problem ? (
              <Badge variant="outline" className="gap-1 text-warning-text" data-testid="editor-problem">
                <TriangleAlertIcon className="size-3" aria-hidden />
                {t(`editor.problems.${problem}`)}
              </Badge>
            ) : (
              <Badge variant="outline" className="gap-1 text-success-text" data-testid="editor-valid">
                <CheckCircle2Icon className="size-3" aria-hidden />
                {t('editor.valid')}
              </Badge>
            )
          }
          actions={
            <>
              <Button variant="outline" onClick={() => setDescribing(true)} data-testid="editor-describe">
                <SparklesIcon className="text-agent" />
                {t('ai.assist.pipeline.action')}
              </Button>
              <Button
                variant="outline"
                size="icon"
                aria-label={t('editor.delete')}
                data-testid="editor-delete"
                onClick={() => remove.mutate()}
              >
                <Trash2Icon />
              </Button>
              <Can permission="/lowcode/execute" resource={{ type: 'tenant', id: tenantId }} mode="disable">
                <Button
                  variant="outline"
                  // An incomplete DAG has nothing to get judged: the banner already says what is missing.
                  disabled={problem !== null || verify.isPending}
                  onClick={() => verify.mutate()}
                  data-testid="editor-verify"
                >
                  {verify.isPending ? <Spinner /> : <ShieldCheckIcon />}
                  {t('gallery.verify.action')}
                </Button>
              </Can>
              <DropdownMenu>
                <DropdownMenuTrigger asChild>
                  {/* `disabled`: an incomplete DAG has no code to produce. */}
                  <Button variant="outline" disabled={problem !== null} data-testid="editor-export">
                    <DownloadIcon />
                    {t('editor.exportCode')}
                    <ChevronDownIcon className="size-3.5 text-muted-foreground" />
                  </Button>
                </DropdownMenuTrigger>
                <DropdownMenuContent align="end">
                  {EXPORT_LANGUAGES.map((language) => (
                    <DropdownMenuItem
                      key={language}
                      data-testid={`editor-export-${language}`}
                      onSelect={() => exportCode.mutate(language)}
                    >
                      {t(`editor.languages.${language}`)}
                    </DropdownMenuItem>
                  ))}
                </DropdownMenuContent>
              </DropdownMenu>
              {createJobBlocked || !targetProject ? (
                <Tooltip>
                  <TooltipTrigger asChild>
                    <span className="inline-flex cursor-not-allowed" data-testid="editor-create-job-blocked">
                      <Button
                        variant="outline"
                        disabled
                        aria-disabled
                        tabIndex={-1}
                        data-testid="editor-create-job"
                      >
                        <PlayIcon />
                        {t('editor.createJob')}
                      </Button>
                    </span>
                  </TooltipTrigger>
                  <TooltipContent>{createJobBlocked}</TooltipContent>
                </Tooltip>
              ) : (
                <Can
                  permission="/job/create"
                  resource={{ type: 'project', id: targetProject }}
                  mode="disable"
                >
                  <Button variant="outline" asChild data-testid="editor-create-job">
                    <Link to={newJobHref} search={{ type: 'lowcode', graph: graphId }}>
                      <PlayIcon />
                      {t('editor.createJob')}
                    </Link>
                  </Button>
                </Can>
              )}
              <Button
                onClick={() => save.mutate()}
                disabled={!dirty || save.isPending}
                data-testid="editor-save"
              >
                <SaveIcon />
                {t('editor.save')}
              </Button>
            </>
          }
        />
      </div>

      {/*
        `min-h-[34rem]`: measured on this shell, `main` is never as tall as the viewport
        (534 px on /jobs, 367 px on workflows, for a 900 px window) — this is true of ALL
        screens, including the three reference screens, hence a defect of `components/shell`
        and not of this one. A list copes with it, a canvas does not: without this floor it stays
        at 376 px. Reported to the owner of the shell in the porting report.
      */}
      <div className="grid min-h-[34rem] flex-1 grid-cols-[13rem_1fr_17rem] border-t">
        <Palette onAdd={addNode} />
        <div className="min-h-0 border-x">
          <ReactFlow<GraalNode>
            className="graal-flow"
            nodes={nodes}
            edges={edges}
            nodeTypes={nodeTypes}
            onNodesChange={onNodesChange}
            onEdgesChange={onEdgesChange}
            onConnect={onConnect}
            onNodeClick={(_, node) => setSelected(node.id)}
            onPaneClick={() => setSelected(null)}
            fitView
            fitViewOptions={{ padding: 0.18 }}
            proOptions={{ hideAttribution: false }}
            aria-label={t('editor.canvas')}
            data-testid="editor-canvas"
          >
            <Background variant={BackgroundVariant.Dots} gap={18} size={1} color="var(--color-border)" />
            <Controls showInteractive={false} />
            <MiniMap
              pannable
              zoomable
              nodeColor="var(--color-primary)"
              nodeStrokeColor="var(--color-border)"
              maskColor="var(--color-overlay)"
              className="rounded-lg border"
              style={{ width: 140, height: 96 }}
            />
          </ReactFlow>
        </div>
        <Properties
          node={selectedNode}
          onChange={updateParams}
          tenantId={tenantId}
          projectId={targetProject}
          projectName={targetProjectName}
        />
      </div>
      <VerifyDialog outcome={verifyOutcome} onClose={() => setVerifyOutcome(null)} />
      <PipelineDialog
        open={describing}
        onOpenChange={setDescribing}
        tenantId={tenantId}
        projectId={targetProject}
        onLoad={(flow) => {
          // Replaces the canvas, without saving: "Save" remains the user's action.
          setNodes(flow.nodes);
          setEdges(flow.edges);
          setSelected(null);
          setDirty(true);
          toast.success(t('ai.assist.pipeline.loaded'));
        }}
      />
    </div>
  );
}

/** Order of the palette groups: sources, transformations, destinations (lot L07: 37 boxes). */
const PALETTE_KINDS: GraalNodeData['kind'][] = ['source', 'transform', 'sink'];

function Palette({ onAdd }: { onAdd: (type: NodeTypeId) => void }) {
  const { t } = useTranslation();
  return (
    <ScrollArea className="min-h-0">
      <div className="space-y-2 p-3" data-testid="editor-palette">
        <p className="px-1 text-2xs text-subtle-foreground">{t('editor.library')}</p>
        {PALETTE_KINDS.map((kind) => (
          <div key={kind} className="space-y-1.5" data-testid={`editor-palette-${kind}`}>
            <p className="px-1 pt-1 text-caption text-muted-foreground uppercase">
              {t(`editor.kinds.${kind}`)}
            </p>
            {NODE_TYPE_IDS.filter((id) => NODE_TYPES[id].kind === kind).map((id) => {
              const Icon = NODE_TYPES[id].icon;
              return (
                <button
                  key={id}
                  type="button"
                  onClick={() => onAdd(id)}
                  data-testid={`editor-add-${id}`}
                  className="flex w-full items-center gap-2 rounded-lg border bg-surface-1 px-2 py-1.5 text-left text-control text-foreground hover:bg-surface-2"
                >
                  <span
                    className={cn(
                      'inline-flex size-5 shrink-0 items-center justify-center rounded-md',
                      KIND_CLASSES[NODE_TYPES[id].kind],
                    )}
                  >
                    <Icon className="size-3" aria-hidden />
                  </span>
                  <span className="truncate">{t(`editor.nodes.${id}`)}</span>
                </button>
              );
            })}
          </div>
        ))}
      </div>
    </ScrollArea>
  );
}

/**
 * Properties panel: a node's parameters are `FieldSpec`s rendered by `FormFields`.
 * No `<input>` is written here — same rule as for a resource form.
 */
function Properties({
  node,
  onChange,
  tenantId,
  projectId,
  projectName,
}: {
  node: GraalNode | undefined;
  onChange: (nodeId: string, params: NodeParams) => void;
  tenantId: string;
  projectId: string | undefined;
  projectName: string | undefined;
}) {
  const { t } = useTranslation();
  if (!node) return <EmptyProperties />;
  return (
    <NodeProperties
      key={node.id}
      node={node}
      onChange={onChange}
      translate={t as (k: string) => string}
      connectionPicker={
        <ConnectionPicker
          tenantId={tenantId}
          projectId={projectId}
          projectName={projectName}
          node={node}
          onChange={onChange}
        />
      }
    />
  );
}

function EmptyProperties() {
  const { t } = useTranslation();
  return (
    <div className="p-3" data-testid="editor-properties">
      <p className="px-1 text-2xs text-subtle-foreground">{t('editor.properties')}</p>
      <p className="px-1 pt-3 text-control text-muted-foreground">{t('editor.selectNode')}</p>
    </div>
  );
}

/**
 * The properties panel has **no state of its own**: the canvas node is the source of truth,
 * and `FormApi` is only a view on top of it here. This is what avoids the synchronization effect
 * "form values → node" and its cascading renders. A node's parameters have neither
 * validation nor submission: the three members that relate to them are therefore inert, and said to be.
 */
function useNodeParamsForm(node: GraalNode, onChange: (nodeId: string, params: NodeParams) => void) {
  return useMemo<FormApi>(
    () => ({
      values: node.data.params,
      errors: {},
      errorFor: () => undefined,
      setValue: (name, value) =>
        onChange(node.id, { ...node.data.params, [name as NodeParamKey]: String(value ?? '') }),
      blur: () => {},
      submit: () => ({ ok: true, values: node.data.params }),
      setFieldErrors: () => {},
      reset: () => {},
      isDirty: false,
    }),
    [node, onChange],
  );
}

function NodeProperties({
  node,
  onChange,
  translate,
  connectionPicker,
}: {
  node: GraalNode;
  onChange: (nodeId: string, params: NodeParams) => void;
  translate: (key: string) => string;
  /** Choice of a project connection, for connector boxes (lot L07); nothing otherwise. */
  connectionPicker: ReactNode;
}) {
  const { t } = useTranslation();
  const fields: FieldSpec[] = useMemo(
    () => NODE_TYPES[node.data.nodeType].fields(translate),
    [node.data.nodeType, translate],
  );
  const form = useNodeParamsForm(node, onChange);

  return (
    <ScrollArea className="min-h-0">
      <div className="space-y-3 p-3" data-testid="editor-properties">
        <p className="px-1 text-2xs text-subtle-foreground">{t('editor.properties')}</p>
        <div className="px-1 text-control font-medium text-foreground">
          {t(`editor.nodes.${node.data.nodeType}`)}
        </div>
        <div className="px-1 font-mono text-2xs text-muted-foreground">{node.id}</div>
        {connectionPicker}
        <FormFields fields={fields} form={form} />
      </div>
    </ScrollArea>
  );
}

const KIND_CLASSES: Record<GraalNodeData['kind'], string> = {
  source: 'bg-info-subtle text-info-text',
  transform: 'bg-primary-subtle text-primary-text',
  sink: 'bg-success-subtle text-success-text',
};

/** Pipeline node: type, nature and filled-in parameters. */
function PipelineNode({ data, selected }: NodeProps<GraalNode>) {
  const { t } = useTranslation();
  const Icon = NODE_TYPES[data.nodeType].icon;
  // `Object.entries` loses the union: the cast restores it, and `paramsOf` guarantees it holds.
  const filled = (Object.entries(data.params) as [NodeParamKey, string][]).filter(
    ([, value]) => value.trim() !== '',
  );
  return (
    <div
      className={cn(
        'w-56 rounded-xl border bg-surface-1 text-left shadow-sm transition-colors',
        selected && 'border-signal-text', // selection = signal (Graphite)
      )}
    >
      {data.kind !== 'source' && <Handle type="target" position={Position.Left} />}
      <div className="flex items-center gap-2 border-b px-3 py-2">
        <span
          className={cn('inline-flex size-6 items-center justify-center rounded-md', KIND_CLASSES[data.kind])}
        >
          <Icon className="size-3.5" aria-hidden />
        </span>
        <span className="min-w-0 flex-1 truncate text-control font-medium text-foreground">
          {t(`editor.nodes.${data.nodeType}`)}
        </span>
      </div>
      <dl className="space-y-1 px-3 py-2">
        {filled.length === 0 && (
          <span className="text-2xs text-subtle-foreground">{t('editor.noParams')}</span>
        )}
        {filled.map(([key, value]) => (
          <div key={key} className="flex items-baseline gap-2">
            <dt className="w-16 shrink-0 text-2xs text-subtle-foreground">{t(`editor.fields.${key}`)}</dt>
            <dd className="min-w-0 flex-1 truncate font-mono text-2xs text-muted-foreground">{value}</dd>
          </div>
        ))}
      </dl>
      {data.kind !== 'sink' && <Handle type="source" position={Position.Right} />}
    </div>
  );
}

const nodeTypes: Record<string, ComponentType<NodeProps<GraalNode>>> = { graal: PipelineNode };
