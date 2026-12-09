// SPDX-License-Identifier: Apache-2.0
import {
  Background,
  BackgroundVariant,
  Controls,
  Handle,
  MiniMap,
  Position,
  ReactFlow,
  type Edge,
  type Node,
  type NodeProps,
} from '@xyflow/react';
import '@xyflow/react/dist/style.css';
import './flow.css';
import { ArrowDownToLineIcon, CheckCircle2Icon, DatabaseIcon, FilterIcon, SigmaIcon } from 'lucide-react';
import { useMemo, type ComponentType } from 'react';
import { useTranslation } from 'react-i18next';
import { PageHeader } from '@/components/patterns/page-header';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { cn } from '@/lib/utils';
import { FLOW_EDGES, FLOW_NODES, type FlowNodeData } from './fixtures';

const NODE_ICONS = {
  readS3: DatabaseIcon,
  filter: FilterIcon,
  aggregate: SigmaIcon,
  writeParquet: ArrowDownToLineIcon,
} as const;

const KIND_CLASSES: Record<FlowNodeData['kind'], string> = {
  source: 'bg-info-subtle text-info-text',
  transform: 'bg-primary-subtle text-primary-text',
  sink: 'bg-success-subtle text-success-text',
};

type GraalNode = Node<FlowNodeData, 'graal'>;

/** Nœud du pipeline : type, paramètres et volumétrie estimée. Couleurs par nature (source / transformation / destination). */
function PipelineNode({ data, selected }: NodeProps<GraalNode>) {
  const { t } = useTranslation();
  const Icon = NODE_ICONS[data.nodeType];
  return (
    <div
      className={cn(
        'w-60 rounded-xl border bg-surface-1 text-left shadow-sm transition-colors',
        selected && 'border-signal-text', // sélection = signal (Graphite)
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
        <Badge variant="outline" className="text-2xs font-normal text-muted-foreground">
          {t(`editor.kinds.${data.kind}`)}
        </Badge>
      </div>
      <dl className="space-y-1 px-3 py-2">
        {data.params.map((param) => (
          <div key={param.key} className="flex items-baseline gap-2">
            <dt className="w-20 shrink-0 text-2xs text-subtle-foreground">
              {t(`editor.fields.${param.key}`)}
            </dt>
            <dd className="min-w-0 flex-1 truncate font-mono text-2xs text-muted-foreground">
              {param.value}
            </dd>
          </div>
        ))}
      </dl>
      <div className="border-t px-3 py-1.5 text-2xs text-subtle-foreground">
        {t('editor.rows', { count: data.rows })}
      </div>
      {data.kind !== 'sink' && <Handle type="source" position={Position.Right} />}
    </div>
  );
}

const nodeTypes: Record<string, ComponentType<NodeProps<GraalNode>>> = { graal: PipelineNode };

/** Éditeur low-code : canevas @xyflow/react 12 (Lire S3 → Filtrer → Agréger → Écrire Parquet). */
export function FlowCanvas() {
  const { t } = useTranslation();
  const nodes = useMemo<GraalNode[]>(
    () =>
      FLOW_NODES.map((node) => ({ id: node.id, type: 'graal', position: node.position, data: node.data })),
    [],
  );
  const edges = useMemo<Edge[]>(() => FLOW_EDGES.map((edge) => ({ ...edge, type: 'smoothstep' })), []);

  return (
    <div className="flex h-full min-h-0 flex-col">
      <div className="px-6 pt-5 pb-4">
        <PageHeader
          title={t('editor.title')}
          description={t('editor.pipeline')}
          meta={
            <Badge variant="outline" className="gap-1 text-success-text">
              <CheckCircle2Icon className="size-3" aria-hidden />
              {t('editor.valid')}
            </Badge>
          }
          actions={
            <>
              <Button variant="outline" size="sm">
                {t('editor.exportCode')}
              </Button>
              <Button size="sm">{t('editor.run')}</Button>
            </>
          }
        />
      </div>
      <div className="min-h-0 flex-1 border-t">
        <ReactFlow<GraalNode>
          className="graal-flow"
          nodes={nodes}
          edges={edges}
          nodeTypes={nodeTypes}
          fitView
          fitViewOptions={{ padding: 0.18 }}
          proOptions={{ hideAttribution: false }}
          nodesDraggable={false}
          aria-label={t('editor.canvas')}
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
            style={{ width: 160, height: 110 }}
          />
        </ReactFlow>
      </div>
    </div>
  );
}
